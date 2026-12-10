package app.hononeko.miru

import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.adapter.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.jellyfin.toRuntimeOptions
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.toRuntimeOptions
import app.hononeko.miru.auth.Argon2Params
import app.hononeko.miru.auth.Argon2idPasswordHasher
import app.hononeko.miru.auth.AuthService
import app.hononeko.miru.auth.EmailMediaUserLinker
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.JellyfinConfig
import app.hononeko.miru.config.MetricsConfig
import app.hononeko.miru.config.PlexConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.leadership.LeaderElectionCoordinator
import app.hononeko.miru.leadership.LeaderLock
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedApiKeyRepository
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.service.StreamsAndUsersService
import app.hononeko.miru.session.SessionEvent
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.utils.io.readLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ApplicationShutdownTest :
    FunSpec({
        test("stopAllWithBudget returns empty summary when task list is empty") {
            val summary = stopAllWithBudget(OVERALL_SHUTDOWN_BUDGET, emptyList())
            summary.completed shouldBe emptyList()
            summary.failed shouldBe emptyList()
            summary.timedOut shouldBe emptyList()
            summary.errors shouldBe emptyMap()
        }

        test("stopAllWithBudget executes tasks concurrently rather than sequentially") {
            withContext(Dispatchers.Default) {
                val active = AtomicInteger(0)
                val maxActive = AtomicInteger(0)
                val tasks =
                    (1..5).map { idx ->
                        NamedShutdownTask("worker-$idx") {
                            val current = active.incrementAndGet()
                            maxActive.accumulateAndGet(current, ::maxOf)
                            delay(250.milliseconds)
                            active.decrementAndGet()
                        }
                    }

                val startMs = System.currentTimeMillis()
                val summary = stopAllWithBudget(2.seconds, tasks)
                val elapsedMs = System.currentTimeMillis() - startMs

                summary.completed shouldContainExactlyInAnyOrder listOf("worker-1", "worker-2", "worker-3", "worker-4", "worker-5")
                summary.failed shouldBe emptyList()
                summary.timedOut shouldBe emptyList()
                maxActive.get() shouldBe 5
                // Sequential execution would take >= 1250ms; parallel should finish well under 1000ms.
                elapsedMs shouldBeLessThan 1_000L
            }
        }

        test("stopAllWithBudget enforces single overall budget and names timed-out services") {
            withContext(Dispatchers.Default) {
                val tasks =
                    listOf(
                        NamedShutdownTask("fast-service") { delay(20.milliseconds) },
                        NamedShutdownTask("hanging-collector") { delay(10.seconds) },
                        NamedShutdownTask("hanging-webhook") { delay(10.seconds) },
                    )

                val startMs = System.currentTimeMillis()
                val summary = stopAllWithBudget(300.milliseconds, tasks)
                val elapsedMs = System.currentTimeMillis() - startMs

                summary.completed shouldBe listOf("fast-service")
                summary.failed shouldBe emptyList()
                summary.timedOut shouldContainExactlyInAnyOrder listOf("hanging-collector", "hanging-webhook")
                elapsedMs shouldBeGreaterThanOrEqual 250L
                elapsedMs shouldBeLessThan 900L

                logShutdownSummary(summary, 300.milliseconds, phase = "budget test")
            }
        }

        test("stopAllWithBudget isolates exceptions and self-cancellations from sibling tasks") {
            withContext(Dispatchers.Default) {
                val siblingStopped = AtomicBoolean(false)
                val tasks =
                    listOf(
                        NamedShutdownTask("failing-with-message") {
                            throw IllegalStateException("stop exploded")
                        },
                        NamedShutdownTask("failing-without-message") {
                            throw IllegalStateException()
                        },
                        NamedShutdownTask("self-cancelling") {
                            throw CancellationException("caller-cancelled")
                        },
                        NamedShutdownTask("healthy-sibling") {
                            delay(50.milliseconds)
                            siblingStopped.set(true)
                        },
                    )

                val summary = stopAllWithBudget(2.seconds, tasks)

                siblingStopped.get() shouldBe true
                summary.completed shouldBe listOf("healthy-sibling")
                summary.failed shouldContainExactlyInAnyOrder
                    listOf("failing-with-message", "failing-without-message", "self-cancelling")
                summary.timedOut shouldBe emptyList()
                summary.errors shouldContainKey "failing-with-message"
                summary.errors shouldContainKey "failing-without-message"
                summary.errors shouldContainKey "self-cancelling"

                logShutdownSummary(summary, 2.seconds, phase = "isolation test")
            }
        }

        test("buildBackgroundShutdownTasks includes realtime pipelines, multi-server syncs, runners, and metrics") {
            val dir = Files.createTempDirectory("miru-shutdown-tasks-")
            val dbPath = dir.resolve("tasks.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val mediaServerRepo = ExposedMediaServerRepository(handle)
                val libraryRepo = ExposedLibraryRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val historyRepo = ExposedPlaybackHistoryRepository(handle)
                val sessionRepo = ExposedAuthSessionRepository(handle)
                val plexRuntime =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(),
                        options = PlexConfig(baseUrl = "", token = "").toRuntimeOptions(),
                        databaseHandle = handle,
                        mediaServerRepository = mediaServerRepo,
                    )
                val jellyfinRuntime =
                    ServerInstanceRuntime(
                        provider = JellyfinMediaServerProvider(),
                        options = JellyfinConfig(baseUrl = "", apiKey = "").toRuntimeOptions(),
                        databaseHandle = handle,
                        mediaServerRepository = mediaServerRepo,
                    )
                val config =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 8080),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                        metrics = MetricsConfig(enabled = true, host = "127.0.0.1", port = 8080),
                    )
                val wiring =
                    createCoreServiceWiring(
                        appConfig = config,
                        appVersion = "test",
                        databaseHandle = handle,
                        mediaServerRepository = mediaServerRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = historyRepo,
                        sessionRepository = sessionRepo,
                        emailLinker = EmailMediaUserLinker(ExposedAuthAccountRepository(handle), userRepo, config.auth),
                    )
                val metricsRuntime =
                    createMetricsRuntime(
                        appConfig = config,
                        libraryRepository = libraryRepo,
                        mediaServerRepository = mediaServerRepo,
                        mediaServerRegistry = wiring.mediaServerRegistry,
                    )

                val tasks =
                    buildBackgroundShutdownTasks(
                        syncServices = wiring.syncServices,
                        realtimes = listOf(plexRuntime, jellyfinRuntime),
                        metricsRuntime = metricsRuntime,
                    )
                val names = tasks.map { it.name }
                names shouldContainExactlyInAnyOrder
                    listOf(
                        "realtime-pipeline-1",
                        "realtime-pipeline-2",
                        "stream-guardrail-runner",
                        "webhook-sources",
                        "webhook-rail",
                        "webhook-dispatcher",
                        "auth-session-cleanup",
                        "scheduled-jobs",
                        "metrics-service",
                    )

                // Exercise stopping all tasks under budget via cleanupOnStartupFailure too.
                val stagingDir = dir.resolve("import-staging")
                val importJobManager =
                    TautulliImportJobManager(
                        tautulliImporterService =
                            TautulliImporterService(
                                importPort =
                                    MiruCanonicalHistoryImportPort(
                                        mediaServerRepository = mediaServerRepo,
                                        userRepository = userRepo,
                                        playbackHistoryRepository = historyRepo,
                                    ),
                            ),
                        stagingDir = stagingDir,
                    )
                importJobManager.createUpload("tautulli.db", "identity", 1024L).shouldBeRight()
                Files.list(stagingDir).use { it.count() } shouldBe 1L

                val tasksWithImporter =
                    buildBackgroundShutdownTasks(
                        syncServices = wiring.syncServices,
                        realtimes = listOf(plexRuntime, jellyfinRuntime),
                        metricsRuntime = metricsRuntime,
                        tautulliImportJobManager = importJobManager,
                    )
                tasksWithImporter.map { it.name } shouldContainExactlyInAnyOrder
                    (names + "tautulli-import-jobs")

                cleanupOnStartupFailure(
                    syncServices = wiring.syncServices,
                    plexRuntimeManager = wiring.mediaServerRegistry,
                    databaseHandle = handle,
                    metricsRuntime = metricsRuntime,
                    tautulliImportJobManager = importJobManager,
                    wiring.plexOAuthHttpClient,
                    wiring.jellyfinQuickConnectHttpClient,
                    wiring.mediaServerHttpEngine,
                )
                wiring.mediaServerHttpEngine.isClosed shouldBe true
                Files.list(stagingDir).use { it.count() } shouldBe 0L
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("registerLifecycleHandlers coordinates with miruModule so realtime starts and stops once in parallel") {
            val dir = Files.createTempDirectory("miru-lifecycle-coord-")
            val dbPath = dir.resolve("coord.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val started = AtomicInteger(0)
            val stopped = AtomicInteger(0)
            val fakeRealtime =
                object : RealtimeLifecycle {
                    override fun start() {
                        started.incrementAndGet()
                    }

                    override suspend fun stop() {
                        delay(50.milliseconds)
                        stopped.incrementAndGet()
                    }
                }
            try {
                val mediaServerRepo = ExposedMediaServerRepository(handle)
                val libraryRepo = ExposedLibraryRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val plexRuntime =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(),
                        options = PlexConfig("", "").toRuntimeOptions(),
                        databaseHandle = handle,
                        mediaServerRepository = mediaServerRepo,
                    )
                val registry = MediaServerRegistry(listOf(plexRuntime), mediaServerRepo)
                val syncServices = createSyncServices(registry, libraryRepo, userRepo)
                val config =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 8080),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                    )

                // Order 1: miruModule called first, then registerLifecycleHandlers with same realtime instance.
                testApplication {
                    application {
                        miruModule(config = config, realtime = fakeRealtime)
                        registerLifecycleHandlers(
                            syncServices = syncServices,
                            databaseHandle = handle,
                            metricsRuntime = null,
                            realtime = fakeRealtime,
                        )
                    }
                    startApplication()
                    started.get() shouldBe 1
                    stopped.get() shouldBe 0
                }

                started.get() shouldBe 1
                stopped.get() shouldBe 1

                // Order 2 (production order): registerLifecycleHandlers first, then miruModule with same realtime.
                val syncServices2 = createSyncServices(registry, libraryRepo, userRepo)
                testApplication {
                    application {
                        registerLifecycleHandlers(
                            syncServices = syncServices2,
                            databaseHandle = handle,
                            metricsRuntime = null,
                            realtime = fakeRealtime,
                        )
                        miruModule(config = config, realtime = fakeRealtime)
                    }
                    startApplication()
                    started.get() shouldBe 2
                    stopped.get() shouldBe 1
                }

                started.get() shouldBe 2
                stopped.get() shouldBe 2
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("SSE /api/v1/streams/events closes immediately on ApplicationStopping without waiting for keepalive") {
            val dir = Files.createTempDirectory("miru-sse-shutdown-")
            val dbPath = dir.resolve("sse.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val userRepo = ExposedUserRepository(handle)
                val authConfig = AuthConfig(mode = AuthMode.NONE)
                val authService =
                    AuthService(
                        accountRepository = ExposedAuthAccountRepository(handle),
                        sessionRepository = ExposedAuthSessionRepository(handle),
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = userRepo,
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                    )
                val streamsService =
                    StreamsAndUsersService(
                        activeSessionRepository = ExposedActiveSessionRepository(handle),
                        userRepository = userRepo,
                        playbackHistoryRepository = ExposedPlaybackHistoryRepository(handle),
                    )
                val appConfig =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 8080),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = authConfig,
                    )
                val eventsFlow = MutableSharedFlow<SessionEvent>(extraBufferCapacity = 16)

                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            authService = authService,
                            streamsAndUsersService = streamsService,
                            sessionEvents = eventsFlow,
                            sseKeepaliveInterval = 30.seconds,
                        )
                    }
                    startApplication()

                    val snapshotReceived = CompletableDeferred<Unit>()
                    val sseTask =
                        async {
                            client.prepareGet("/api/v1/streams/events").execute { response ->
                                response.status shouldBe HttpStatusCode.OK
                                val channel = response.bodyAsChannel()
                                val firstLine = channel.readLine()
                                firstLine shouldContain "event: snapshot"
                                snapshotReceived.complete(Unit)
                                while (!channel.isClosedForRead) {
                                    channel.readLine() ?: break
                                }
                            }
                        }

                    withTimeout(5.seconds) {
                        snapshotReceived.await()
                    }

                    val stopStartMs = System.currentTimeMillis()
                    application.monitor.raise(ApplicationStopping, application)
                    withTimeout(2.seconds) {
                        sseTask.await()
                    }
                    val closeElapsedMs = System.currentTimeMillis() - stopStartMs
                    // Keepalive is 30s; shutdown signal must terminate the SSE stream immediately.
                    closeElapsedMs shouldBeLessThan 1_000L

                    // New SSE connections after shutdown signal also exit immediately.
                    client.prepareGet("/api/v1/streams/events").execute { lateResponse ->
                        lateResponse.status shouldBe HttpStatusCode.OK
                        val lateChannel = lateResponse.bodyAsChannel()
                        while (!lateChannel.isClosedForRead) {
                            lateChannel.readLine() ?: break
                        }
                    }
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("buildMainServer configures Netty shutdown timeouts and closes real Netty SSE stream promptly on stop") {
            val dir = Files.createTempDirectory("miru-netty-shutdown-")
            val dbPath = dir.resolve("netty.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val httpClient = HttpClient(Java)
            try {
                val appVersion = "test-netty"
                val authConfig = AuthConfig(mode = AuthMode.NONE)
                val appConfig =
                    AppConfig(
                        server = ServerConfig(host = "127.0.0.1", port = 0),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = authConfig,
                        metrics = MetricsConfig(enabled = false),
                    )
                val statsCache = StatsResultCache(maxBytes = StatsResultCache.megabytes(1), ttlMs = 60_000L)
                val mediaServerRepo = ExposedMediaServerRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val playbackHistoryRepo = ExposedPlaybackHistoryRepository(handle)
                val accountRepo = ExposedAuthAccountRepository(handle)
                val sessionRepo = ExposedAuthSessionRepository(handle)
                val emailLinker = EmailMediaUserLinker(accountRepo, userRepo, authConfig)
                val authService =
                    AuthService(
                        accountRepository = accountRepo,
                        sessionRepository = sessionRepo,
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = userRepo,
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                        emailLinker = emailLinker,
                    )
                val wiring =
                    createCoreServiceWiring(
                        appConfig = appConfig,
                        appVersion = appVersion,
                        databaseHandle = handle,
                        mediaServerRepository = mediaServerRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = playbackHistoryRepo,
                        sessionRepository = sessionRepo,
                        emailLinker = emailLinker,
                        accountRepository = accountRepo,
                    )
                val server =
                    buildMainServer(
                        appConfig = appConfig,
                        appVersion = appVersion,
                        databaseHandle = handle,
                        wiring = wiring,
                        authService = authService,
                        oidcClient = null,
                        oidcAuthService = null,
                        tautulliImporterService =
                            createTautulliImporterService(mediaServerRepo, userRepo, playbackHistoryRepo, appConfig, accountRepo) {},
                        analyticsServices =
                            createAnalyticsServices(
                                playbackHistoryRepo,
                                userRepo,
                                mediaServerRepo,
                                accountRepo,
                                statsCache,
                                wiring.libraryRepository,
                            ),
                        metricsRuntime = null,
                        mediaServerManagementService =
                            createMediaServerManagementService(appConfig, wiring, mediaServerRepo, null, authService),
                    )

                server.engineConfig.shutdownGracePeriod shouldBe NETTY_SHUTDOWN_GRACE_PERIOD_MS
                server.engineConfig.shutdownTimeout shouldBe NETTY_SHUTDOWN_TIMEOUT_MS

                server.start(wait = false)
                val boundPort = server.engine.resolvedConnectors().first().port

                val snapshotReceived = CompletableDeferred<Unit>()
                val sseClientTask =
                    async(Dispatchers.IO) {
                        httpClient.prepareGet("http://127.0.0.1:$boundPort/api/v1/streams/events").execute { response ->
                            response.status shouldBe HttpStatusCode.OK
                            val channel = response.bodyAsChannel()
                            val firstLine = channel.readLine()
                            firstLine shouldContain "event: snapshot"
                            snapshotReceived.complete(Unit)
                            try {
                                while (!channel.isClosedForRead) {
                                    channel.readLine() ?: break
                                }
                            } catch (_: ClosedByteChannelException) {
                                // Netty may close the SSE socket before flushing the final HTTP/1.1 chunk terminator on stop.
                            } catch (_: IOException) {
                                // Treat abrupt EOF/connection reset during server stop the same as clean stream EOF.
                            }
                        }
                    }

                withTimeout(5.seconds) {
                    snapshotReceived.await()
                }

                val stopStartMs = System.currentTimeMillis()
                withContext(Dispatchers.IO) {
                    server.stop(NETTY_SHUTDOWN_GRACE_PERIOD_MS, NETTY_SHUTDOWN_TIMEOUT_MS)
                }
                withTimeout(2.seconds) {
                    sseClientTask.await()
                }
                val stopElapsedMs = System.currentTimeMillis() - stopStartMs
                // SSE stream closes on ApplicationStopPreparing, so Netty shuts down within grace+budget rather than hanging.
                stopElapsedMs shouldBeLessThan 4_000L
                wiring.mediaServerHttpEngine.isClosed shouldBe true
            } finally {
                httpClient.close()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("stopLeaderCoordinatorWithBudget bounds a stalled leader stop and LeaderElectionCoordinator bounds release") {
            val acquired = CompletableDeferred<Unit>()
            val releaseGate = CompletableDeferred<Unit>()
            val stalledLock =
                object : LeaderLock {
                    override suspend fun tryAcquire(): Boolean {
                        acquired.complete(Unit)
                        return true
                    }

                    override suspend fun verifyHeld(): Boolean = true

                    override suspend fun release() {
                        releaseGate.await()
                    }
                }
            val coordinator =
                LeaderElectionCoordinator(
                    leaderLock = stalledLock,
                    retryInterval = 20.milliseconds,
                    healthCheckInterval = 10.seconds,
                    onLeadershipAcquired = {},
                    onLeadershipLost = {},
                    releaseTimeout = 100.milliseconds,
                )

            try {
                coordinator.start()
                withTimeout(5.seconds) { acquired.await() }
                val startMs = System.currentTimeMillis()
                val completed =
                    stopLeaderCoordinatorWithBudget(
                        coordinator = coordinator,
                        budget = 2.seconds,
                        phase = "unit test",
                    )
                val elapsedMs = System.currentTimeMillis() - startMs

                // releaseTimeout bounds the stalled leaderLock.release() inside NonCancellable so stop completes promptly.
                completed shouldBe true
                elapsedMs shouldBeLessThan 1_500L
            } finally {
                releaseGate.complete(Unit)
                coordinator.stop()
            }

            // Also verify stopLeaderCoordinatorWithBudget returns false when coordinator.stop() exceeds budget.
            val lostEntered = CompletableDeferred<Unit>()
            val slowCoordinator =
                LeaderElectionCoordinator(
                    leaderLock =
                        object : LeaderLock {
                            override suspend fun tryAcquire(): Boolean = true

                            override suspend fun verifyHeld(): Boolean = true

                            override suspend fun release() = Unit
                        },
                    retryInterval = 20.milliseconds,
                    healthCheckInterval = 10.seconds,
                    onLeadershipAcquired = {},
                    onLeadershipLost = {
                        lostEntered.complete(Unit)
                        delay(300.milliseconds)
                    },
                    releaseTimeout = 200.milliseconds,
                )
            try {
                slowCoordinator.start()
                withTimeout(5.seconds) {
                    while (!slowCoordinator.isLeader) {
                        delay(15.milliseconds)
                    }
                }
                val completedWithinTightBudget =
                    stopLeaderCoordinatorWithBudget(
                        coordinator = slowCoordinator,
                        budget = 50.milliseconds,
                        phase = "unit test timeout",
                    )
                completedWithinTightBudget shouldBe false
                lostEntered.isCompleted shouldBe true
            } finally {
                slowCoordinator.stop()
            }
        }
    })
