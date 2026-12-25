package app.hononeko.miru.persistence.leadership

import app.hononeko.miru.persistence.SharedPostgresContainer
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties
import java.util.concurrent.atomic.AtomicReference

class PostgresAdvisoryLeaderLockIntegrationTest :
    FunSpec({
        test("PostgresAdvisoryLeaderLock enforces mutual exclusion, verifies held lock, detects unlock_all, and hands off") {
            val pgConfig = SharedPostgresContainer.createDatabaseConfig("miru_pg_lock_only_it", maxPoolSize = 2)
            val lockKey = 0x4D495255_00000101L
            val conn1Ref = AtomicReference<Connection?>(null)
            val lock1 =
                PostgresAdvisoryLeaderLock(
                    lockKey = lockKey,
                    connectionFactory = {
                        val props =
                            Properties().apply {
                                setProperty("user", pgConfig.user)
                                setProperty("password", pgConfig.password)
                                setProperty("ApplicationName", "miru-leader-lock-it")
                            }
                        DriverManager.getConnection(pgConfig.url, props).also { conn1Ref.set(it) }
                    },
                    passwordToRedact = pgConfig.password,
                )
            val lock2 = PostgresAdvisoryLeaderLock.forConfig(pgConfig, lockKey = lockKey)

            try {
                lock1.tryAcquire().shouldBeTrue()
                lock1.verifyHeld().shouldBeTrue()
                lock2.tryAcquire().shouldBeFalse()

                // External unlock_all on lock1's session must be detected by verifyHeld() and allow lock2 to acquire
                conn1Ref.get()!!.createStatement().use { stmt ->
                    stmt.execute("SELECT pg_advisory_unlock_all()")
                }
                lock1.verifyHeld().shouldBeFalse()
                lock2.tryAcquire().shouldBeTrue()
                lock2.verifyHeld().shouldBeTrue()

                lock2.release()
                lock2.verifyHeld().shouldBeFalse()
                lock1.tryAcquire().shouldBeTrue()
            } finally {
                lock1.release()
                lock2.release()
            }
        }
    })
