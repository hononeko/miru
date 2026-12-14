package app.hononeko.miru.leadership

import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.jellyfin.toRuntimeOptions
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.toRuntimeOptions
import app.hononeko.miru.auth.Argon2Params
import app.hononeko.miru.auth.Argon2idPasswordHasher
import app.hononeko.miru.auth.AuthService
import app.hononeko.miru.auth.EmailMediaUserLinker
import app.hononeko.miru.cleanupOnStartupFailure
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.JellyfinConfig
import app.hononeko.miru.config.LeaderElectionConfig
import app.hononeko.miru.config.MetricsConfig
import app.hononeko.miru.config.PlexConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.TautulliImportConfig
import app.hononeko.miru.createCacheInvalidator
import app.hononeko.miru.createCoreServiceWiring
import app.hononeko.miru.createLeaderElectionCoordinator
import app.hononeko.miru.createServerRuntime
import app.hononeko.miru.ensureSseShutdownJob
import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.service.AnalyticsMetric
import app.hononeko.miru.analytics.service.DecisionBreakdown
import app.hononeko.miru.analytics.service.OverviewStats
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.repository.CachingWebhookTargetRepository
import app.hononeko.miru.persistence.repository.ExposedApiKeyRepository
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.persistence.repository.ExposedWebhookTargetRepository
import app.hononeko.miru.registerLifecycleHandlers
import app.hononeko.miru.session.SessionEvent
import arrow.core.Either
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.server.application.Application
import io.ktor.server.testing.testApplication
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import java.net.ServerSocket
import java.nio.file.Files
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private class FakeSharedLeaderLock {
    private val holder = AtomicReference<OwnerToken?>(null)
    private val heldByToken = mutableMapOf<OwnerToken, Boolean>()

    inner class OwnerToken : LeaderLock {
        val releaseCalls = AtomicInteger(0)

        override suspend fun tryAcquire(): Boolean {
            val current = holder.get()
            if (current === this) return true
            if (holder.compareAndSet(null, this)) {
                heldByToken[this] = true
                return true
            }
            return false
        }

        override suspend fun verifyHeld(): Boolean = holder.get() === this && heldByToken[this] == true

        override suspend fun release() {
            releaseCalls.incrementAndGet()
            heldByToken.remove(this)
            holder.compareAndSet(this, null)
        }
    }

    fun newToken(): OwnerToken = OwnerToken()

    fun dropCurrentHold() {
        val current = holder.get() ?: return
        heldByToken[current] = false
    }

    fun currentHolder(): OwnerToken? = holder.get()
}

private suspend fun pollUntil(
    timeoutMs: Long = 5_000L,
    condition: suspend () -> Boolean,
) {
    withTimeout(timeoutMs) {
        while (!condition()) {
            delay(20)
        }
    }
}

class LeaderElectionCoordinatorTest :
    FunSpec({
        test("LeadershipState.ALWAYS_LEADER reports true") {
            LeadershipState.ALWAYS_LEADER.isLeader shouldBe true
            LeadershipState.ALWAYS_LEADER.state.value shouldBe true
        }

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
            val secret = "super-secret-pg-password"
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
                            SQLException("auth failed for password=inline-pw and $secret")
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
            logText shouldNotContain "inline-pw"
            logText shouldContain "***"
        }

        test("LeaderElectionCoordinator enforces mutual exclusion, transition ordering, health-check recovery, and error handling") {
            shouldThrow<IllegalArgumentException> {
                LeaderElectionCoordinator(
                    leaderLock = FakeSharedLeaderLock().newToken(),
                    retryInterval = 0.seconds,
                    onLeadershipAcquired = {},
                    onLeadershipLost = {},
                )
            }
            shouldThrow<IllegalArgumentException> {
                LeaderElectionCoordinator(
                    leaderLock = FakeSharedLeaderLock().newToken(),
                    healthCheckInterval = 0.seconds,
                    onLeadershipAcquired = {},
                    onLeadershipLost = {},
                )
            }

            val sharedLock = FakeSharedLeaderLock()
            val token1 = sharedLock.newToken()
            val token2 = sharedLock.newToken()
            val events = CopyOnWriteArrayList<String>()

            lateinit var coord1: LeaderElectionCoordinator
            lateinit var coord2: LeaderElectionCoordinator

            coord1 =
                LeaderElectionCoordinator(
                    leaderLock = token1,
                    retryInterval = 25.milliseconds,
                    healthCheckInterval = 40.milliseconds,
                    onBeforeBecomeLeader = {
                        // Must run while isLeader is still false
                        coord1.isLeader.shouldBeFalse()
                        events += "c1:before"
                    },
                    onLeadershipAcquired = {
                        coord1.isLeader.shouldBeTrue()
                        events += "c1:acquired"
                    },
                    onLeadershipLost = {
                        // Lock must STILL be held while onLeadershipLost runs!
                        (sharedLock.currentHolder() === token1).shouldBeTrue()
                        delay(20)
                        events += "c1:lost(releaseCalls=${token1.releaseCalls.get()})"
                    },
                )
            coord2 =
                LeaderElectionCoordinator(
                    leaderLock = token2,
                    retryInterval = 25.milliseconds,
                    healthCheckInterval = 40.milliseconds,
                    onBeforeBecomeLeader = {
                        coord2.isLeader.shouldBeFalse()
                        events += "c2:before"
                    },
                    onLeadershipAcquired = {
                        coord2.isLeader.shouldBeTrue()
                        events += "c2:acquired"
                    },
                    onLeadershipLost = {
                        events += "c2:lost"
                    },
                )

            try {
                // Start idempotency
                coord1.start()
                coord1.start()
                pollUntil { coord1.isLeader && events.contains("c1:acquired") }

                coord2.start()
                delay(120)
                coord2.isLeader.shouldBeFalse()
                coord2.state.value.shouldBeFalse()

                // Stop c1 -> c1:lost must run BEFORE token1.release() (releaseCalls == 0), then c2 promotes
                coord1.stop()
                coord1.isLeader.shouldBeFalse()
                events shouldContain "c1:before"
                events shouldContain "c1:lost(releaseCalls=0)"
                token1.releaseCalls.get() shouldBe 1
                // Second stop() is a safe no-op
                coord1.stop()

                pollUntil { coord2.isLeader && events.contains("c2:acquired") }
                // Simulate health-check failure on c2
                sharedLock.dropCurrentHold()
                pollUntil { events.contains("c2:lost") }
                // Wait for c2 to re-acquire leadership
                pollUntil { coord2.isLeader && events.count { it == "c2:acquired" } >= 2 }
            } finally {
                coord1.stop()
                coord2.stop()
            }
        }

        test("LeaderElectionCoordinator recovers when onLeadershipAcquired throws and handles stop during late acquire") {
            val sharedLock = FakeSharedLeaderLock()
            val token = sharedLock.newToken()
            val attempts = AtomicInteger(0)
            val cleanedUp = AtomicInteger(0)
            lateinit var coord: LeaderElectionCoordinator
            coord =
                LeaderElectionCoordinator(
                    leaderLock = token,
                    retryInterval = 25.milliseconds,
                    healthCheckInterval = 50.milliseconds,
                    onLeadershipAcquired = {
                        if (attempts.incrementAndGet() == 1) {
                            throw IllegalStateException("worker boom")
                        }
                    },
                    onLeadershipLost = {
                        cleanedUp.incrementAndGet()
                    },
                )
            try {
                coord.start()
                pollUntil { attempts.get() >= 2 && coord.isLeader }
                cleanedUp.get() shouldBe 1
            } finally {
                coord.stop()
            }

            // Stop race: tryAcquire returns true right as coordinator stops
            val acquireEntered = CompletableDeferred<Unit>()
            val allowAcquireReturn = CompletableDeferred<Unit>()
            val released = AtomicBoolean(false)
            val acquiredWorkers = AtomicBoolean(false)
            val racingLock =
                object : LeaderLock {
                    override suspend fun tryAcquire(): Boolean {
                        acquireEntered.complete(Unit)
                        allowAcquireReturn.await()
                        return true
                    }

                    override suspend fun verifyHeld(): Boolean = false

                    override suspend fun release() {
                        released.set(true)
                    }
                }
            val racingCoord =
                LeaderElectionCoordinator(
                    leaderLock = racingLock,
                    retryInterval = 20.milliseconds,
                    healthCheckInterval = 40.milliseconds,
                    onLeadershipAcquired = { acquiredWorkers.set(true) },
                    onLeadershipLost = {},
                )
            racingCoord.start()
            acquireEntered.await()
            val stopJob = CoroutineScope(Dispatchers.Default).launch { racingCoord.stop() }
            delay(20)
            allowAcquireReturn.complete(Unit)
            stopJob.join()
            acquiredWorkers.get().shouldBeFalse()
            released.get().shouldBeTrue()
        }

        test("ServerInstanceRuntime, MediaServerRegistry, and TautulliImportJobManager are safely restartable") {
            val dir = Files.createTempDirectory("miru-restartable-test-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("restart.db").toString())).shouldBeRight()
            val stagingDir = dir.resolve("staging")
            val mediaServerRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val historyRepo = ExposedPlaybackHistoryRepository(handle)
            val plex =
                ServerInstanceRuntime(
                    provider = PlexMediaServerProvider(),
                    options = PlexConfig().toRuntimeOptions(),
                    databaseHandle = handle,
                    mediaServerRepository = mediaServerRepo,
                )
            val jellyfin =
                ServerInstanceRuntime(
                    provider = JellyfinMediaServerProvider(),
                    options = JellyfinConfig().toRuntimeOptions(),
                    databaseHandle = handle,
                    mediaServerRepository = mediaServerRepo,
                )
            val registry = MediaServerRegistry(listOf(plex, jellyfin), mediaServerRepo)
            val importManager =
                TautulliImportJobManager(
                    tautulliImporterService =
                        TautulliImporterService(MiruCanonicalHistoryImportPort(mediaServerRepo, userRepo, historyRepo)),
                    stagingDir = stagingDir,
                )

            try {
                registry.start()
                delay(50)
                registry.stop()

                // Restart after stop() and verify event forwarding works across recreated scopes
                registry.start()
                delay(50)
                val forwarded = CompletableDeferred<SessionEvent>()
                val collectScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val collectJob =
                    collectScope.launch {
                        forwarded.complete(registry.sessionEvents.first())
                    }
                delay(30)
                plex.sessionEngine.closeAllSessionsForServer("nonexistent-id").shouldBeRight()
                // Emit directly through sessionEngine isn't public, so verify runtime starts cleanly and stays active
                collectJob.cancel()
                collectScope.cancel()
                registry.stop()

                // TautulliImportJobManager start -> stop -> start
                importManager.createUpload("tautulli.db", "identity", 1024L).shouldBeRight()
                importManager.stop()
                importManager.start()
                importManager.createUpload("tautulli2.db", "identity", 1024L).shouldBeRight()
                importManager.stop()
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("createCacheInvalidator, createLeaderElectionCoordinator, and lifecycle integration coordinate startup and shutdown") {
            val dir = Files.createTempDirectory("miru-leader-wiring-test-")
            val dbPath = dir.resolve("wiring.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val statsCache = StatsResultCache(maxBytes = StatsResultCache.megabytes(1), ttlMs = 60_000L)
                val mediaServerRepo = CachingMediaServerRepository(ExposedMediaServerRepository(handle))
                val userRepo = ExposedUserRepository(handle)
                val historyRepo = ExposedPlaybackHistoryRepository(handle)
                val accountRepo = ExposedAuthAccountRepository(handle)
                val sessionRepo = ExposedAuthSessionRepository(handle)
                val targetRepo = CachingWebhookTargetRepository(ExposedWebhookTargetRepository(handle))
                val authConfig = AuthConfig(mode = AuthMode.NONE)
                val authService =
                    AuthService(
                        accountRepository = accountRepo,
                        sessionRepository = sessionRepo,
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = userRepo,
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                    )
                val appConfig =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 8080),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = authConfig,
                        metrics = MetricsConfig(enabled = false),
                        leaderElection = LeaderElectionConfig(enabled = false),
                    )
                val emailLinker = EmailMediaUserLinker(accountRepo, userRepo, authConfig)
                val wiring =
                    createCoreServiceWiring(
                        appConfig = appConfig,
                        appVersion = "test",
                        databaseHandle = handle,
                        mediaServerRepository = mediaServerRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = historyRepo,
                        sessionRepository = sessionRepo,
                        emailLinker = emailLinker,
                        accountRepository = accountRepo,
                    )

                // Disabled config returns null coordinator
                createLeaderElectionCoordinator(
                    appConfig = appConfig,
                    wiring = wiring,
                    tautulliImportJobManager = null,
                    invalidateAllCaches = {},
                    applicationProvider = { null },
                ) shouldBe null

                // Enabled config without Postgres throws IllegalArgumentException
                shouldThrow<IllegalArgumentException> {
                    createLeaderElectionCoordinator(
                        appConfig = appConfig.copy(leaderElection = LeaderElectionConfig(enabled = true)),
                        wiring = wiring,
                        tautulliImportJobManager = null,
                        invalidateAllCaches = {},
                        applicationProvider = { null },
                    )
                }

                // Exercise createCacheInvalidator across all 5 caches
                val now = System.currentTimeMillis()
                statsCache.getOrCompute(
                    key =
                        StatsCacheKey(
                            generation = statsCache.currentGeneration(),
                            endpoint = StatsCacheEndpoint.Overview,
                            serverId = null,
                            scopedUserIds = null,
                            viewerId = null,
                            period = "all",
                            metric = AnalyticsMetric.PLAYS,
                            utcDay = null,
                        ),
                    nowMs = now,
                ) {
                    Either.Right(
                        OverviewStats(
                            range = "all",
                            fromMs = null,
                            totalPlays = 1,
                            totalWatchDurationSec = 10,
                            activeUsers = 1,
                            playsPerDay = emptyList(),
                            topMovies = emptyList(),
                            topShows = emptyList(),
                            decisionBreakdown =
                                DecisionBreakdown(
                                    directPlay = 1,
                                    directStream = 0,
                                    transcode = 0,
                                    hwTranscode = 0,
                                    total = 1,
                                    directPlayPercent = 100.0,
                                    directStreamPercent = 0.0,
                                    transcodePercent = 0.0,
                                    hwTranscodePercent = 0.0,
                                ),
                        ),
                    )
                }.shouldBeRight()
                statsCache.entryCount() shouldBe 1
                mediaServerRepo.findAll().shouldBeRight()
                targetRepo.findAll().shouldBeRight()
                val prevServerGen = mediaServerRepo.snapshotGeneration()

                val invalidator =
                    createCacheInvalidator(
                        authService = authService,
                        statsCache = statsCache,
                        mediaServerRepository = mediaServerRepo,
                        webhookTargetRepository = targetRepo,
                        liveActiveSessionRepository = wiring.liveActiveSessionRepository,
                    )
                invalidator()
                statsCache.entryCount() shouldBe 0
                mediaServerRepo.snapshotGeneration() shouldBe prevServerGen + 1

                // Exercise registerLifecycleHandlers + miruModule with leaderElectionCoordinator != null
                val fakeToken = FakeSharedLeaderLock().newToken()
                val pgAppConfig =
                    appConfig.copy(
                        database = DatabaseConfig.Postgres("jdbc:postgresql://127.0.0.1:5432/miru", "miru", "pw"),
                        leaderElection = LeaderElectionConfig(enabled = true, retryIntervalSeconds = 1, healthCheckIntervalSeconds = 1),
                    )
                val appRef = AtomicReference<Application?>(null)
                val importManager =
                    TautulliImportJobManager(
                        tautulliImporterService =
                        TautulliImporterService(MiruCanonicalHistoryImportPort(mediaServerRepo, userRepo, historyRepo)),
                        stagingDir = dir.resolve("imports"),
                    )
                val coordinator =
                    createLeaderElectionCoordinator(
                        appConfig = pgAppConfig,
                        wiring = wiring,
                        tautulliImportJobManager = importManager,
                        invalidateAllCaches = invalidator,
                        applicationProvider = { appRef.get() },
                        leaderLockFactory = { _, _ -> fakeToken },
                    )!!

                testApplication {
                    application {
                        appRef.set(this)
                        registerLifecycleHandlers(
                            syncServices = wiring.syncServices,
                            databaseHandle = handle,
                            metricsRuntime = null,
                            realtime = wiring.mediaServerRegistry,
                            tautulliImportJobManager = importManager,
                            wiring.plexOAuthHttpClient,
                            wiring.jellyfinQuickConnectHttpClient,
                            leaderElectionCoordinator = coordinator,
                        )
                        miruModule(
                            config = pgAppConfig,
                            realtime = wiring.mediaServerRegistry,
                            authService = authService,
                            leadershipState = coordinator,
                        )
                    }
                    startApplication()
                    pollUntil { coordinator.isLeader }
                    // Active SSE job is reset on leadership acquisition and valid until stop
                    appRef.get()!!.ensureSseShutdownJob().isCancelled.shouldBeFalse()
                }
                coordinator.isLeader.shouldBeFalse()
                fakeToken.releaseCalls.get() shouldBe 1

                // Also exercise cleanupOnStartupFailure with leaderElectionCoordinator != null
                val handle2 = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("cleanup.db").toString())).shouldBeRight()
                val wiring2 =
                    createCoreServiceWiring(
                        appConfig = appConfig,
                        appVersion = "test",
                        databaseHandle = handle2,
                        mediaServerRepository = ExposedMediaServerRepository(handle2),
                        userRepository = ExposedUserRepository(handle2),
                        playbackHistoryRepository = ExposedPlaybackHistoryRepository(handle2),
                        sessionRepository = ExposedAuthSessionRepository(handle2),
                        emailLinker =
                            EmailMediaUserLinker(
                                ExposedAuthAccountRepository(handle2),
                                ExposedUserRepository(handle2),
                                authConfig,
                            ),
                    )
                val fakeToken2 = FakeSharedLeaderLock().newToken()
                val importManager2 =
                    TautulliImportJobManager(
                        tautulliImporterService =
                            TautulliImporterService(
                                MiruCanonicalHistoryImportPort(
                                    ExposedMediaServerRepository(handle2),
                                    ExposedUserRepository(handle2),
                                    ExposedPlaybackHistoryRepository(handle2),
                                ),
                            ),
                        stagingDir = dir.resolve("imports2"),
                    )
                val coordinator2 =
                    createLeaderElectionCoordinator(
                        appConfig = pgAppConfig,
                        wiring = wiring2,
                        tautulliImportJobManager = importManager2,
                        invalidateAllCaches = {},
                        applicationProvider = { null },
                        leaderLockFactory = { _, _ -> fakeToken2 },
                    )!!
                cleanupOnStartupFailure(
                    syncServices = wiring2.syncServices,
                    plexRuntimeManager = wiring2.mediaServerRegistry,
                    databaseHandle = handle2,
                    metricsRuntime = null,
                    tautulliImportJobManager = importManager2,
                    wiring2.plexOAuthHttpClient,
                    wiring2.jellyfinQuickConnectHttpClient,
                    leaderElectionCoordinator = coordinator2,
                )
                fakeToken2.releaseCalls.get() shouldBe 1
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("createServerRuntime wires leader election mode, follower initial state, and clean shutdown") {
            val dir = Files.createTempDirectory("miru-server-runtime-test-")
            try {
                val dbPath = dir.resolve("runtime.db").toString()
                val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
                val authConfig =
                    AuthConfig(
                        mode = AuthMode.LOCAL,
                        sessionSecret = "0123456789abcdef0123456789abcdef",
                    )
                val leaderConfig =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database =
                            DatabaseConfig.Postgres(
                                url = "jdbc:postgresql://localhost:5432/miru",
                                user = "miru",
                                password = "pw",
                            ),
                        session = SessionConfig(),
                        auth = authConfig,
                        leaderElection =
                            LeaderElectionConfig(
                                enabled = true,
                                retryIntervalSeconds = 1,
                                healthCheckIntervalSeconds = 1,
                            ),
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging1").toString()),
                    )
                val fakeToken = FakeSharedLeaderLock().newToken()
                val runtime =
                    createServerRuntime(
                        appConfig = leaderConfig,
                        appVersion = "test",
                        databaseHandle = handle,
                        leaderLockFactory = { _, _ -> fakeToken },
                    )
                val coordinator = runtime.leaderElectionCoordinator!!
                coordinator.isLeader.shouldBeFalse()
                runtime.statsCache.enabled.shouldBeFalse()
                runtime.server.start(wait = false)
                pollUntil { coordinator.isLeader }
                runtime.statsCache.enabled.shouldBeTrue()
                runtime.wiring.syncServices.webhookRail shouldBe runtime.wiring.webhookBundle.rail
                runtime.mediaServerRepository.findAll().shouldBeRight() shouldBe emptyList()
                runtime.authService.listAccounts().shouldBeRight() shouldBe emptyList()
                runtime.tautulliImportJobManager.createUpload("t.db").shouldBeRight()
                runtime.metricsRuntime shouldBe null
                runtime.oidcClient shouldBe null
                runtime.server.stop(100, 500)
                coordinator.isLeader.shouldBeFalse()
                (fakeToken.releaseCalls.get() >= 1).shouldBeTrue()

                val handle2 = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("single.db").toString())).shouldBeRight()
                val singleRuntime =
                    createServerRuntime(
                        appConfig =
                            leaderConfig.copy(
                                database = DatabaseConfig.Sqlite(dir.resolve("single.db").toString()),
                                leaderElection = LeaderElectionConfig(enabled = false),
                                tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging2").toString()),
                            ),
                        appVersion = "test",
                        databaseHandle = handle2,
                    )
                singleRuntime.leaderElectionCoordinator shouldBe null
                singleRuntime.statsCache.enabled.shouldBeTrue()
                singleRuntime.server.start(wait = false)
                singleRuntime.server.stop(100, 500)
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("LeaderElectionCoordinator releases advisory lock and retries when onBeforeBecomeLeader throws") {
            val sharedLock = FakeSharedLeaderLock()
            val token = sharedLock.newToken()
            val beforeAttempts = AtomicInteger(0)
            val acquiredCalls = AtomicInteger(0)
            val lostCalls = AtomicInteger(0)
            val externalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            val coord =
                LeaderElectionCoordinator(
                    leaderLock = token,
                    retryInterval = 25.milliseconds,
                    healthCheckInterval = 50.milliseconds,
                    onBeforeBecomeLeader = {
                        if (beforeAttempts.incrementAndGet() == 1) {
                            throw IllegalStateException("pre-leader hook boom")
                        }
                    },
                    onLeadershipAcquired = {
                        acquiredCalls.incrementAndGet()
                    },
                    onLeadershipLost = {
                        lostCalls.incrementAndGet()
                    },
                    scope = externalScope,
                )

            try {
                coord.start()
                pollUntil { beforeAttempts.get() >= 2 && coord.isLeader && acquiredCalls.get() == 1 }
                // First failure occurred before workers started, so onLeadershipLost was not invoked yet,
                // while leaderLock was released before retrying.
                lostCalls.get() shouldBe 0
                token.releaseCalls.get() shouldBe 1

                coord.stop()
                // Passing an external scope defaults ownsScope=false, so stop() does not cancel caller's scope.
                externalScope.isActive.shouldBeTrue()
                lostCalls.get() shouldBe 1
                token.releaseCalls.get() shouldBe 2
            } finally {
                coord.stop()
                externalScope.cancel()
            }
        }

        test("PostgresAdvisoryLeaderLock cancels active JDBC query and propagates CancellationException") {
            val enteredQuery = CompletableDeferred<Unit>()
            val queryCancelled = AtomicBoolean(false)
            val connClosed = AtomicBoolean(false)
            val cancelLatch = java.util.concurrent.CountDownLatch(1)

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
