package app.hononeko.miru

import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.toRuntimeOptions
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.MetricsConfig
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.TautulliImportConfig
import app.hononeko.miru.leadership.LeaderElectionCoordinator
import app.hononeko.miru.leadership.LeaderLock
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.runtime.buildAllShutdownTasks
import app.hononeko.miru.runtime.testLifecycleBundle
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.session.event.SessionEvent
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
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
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.StreamingRouteDeps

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

        test("buildAllShutdownTasks across runtime bundles includes realtime, runners, metrics, and import managers") {
            val dir = Files.createTempDirectory("miru-shutdown-tasks-")
            val dbPath = dir.resolve("tasks.db").toString()
            val stagingDir = dir.resolve("import-staging")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val config =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                        metrics = MetricsConfig(enabled = true, host = "127.0.0.1", port = 0),
                        tautulliImport = TautulliImportConfig(tmpDir = stagingDir.toString()),
                    )
                val runtime = createServerRuntime(appConfig = config, appVersion = "test", databaseHandle = handle).shouldBeRight()
                val names = buildAllShutdownTasks(runtime.bundles).map { it.name }
                runtime.coreRuntime.leaderLifecycles.first().name shouldBe "notification-policy-router"
                names shouldContainExactlyInAnyOrder
                    listOf(
                        "notification-policy-router",
                        "realtime-pipeline",
                        "stream-guardrail-runner",
                        "webhook-sources",
                        "webhook-rail",
                        "webhook-dispatcher",
                        "inbound-webhook-receiver",
                        "auth-session-cleanup",
                        "scheduled-jobs",
                        "metrics-service",
                        "tautulli-import-jobs",
                        "jellystat-import-jobs",
                        "tracearr-import-jobs",
                        "streamystats-import-jobs",
                        "server-history-import-jobs",
                        "duplicate-reconciliation-jobs",
                        "playback-reporting-import-jobs",
                    )

                // Exercise stopping all tasks under budget via bundle-driven cleanupOnStartupFailure too.
                runtime.importRuntime.tautulliImportJobManager.createUpload("tautulli.db", "identity", 1024L).shouldBeRight()
                Files.list(stagingDir).use { it.count() } shouldBe 1L

                cleanupOnStartupFailure(
                    bundles = runtime.bundles,
                    leaderElectionCoordinator = runtime.leaderElectionCoordinator,
                )
                runtime.coreRuntime.mediaInfrastructure.mediaServerHttpEngine.isClosed shouldBe true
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

                // Order 1: miruModule called first with manageRealtimeLifecycle=false, then registerLifecycleHandlers.
                val bundle1 = testLifecycleBundle(name = "coord-1", syncServices = syncServices, realtime = fakeRealtime)
                testApplication {
                    application {
                        miruModule(
                            config = config,
                            serverOptions = HttpServerOptions(realtime = fakeRealtime, manageRealtimeLifecycle = false),
                        )
                        registerLifecycleHandlers(bundles = listOf(bundle1))
                    }
                    startApplication()
                    started.get() shouldBe 1
                    stopped.get() shouldBe 0
                }

                started.get() shouldBe 1
                stopped.get() shouldBe 1

                // Order 2 (production order): registerLifecycleHandlers first, then miruModule with manageRealtimeLifecycle=false.
                val syncServices2 = createSyncServices(registry, libraryRepo, userRepo)
                val bundle2 = testLifecycleBundle(name = "coord-2", syncServices = syncServices2, realtime = fakeRealtime)
                testApplication {
                    application {
                        registerLifecycleHandlers(bundles = listOf(bundle2))
                        miruModule(
                            config = config,
                            serverOptions = HttpServerOptions(realtime = fakeRealtime, manageRealtimeLifecycle = false),
                        )
                    }
                    startApplication()
                    started.get() shouldBe 2
                    stopped.get() shouldBe 1
                }

                started.get() shouldBe 2
                stopped.get() shouldBe 2
            } finally {
                handle.close()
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
                            serverOptions = HttpServerOptions(sseKeepaliveInterval = 30.seconds),
                            auth = AuthRouteDeps(authService = authService),
                            streaming =
                                StreamingRouteDeps(
                                streamsAndUsersService = streamsService,
                                sessionEvents = eventsFlow,
                                ),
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
            val httpClient = HttpClient(OkHttp)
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
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging").toString()),
                    )
                val runtime = createServerRuntime(appConfig = appConfig, appVersion = appVersion, databaseHandle = handle).shouldBeRight()
                val server = runtime.server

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
                runtime.coreRuntime.mediaInfrastructure.mediaServerHttpEngine.isClosed shouldBe true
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
