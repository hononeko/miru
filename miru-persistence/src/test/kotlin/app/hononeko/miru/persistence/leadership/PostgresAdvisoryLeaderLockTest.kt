package app.hononeko.miru.persistence.leadership

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.config.DatabaseConfig
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import java.net.ServerSocket
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

class PostgresAdvisoryLeaderLockTest :
    FunSpec({
        test("PostgresAdvisoryLeaderLock acquires once without re-entrant lock call, verifies, and releases") {
            val tryRs =
                mockk<ResultSet> {
                    every { next() } returnsMany listOf(true, true)
                    every { getBoolean(1) } returnsMany listOf(false, true)
                    every { close() } returns Unit
                }
            val tryStmt =
                mockk<PreparedStatement> {
                    every { setLong(1, 999L) } returns Unit
                    every { executeQuery() } returns tryRs
                    every { close() } returns Unit
                }
            val verifyRs =
                mockk<ResultSet> {
                    every { next() } returnsMany listOf(true, true)
                    every { getBoolean(1) } returnsMany listOf(true, false)
                    every { close() } returns Unit
                }
            val verifyStmt =
                mockk<PreparedStatement> {
                    every { executeQuery() } returns verifyRs
                    every { close() } returns Unit
                }
            val unlockRs =
                mockk<ResultSet> {
                    every { next() } returns true
                    every { close() } returns Unit
                }
            val unlockStmt =
                mockk<PreparedStatement> {
                    every { setLong(1, 999L) } returns Unit
                    every { executeQuery() } returns unlockRs
                    every { close() } returns Unit
                }

            var closed = false
            val conn =
                mockk<Connection> {
                    every { isClosed } answers { closed }
                    every { prepareStatement(PostgresAdvisoryLeaderLock.SQL_TRY_ADVISORY_LOCK) } returns tryStmt
                    every { prepareStatement(PostgresAdvisoryLeaderLock.SQL_VERIFY_LOCK_HELD) } returns verifyStmt
                    every { prepareStatement(PostgresAdvisoryLeaderLock.SQL_ADVISORY_UNLOCK) } returns unlockStmt
                    every { close() } answers { closed = true }
                }

            val lock = PostgresAdvisoryLeaderLock(lockKey = 999L, connectionFactory = { conn })

            lock.verifyHeld().shouldBeFalse()
            lock.tryAcquire().shouldBeFalse()
            lock.tryAcquire().shouldBeTrue()
            // Re-entrant guard: calling tryAcquire() while already acquired must NOT call pg_try_advisory_lock again.
            lock.tryAcquire().shouldBeTrue()
            verify(exactly = 2) { conn.prepareStatement(PostgresAdvisoryLeaderLock.SQL_TRY_ADVISORY_LOCK) }

            lock.verifyHeld().shouldBeTrue()
            lock.release()
            closed.shouldBeTrue()
            verify(exactly = 1) { conn.prepareStatement(PostgresAdvisoryLeaderLock.SQL_ADVISORY_UNLOCK) }
            // Idempotent second release
            lock.release()
            verify(exactly = 1) { conn.prepareStatement(PostgresAdvisoryLeaderLock.SQL_ADVISORY_UNLOCK) }

            // Re-acquire after release on a new open connection
            closed = false
            val tryRs2 =
                mockk<ResultSet> {
                    every { next() } returns true
                    every { getBoolean(1) } returns true
                    every { close() } returns Unit
                }
            val tryStmt2 =
                mockk<PreparedStatement> {
                    every { setLong(1, 999L) } returns Unit
                    every { executeQuery() } returns tryRs2
                    every { close() } returns Unit
                }
            every { conn.prepareStatement(PostgresAdvisoryLeaderLock.SQL_TRY_ADVISORY_LOCK) } returns tryStmt2
            lock.tryAcquire().shouldBeTrue()
            // verifyHeld returns false from pg_locks -> marks unacquired & closes connection
            lock.verifyHeld().shouldBeFalse()
            closed.shouldBeTrue()
            lock.verifyHeld().shouldBeFalse()
        }

        test("PostgresAdvisoryLeaderLock handles closed connection and SQLExceptions with password redaction") {
            val secret = TestCredentials.password(seed = "pg-leader-lock")
            val inlineSecret = TestCredentials.password(seed = "pg-inline")
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            val logger = LoggerFactory.getLogger(PostgresAdvisoryLeaderLock::class.java) as Logger
            val prevLevel = logger.level
            logger.level = Level.DEBUG
            logger.addAppender(appender)

            try {
                var failFactory = true
                var isClosedFlag = false
                val conn =
                    mockk<Connection> {
                        every { isClosed } answers { isClosedFlag }
                        every { prepareStatement(PostgresAdvisoryLeaderLock.SQL_TRY_ADVISORY_LOCK) } throws
                            SQLException("auth failed for password=$inlineSecret and $secret")
                        every { prepareStatement(PostgresAdvisoryLeaderLock.SQL_VERIFY_LOCK_HELD) } throws
                            SQLException("connection reset for $secret")
                        every { prepareStatement(PostgresAdvisoryLeaderLock.SQL_ADVISORY_UNLOCK) } throws
                            SQLException("unlock failed for $secret")
                        every { close() } answers { isClosedFlag = true }
                    }

                val lock =
                    PostgresAdvisoryLeaderLock(
                        lockKey = 42L,
                        connectionFactory = {
                            if (failFactory) {
                                throw SQLException("connect failed: $secret")
                            }
                            conn
                        },
                        passwordToRedact = secret,
                    )

                // Factory failure
                lock.tryAcquire().shouldBeFalse()

                // Statement SQLException during tryAcquire
                failFactory = false
                lock.tryAcquire().shouldBeFalse()
                isClosedFlag.shouldBeTrue()

                // Successful acquire followed by isClosed == true on verifyHeld
                isClosedFlag = false
                val okTryRs =
                    mockk<ResultSet> {
                        every { next() } returns true
                        every { getBoolean(1) } returns true
                        every { close() } returns Unit
                    }
                val okTryStmt =
                    mockk<PreparedStatement> {
                        every { setLong(1, 42L) } returns Unit
                        every { executeQuery() } returns okTryRs
                        every { close() } returns Unit
                    }
                every { conn.prepareStatement(PostgresAdvisoryLeaderLock.SQL_TRY_ADVISORY_LOCK) } returns okTryStmt
                lock.tryAcquire().shouldBeTrue()
                isClosedFlag = true
                lock.verifyHeld().shouldBeFalse()

                // Acquire again, then SQLException in verifyHeld
                isClosedFlag = false
                lock.tryAcquire().shouldBeTrue()
                lock.verifyHeld().shouldBeFalse()
                isClosedFlag.shouldBeTrue()

                // Acquire again, then SQLException in release
                isClosedFlag = false
                lock.tryAcquire().shouldBeTrue()
                lock.release()
                isClosedFlag.shouldBeTrue()

                // Exercise forConfig against a closed ephemeral port
                val closedPort = ServerSocket(0).use { it.localPort }
                val configLock =
                    PostgresAdvisoryLeaderLock.forConfig(
                        config =
                            DatabaseConfig.Postgres(
                                url = "jdbc:postgresql://127.0.0.1:$closedPort/miru",
                                user = "miru",
                                password = secret,
                            ),
                        lockKey = 77L,
                    )
                configLock.tryAcquire().shouldBeFalse()
            } finally {
                logger.detachAppender(appender)
                logger.level = prevLevel
            }

            val logText = appender.list.joinToString("\n") { it.formattedMessage }
            logText shouldNotContain secret
            logText shouldNotContain inlineSecret
            logText shouldContain "***"
        }

        test("PostgresAdvisoryLeaderLock cancels active JDBC query and propagates CancellationException") {
            val enteredQuery = CompletableDeferred<Unit>()
            val queryCancelled = AtomicBoolean(false)
            val connClosed = AtomicBoolean(false)
            val cancelLatch = CountDownLatch(1)

            val blockingStmt =
                mockk<PreparedStatement> {
                    every { setLong(1, 777L) } returns Unit
                    every { cancel() } answers {
                        queryCancelled.set(true)
                        cancelLatch.countDown()
                    }
                    every { executeQuery() } answers {
                        enteredQuery.complete(Unit)
                        while (cancelLatch.count > 0) {
                            runCatching { cancelLatch.await() }.fold(onSuccess = {}, onFailure = {})
                        }
                        throw SQLException("canceling statement due to user request")
                    }
                    every { close() } returns Unit
                }

            val conn =
                mockk<Connection> {
                    every { isClosed } answers { connClosed.get() }
                    every { prepareStatement(PostgresAdvisoryLeaderLock.SQL_TRY_ADVISORY_LOCK) } returns blockingStmt
                    every { prepareStatement(PostgresAdvisoryLeaderLock.SQL_VERIFY_LOCK_HELD) } returns blockingStmt
                    every { close() } answers { connClosed.set(true) }
                }

            val lock = PostgresAdvisoryLeaderLock(lockKey = 777L, connectionFactory = { conn })
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val caughtCancellation = AtomicBoolean(false)
                val job =
                    scope.launch {
                        try {
                            lock.tryAcquire()
                        } catch (e: CancellationException) {
                            caughtCancellation.set(true)
                            throw e
                        }
                    }
                withTimeout(5.seconds) { enteredQuery.await() }
                job.cancel()
                withTimeout(2.seconds) { job.join() }

                queryCancelled.get().shouldBeTrue()
                caughtCancellation.get().shouldBeTrue()
                connClosed.get().shouldBeTrue()
            } finally {
                scope.cancel()
            }
        }
    })
