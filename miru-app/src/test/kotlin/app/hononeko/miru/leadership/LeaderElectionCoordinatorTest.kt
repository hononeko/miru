package app.hononeko.miru.leadership

import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.jellyfin.toRuntimeOptions
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.toRuntimeOptions
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.service.AnalyticsMetric
import app.hononeko.miru.analytics.service.DecisionBreakdown
import app.hononeko.miru.analytics.service.OverviewStats
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.cleanupOnStartupFailure
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.adapter.jellyfin.JellyfinConfig
import app.hononeko.miru.config.LeaderElectionConfig
import app.hononeko.miru.config.MetricsConfig
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.TautulliImportConfig
import app.hononeko.miru.createCacheInvalidator
import app.hononeko.miru.createLeaderElectionCoordinator
import app.hononeko.miru.createServerRuntime
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.repository.ReferenceSnapshotMetadata
import app.hononeko.miru.registerLifecycleHandlers
import app.hononeko.miru.session.event.SessionEvent
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import app.hononeko.miru.http.SseShutdownController
import io.ktor.server.testing.testApplication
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
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions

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
                val appConfig =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                        metrics = MetricsConfig(enabled = false),
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("imports").toString()),
                        leaderElection = LeaderElectionConfig(enabled = false),
                    )
                val runtime =
                    createServerRuntime(appConfig = appConfig, appVersion = "test", databaseHandle = handle).shouldBeRight()
                val bundles = runtime.bundles

                // Disabled config returns null coordinator
                createLeaderElectionCoordinator(
                    appConfig = appConfig,
                    bundles = bundles,
                ) shouldBe null

                // Enabled config without Postgres throws IllegalArgumentException
                shouldThrow<IllegalArgumentException> {
                    createLeaderElectionCoordinator(
                        appConfig = appConfig.copy(leaderElection = LeaderElectionConfig(enabled = true)),
                        bundles = bundles,
                    )
                }

                // Exercise bundle-driven createCacheInvalidator across all runtime caches
                val now = System.currentTimeMillis()
                runtime.analyticsRuntime.statsCache.getOrCompute(
                    key =
                        StatsCacheKey(
                            generation = runtime.analyticsRuntime.statsCache.currentGeneration(),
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
                runtime.analyticsRuntime.statsCache.entryCount() shouldBe 1
                runtime.persistenceRuntime.mediaServerRepository.findAll().shouldBeRight()
                runtime.coreRuntime.webhookBundle.targetRepository.findAll().shouldBeRight()
                val serverSnapshotMeta = runtime.persistenceRuntime.mediaServerRepository as ReferenceSnapshotMetadata
                val prevServerGen = serverSnapshotMeta.snapshotGeneration()

                val invalidator = createCacheInvalidator(bundles)
                invalidator()
                runtime.analyticsRuntime.statsCache.entryCount() shouldBe 0
                serverSnapshotMeta.snapshotGeneration() shouldBe prevServerGen + 1

                // Exercise bundle-driven registerLifecycleHandlers + miruModule with leaderElectionCoordinator != null
                val fakeToken = FakeSharedLeaderLock().newToken()
                val pgAppConfig =
                    appConfig.copy(
                        database =
                            DatabaseConfig.Postgres(
                                url = "jdbc:postgresql://127.0.0.1:5432/miru",
                                user = "miru",
                                password = TestCredentials.password(seed = "leader-wiring"),
                            ),
                        leaderElection = LeaderElectionConfig(enabled = true, retryIntervalSeconds = 1, healthCheckIntervalSeconds = 1),
                    )
                val sseController = SseShutdownController()
                val coordinator =
                    createLeaderElectionCoordinator(
                        appConfig = pgAppConfig,
                        bundles = bundles,
                        sseShutdownController = sseController,
                        leaderLockFactory = { _, _ -> fakeToken },
                    )!!

                testApplication {
                    application {
                        registerLifecycleHandlers(
                            bundles = bundles,
                            leaderElectionCoordinator = coordinator,
                        )
                        miruModule(
                            config = pgAppConfig,
                            serverOptions =
                                HttpServerOptions(
                                    realtime = runtime.coreRuntime.mediaInfrastructure.mediaServerRegistry,
                                    manageRealtimeLifecycle = false,
                                    leadershipState = coordinator,
                                    sseShutdownController = sseController,
                                ),
                            auth = AuthRouteDeps(authService = runtime.authRuntime.authService),
                        )
                    }
                    startApplication()
                    pollUntil { coordinator.isLeader }
                    // Active SSE job is reset on leadership acquisition and valid until stop
                    sseController.current().isCancelled.shouldBeFalse()
                }
                coordinator.isLeader.shouldBeFalse()
                fakeToken.releaseCalls.get() shouldBe 1

                // Also exercise bundle-driven cleanupOnStartupFailure with leaderElectionCoordinator != null
                val handle2 = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("cleanup.db").toString())).shouldBeRight()
                val fakeToken2 = FakeSharedLeaderLock().newToken()
                val runtime2 =
                    createServerRuntime(
                        appConfig =
                            pgAppConfig.copy(
                                tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("imports2").toString()),
                            ),
                        appVersion = "test",
                        databaseHandle = handle2,
                        leaderLockFactory = { _, _ -> fakeToken2 },
                    ).shouldBeRight()
                cleanupOnStartupFailure(
                    bundles = runtime2.bundles,
                    leaderElectionCoordinator = runtime2.leaderElectionCoordinator,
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
                        sessionSecret = TestCredentials.sessionSecret(seed = "server-runtime"),
                    )
                val leaderConfig =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database =
                            DatabaseConfig.Postgres(
                                url = "jdbc:postgresql://localhost:5432/miru",
                                user = "miru",
                                password = TestCredentials.password(seed = "server-runtime"),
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
                    ).shouldBeRight()
                val coordinator = runtime.leaderElectionCoordinator!!
                coordinator.isLeader.shouldBeFalse()
                runtime.analyticsRuntime.statsCache.enabled.shouldBeFalse()
                runtime.server.start(wait = false)
                pollUntil { coordinator.isLeader }
                runtime.analyticsRuntime.statsCache.enabled.shouldBeTrue()
                runtime.coreRuntime.syncServices.webhookRail shouldBe runtime.coreRuntime.webhookBundle.rail
                runtime.persistenceRuntime.mediaServerRepository.findAll().shouldBeRight() shouldBe emptyList()
                runtime.authRuntime.authService.listAccounts().shouldBeRight() shouldBe emptyList()
                runtime.importRuntime.tautulliImportJobManager.createUpload("t.db").shouldBeRight()
                runtime.coreRuntime.metricsRuntime shouldBe null
                runtime.authRuntime.oidcClient shouldBe null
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
                    ).shouldBeRight()
                singleRuntime.leaderElectionCoordinator shouldBe null
                singleRuntime.analyticsRuntime.statsCache.enabled.shouldBeTrue()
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
    })
