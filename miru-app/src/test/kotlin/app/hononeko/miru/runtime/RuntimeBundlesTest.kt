package app.hononeko.miru.runtime

import app.hononeko.miru.NamedShutdownTask
import app.hononeko.miru.StartupCleanupStack
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.adapter.SessionControlCapability
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.ServerOriginViolationException
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.plex.PlexOAuthClient
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.auth.publicApi
import app.hononeko.miru.http.auth.requireFeatureFlag
import app.hononeko.miru.cleanupOnStartupFailure
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.ArtworkCacheConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.IntegrationsConfig
import app.hononeko.miru.config.LeaderElectionConfig
import app.hononeko.miru.config.MediaServersConfig
import app.hononeko.miru.config.MetricsConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.config.OidcConfig
import app.hononeko.miru.config.SeerrIntegrationConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.TautulliImportConfig
import app.hononeko.miru.createCacheInvalidator
import app.hononeko.miru.createLeaderElectionCoordinator
import app.hononeko.miru.createServerRuntime
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.core.CanonicalHistoryImportPort
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.reconcile.DuplicateReconciliationJobManager
import app.hononeko.miru.importer.server.MediaServerHistoryImportJobManager
import app.hononeko.miru.importer.tracearr.TracearrImportJobManager
import app.hononeko.miru.importer.tracearr.TracearrImporterService
import app.hononeko.miru.integration.ExternalIntegrationConfigSpec
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.leadership.LeaderLock
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.RollupReconcileSummary
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ReferenceSnapshotMetadata
import app.hononeko.miru.registerLifecycleHandlers
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.scheduler.builtin.BuiltInScheduledJobs
import app.hononeko.miru.service.JellyfinQuickConnectService
import app.hononeko.miru.session.LiveActiveSessionRepository
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

private class RecordingRealtimeLifecycle : RealtimeLifecycle {
    val startCalls = AtomicInteger(0)
    val stopCalls = AtomicInteger(0)

    override fun start() {
        startCalls.incrementAndGet()
    }

    override suspend fun stop() {
        stopCalls.incrementAndGet()
    }
}

private class SingleNodeTestLeaderLock : LeaderLock {
    private val held = AtomicBoolean(false)
    val releaseCalls = AtomicInteger(0)

    override suspend fun tryAcquire(): Boolean = held.compareAndSet(false, true)

    override suspend fun verifyHeld(): Boolean = held.get()

    override suspend fun release() {
        if (held.compareAndSet(true, false)) {
            releaseCalls.incrementAndGet()
        }
    }
}

private suspend fun pollUntilCondition(
    timeoutMs: Long = 5_000L,
    condition: () -> Boolean,
) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return
        delay(25)
    }
    condition().shouldBeTrue()
}

class RuntimeBundlesTest :
    FunSpec({
        test("RuntimeLifecycle helpers iterate all bundles, deduplicate shutdown tasks, and isolate failures") {
            val events = CopyOnWriteArrayList<String>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope.launch { delay(60_000) }

            val bundleA =
                object : RuntimeBundle {
                    override val name: String = "bundle-a"
                    override val cacheInvalidatables: List<CacheInvalidatable> =
                        listOf(CacheInvalidatable { events += "inv-a" })
                    override val leaderLifecycles: List<LeaderManagedLifecycle> =
                        listOf(
                            leaderManagedLifecycle("worker-a", start = { events += "start-a" }, stop = { events += "stop-a" }),
                            leaderManagedLifecycle("shared-job", start = { events += "start-shared" }, stop = { events += "stop-shared" }),
                        )
                    override val alwaysOnStartHooks: List<() -> Unit> =
                        buildList { add { events += "always-start-a" } }
                    override val alwaysOnShutdownTasks: List<NamedShutdownTask> =
                        listOf(
                            NamedShutdownTask("shared-job") { events += "stop-shared-always" },
                            NamedShutdownTask("always-a") { events += "stop-always-a" },
                        )
                    override val scopeShutdownHooks: List<() -> Unit> =
                        listOf(
                            { error("boom hook") },
                            { drainCoroutineScope(scope, 2.seconds, "test-scope") },
                        )
                    override val closeables: List<AutoCloseable> =
                        listOf(
                            AutoCloseable { error("boom close") },
                            AutoCloseable { events += "close-a" },
                        )
                }

            val bundleB =
                object : RuntimeBundle {
                    override val name: String = "bundle-b"
                    override val cacheInvalidatables: List<CacheInvalidatable> =
                        listOf(CacheInvalidatable { events += "inv-b" })
                    override val leaderLifecycles: List<LeaderManagedLifecycle> =
                        listOf(
                            leaderManagedLifecycle("worker-b", start = { events += "start-b" }, stop = { events += "stop-b" }),
                        )
                    override val scopeShutdownHooks: List<() -> Unit> =
                        buildList { add { events += "scope-b" } }
                    override val closeables: List<AutoCloseable> =
                        listOf(AutoCloseable { events += "close-b" })
                }

            val bundles = listOf(bundleA, bundleB)
            createCacheInvalidator(bundles)()
            startLeaderManagedLifecycles(bundles)
            startAlwaysOnRuntimeHooks(bundles)
            val allTasks = buildAllShutdownTasks(bundles)
            allTasks.map { it.name } shouldContainExactly listOf("worker-a", "shared-job", "worker-b", "always-a")
            allTasks.forEach { it.stop() }
            runRuntimeScopeShutdownHooks(bundles)
            closeRuntimeResources(bundles, phase = "unit-test")

            scope.isActive.shouldBeFalse()
            events shouldContainExactly
                listOf(
                    "inv-a",
                    "inv-b",
                    "start-b",
                    "start-a",
                    "start-shared",
                    "always-start-a",
                    "stop-a",
                    "stop-shared",
                    "stop-b",
                    "stop-always-a",
                    "scope-b",
                    "close-a",
                    "close-b",
                )
        }

        test("HttpServerOptions.manageRealtimeLifecycle separates miruModule standalone lifecycle from registerLifecycleHandlers") {
            val realtime = RecordingRealtimeLifecycle()
            val events = CopyOnWriteArrayList<String>()
            val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            val bundle =
                object : RuntimeBundle {
                    override val name: String = "test-core"
                    override val leaderLifecycles: List<LeaderManagedLifecycle> =
                        listOf(
                            leaderManagedLifecycle(
                                name = "realtime-pipeline",
                                start = realtime::start,
                                stop = realtime::stop,
                            ),
                            leaderManagedLifecycle("worker-1", start = { events += "worker-start" }, stop = { events += "worker-stop" }),
                        )
                    override val alwaysOnStartHooks: List<() -> Unit> = buildList { add { events += "metrics-start" } }
                    override val alwaysOnShutdownTasks: List<NamedShutdownTask> =
                        listOf(NamedShutdownTask("metrics-service") { events += "metrics-stop" })
                    override val scopeShutdownHooks: List<() -> Unit> =
                        buildList { add { drainCoroutineScope(workerScope, 1.seconds, "worker") } }
                    override val closeables: List<AutoCloseable> = listOf(AutoCloseable { events += "resource-closed" })
                }

            val config =
                AppConfig(
                    server = ServerConfig("127.0.0.1", 0),
                    database = DatabaseConfig.Sqlite(":memory:"),
                    session = SessionConfig(),
                    auth = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = "0123456789abcdef0123456789abcdef"),
                )

            // With manageRealtimeLifecycle=false, registerLifecycleHandlers exclusively owns start/stop
            testApplication {
                application {
                    registerLifecycleHandlers(bundles = listOf(bundle))
                    miruModule(
                        config = config,
                        serverOptions = HttpServerOptions(realtime = realtime, manageRealtimeLifecycle = false),
                    )
                }
                client.get("/healthz").status shouldBe HttpStatusCode.OK
            }

            realtime.startCalls.get() shouldBe 1
            realtime.stopCalls.get() shouldBe 1
            workerScope.isActive.shouldBeFalse()
            events shouldContainExactlyInAnyOrder listOf("worker-start", "metrics-start", "worker-stop", "metrics-stop", "resource-closed")

            // Standalone miruModule with manageRealtimeLifecycle=false does NOT start or stop realtime
            val unmanagedRealtime = RecordingRealtimeLifecycle()
            testApplication {
                application {
                    miruModule(
                        config = config,
                        serverOptions = HttpServerOptions(realtime = unmanagedRealtime, manageRealtimeLifecycle = false),
                    )
                }
                client.get("/healthz").status shouldBe HttpStatusCode.OK
            }
            unmanagedRealtime.startCalls.get() shouldBe 0
            unmanagedRealtime.stopCalls.get() shouldBe 0

            // Standalone miruModule with default manageRealtimeLifecycle=true starts and stops realtime once
            val standaloneRealtime = RecordingRealtimeLifecycle()
            testApplication {
                application {
                    miruModule(
                        config = config,
                        serverOptions = HttpServerOptions(realtime = standaloneRealtime),
                    )
                }
                client.get("/healthz").status shouldBe HttpStatusCode.OK
            }
            standaloneRealtime.startCalls.get() shouldBe 1
            standaloneRealtime.stopCalls.get() shouldBe 1
        }

        test("bundle-driven LeaderElectionCoordinator and cleanupOnStartupFailure manage HA lifecycles and caches uniformly") {
            val events = CopyOnWriteArrayList<String>()
            val bundle =
                object : RuntimeBundle {
                    override val name: String = "ha-bundle"
                    override val cacheInvalidatables: List<CacheInvalidatable> =
                        listOf(CacheInvalidatable { events += "cache-invalidated" })
                    override val leaderLifecycles: List<LeaderManagedLifecycle> =
                        listOf(
                            leaderManagedLifecycle(
                                name = "ha-worker",
                                start = { events += "leader-start" },
                                stop = { events += "leader-stop" },
                            ),
                        )
                    override val alwaysOnStartHooks: List<() -> Unit> = buildList { add { events += "always-start" } }
                    override val alwaysOnShutdownTasks: List<NamedShutdownTask> =
                        listOf(NamedShutdownTask("always-stop-task") { events += "always-stop" })
                    override val scopeShutdownHooks: List<() -> Unit> = buildList { add { events += "scope-cancel" } }
                    override val closeables: List<AutoCloseable> = listOf(AutoCloseable { events += "resource-close" })
                }

            val pgLeaderConfig =
                AppConfig(
                    server = ServerConfig("127.0.0.1", 0),
                    database = DatabaseConfig.Postgres("jdbc:postgresql://localhost:5432/miru", "miru", "pw"),
                    session = SessionConfig(),
                    auth = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = "0123456789abcdef0123456789abcdef"),
                    leaderElection = LeaderElectionConfig(enabled = true, retryIntervalSeconds = 1, healthCheckIntervalSeconds = 1),
                )

            // Disabled config returns null coordinator
            createLeaderElectionCoordinator(
                appConfig = pgLeaderConfig.copy(leaderElection = LeaderElectionConfig(enabled = false)),
                bundles = listOf(bundle),
            ).shouldBeNull()

            val lock = SingleNodeTestLeaderLock()
            val coordinator =
                createLeaderElectionCoordinator(
                    appConfig = pgLeaderConfig,
                    bundles = listOf(bundle),
                    leaderLockFactory = { _, _ -> lock },
                    onBeforeLeaderReady = { events += "before-leader-ready" },
                ).shouldNotBeNull()

            coordinator.start()
            pollUntilCondition { coordinator.isLeader && "leader-start" in events }

            // Startup-failure cleanup stops leader coordinator, runs always-on tasks, cancels scopes, and closes resources
            cleanupOnStartupFailure(bundles = listOf(bundle), leaderElectionCoordinator = coordinator)

            coordinator.isLeader.shouldBeFalse()
            lock.releaseCalls.get() shouldBe 1
            events shouldContainExactly
                listOf(
                    "before-leader-ready",
                    "cache-invalidated",
                    "leader-start",
                    "cache-invalidated",
                    "leader-stop",
                    "always-stop",
                    "scope-cancel",
                    "resource-close",
                )
        }

        test("createServerRuntime assembles all 8 runtime bundles with PersistenceRuntime closed last and OIDC/Metrics hooks wired") {
            val dir = Files.createTempDirectory("miru-runtime-bundles-test-")
            try {
                val dbPath = dir.resolve("bundles.db").toString()
                val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
                val config =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth =
                            AuthConfig(
                                mode = AuthMode.OIDC,
                                sessionSecret = "0123456789abcdef0123456789abcdef",
                                oidc =
                                    OidcConfig(
                                        enabled = true,
                                        issuerUrl = "https://idp.example.com",
                                        clientId = "miru-client",
                                        clientSecret = "miru-secret",
                                        redirectUri = "http://localhost:8080/api/v1/auth/oidc/callback",
                                    ),
                            ),
                        metrics = MetricsConfig(enabled = true, host = "127.0.0.1", port = 0),
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging").toString()),
                    )

                val runtime =
                    createServerRuntime(
                        appConfig = config,
                        appVersion = "1.0.0-test",
                        databaseHandle = handle,
                    ).shouldBeRight()

                runtime.bundles.map { it.name } shouldContainExactly
                    listOf(
                        "import",
                        "core",
                        "auth",
                        "integration",
                        "analytics",
                        "platform",
                        "media-server-infrastructure",
                        "persistence",
                    )
                runtime.authRuntime.oidcClient.shouldNotBeNull()
                runtime.authRuntime.oidcAuthService.shouldNotBeNull()
                runtime.coreRuntime.metricsRuntime.shouldNotBeNull()
                runtime.analyticsRuntime.historyQueryService shouldBe runtime.analyticsRuntime.services.history
                runtime.analyticsRuntime.statsOverviewService shouldBe runtime.analyticsRuntime.services.statsOverview
                runtime.analyticsRuntime.wrappedStatsService shouldBe runtime.analyticsRuntime.services.wrapped
                runtime.importRuntime.adminImportRuntime.hasAnyRoutes.shouldBeTrue()
                runtime.integrationRuntime.seerrEnabled shouldBe false
                runtime.integrationRuntime.seerrClient shouldBe null
                runtime.integrationRuntime.seerrIntegrationService shouldBe null
                runtime.integrationRuntime.leaderLifecycles shouldBe emptyList()
                runtime.integrationRuntime.closeables shouldBe emptyList()

                // Verify enabled integration flag propagates into IntegrationRuntime and instantiates Seerr services
                val enabledIntegrationRuntime =
                    createIntegrationRuntime(
                        appConfig = config.copy(integrations = IntegrationsConfig(seerr = SeerrIntegrationConfig(enabled = true))),
                        persistenceRuntime = runtime.persistenceRuntime,
                        mediaServerHttpEngine = runtime.coreRuntime.mediaInfrastructure.mediaServerHttpEngine,
                    )
                enabledIntegrationRuntime.seerrEnabled shouldBe true
                enabledIntegrationRuntime.seerrClient.shouldNotBeNull()
                enabledIntegrationRuntime.seerrIntegrationService.shouldNotBeNull()

                // Verify bundle-wide cache invalidation exercises all 8 bundles cleanly (including guardrailRuleRepository)
                val guardrailGenBefore = runtime.persistenceRuntime.guardrailRuleRepository.snapshotGeneration()
                runtime.analyticsRuntime.statsCache.managedRefreshScope?.isActive shouldBe true
                invalidateRuntimeCaches(runtime.bundles)
                runtime.persistenceRuntime.guardrailRuleRepository.snapshotGeneration() shouldBe guardrailGenBefore + 1
                runtime.persistenceRuntime.reconcileRollups("test-check")

                // Exercise cleanupOnStartupFailure with full 8-bundle stack (single-node mode)
                cleanupOnStartupFailure(bundles = runtime.bundles, leaderElectionCoordinator = runtime.leaderElectionCoordinator)
                runtime.analyticsRuntime.statsCache.managedRefreshScope?.isActive shouldBe false
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("CoreRuntime shutdown invokes jellyfinQuickConnectService.cleanupPendingAttempts before closing HTTP clients") {
            val dir = Files.createTempDirectory("miru-core-qc-cleanup-")
            try {
                val dbPath = dir.resolve("qc.db").toString()
                val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
                val config =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging").toString()),
                    )
                val statsCache = StatsResultCache()
                val persistenceRuntime =
                    createPersistenceRuntime(
                        databaseHandle = handle,
                        statsCache = statsCache,
                        isLeader = { true },
                        singleReplicaCacheActive = { true },
                    )
                val mediaInfra =
                    createMediaServerInfrastructure(
                        appConfig = config,
                        appVersion = "1.0.0-test",
                        persistenceRuntime = persistenceRuntime,
                        mediaServerHttpEngine = SharedMediaServerHttpEngine(),
                        isCacheActive = { true },
                    )
                val platformRuntime =
                    createPlatformRuntime(
                        appConfig = config,
                        appVersion = "1.0.0-test",
                        persistenceRuntime = persistenceRuntime,
                        mediaInfrastructure = mediaInfra,
                    )
                val analyticsRuntime =
                    createAnalyticsRuntime(
                        appConfig = config,
                        persistenceRuntime = persistenceRuntime,
                        statsCache = statsCache,
                        adapterResolver = mediaInfra.mediaServerRegistry,
                    )
                val authRuntime =
                    createAuthRuntime(
                        appConfig = config,
                        persistenceRuntime = persistenceRuntime,
                        principalCacheActive = { true },
                        adapterResolver = mediaInfra.mediaServerRegistry,
                        artworkProxyService = platformRuntime.artworkProxyService,
                        webhookEmitter = platformRuntime.webhookBundle.rail,
                    ).shouldBeRight()
                val cleanupCalled = AtomicBoolean(false)
                val engineClosedAtCleanup = AtomicBoolean(true)
                val mockQuickConnect =
                    mockk<JellyfinQuickConnectService> {
                        coEvery { cleanupPendingAttempts() } answers {
                            cleanupCalled.set(true)
                            engineClosedAtCleanup.set(mediaInfra.mediaServerHttpEngine.isClosed)
                        }
                    }
                val coreRuntime =
                    createCoreRuntimeForTesting(
                        appConfig = config,
                        appVersion = "1.0.0-test",
                        persistenceRuntime = persistenceRuntime,
                        authRuntime = authRuntime,
                        analyticsRuntime = analyticsRuntime,
                        mediaInfrastructure = mediaInfra,
                        platformRuntime = platformRuntime,
                        jellyfinQuickConnectServiceOverride = mockQuickConnect,
                    )

                cleanupOnStartupFailure(
                    bundles = listOf(coreRuntime, authRuntime, analyticsRuntime, platformRuntime, mediaInfra, persistenceRuntime),
                )

                cleanupCalled.get().shouldBeTrue()
                engineClosedAtCleanup.get().shouldBeFalse()
                mediaInfra.mediaServerHttpEngine.isClosed.shouldBeTrue()
                coVerify(exactly = 1) { mockQuickConnect.cleanupPendingAttempts() }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("HA leader takeover promotes immediately without blocking on rollup reconciliation and cancels on step-down") {
            val dir = Files.createTempDirectory("miru-ha-async-rollup-")
            try {
                val dbPath = dir.resolve("ha.db").toString()
                val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
                val reconcileStarted = CompletableDeferred<Unit>()
                val reconcileCancelled = CompletableDeferred<Unit>()
                val slowWriteRepo =
                    mockk<PlaybackWriteRepository>(relaxed = true) {
                        coEvery { reconcileStatsRollupsChunked(any(), any(), any()) } coAnswers {
                            reconcileStarted.complete(Unit)
                            try {
                                delay(30.seconds)
                                Either.Right(RollupReconcileSummary(rebuilt = true))
                            } finally {
                                reconcileCancelled.complete(Unit)
                            }
                        }
                    }
                val statsCache = StatsResultCache(maxBytes = StatsResultCache.megabytes(1), ttlMs = 60_000L)
                val base =
                    createPersistenceRuntime(
                        databaseHandle = handle,
                        statsCache = statsCache,
                        isLeader = { true },
                        singleReplicaCacheActive = { false },
                        reconcileOnLeaderTakeover = true,
                    )
                val persistenceRuntime =
                    PersistenceRuntime(
                        databaseHandle = base.databaseHandle,
                        transactionRunner = base.transactionRunner,
                        dimensionStore = base.dimensionStore,
                        mediaServerRepository = base.mediaServerRepository,
                        userRepository = base.userRepository,
                        playbackWriteRepository = slowWriteRepo,
                        historyReadRepository = base.historyReadRepository,
                        importHistoryQueryRepository = base.importHistoryQueryRepository,
                        analyticsQueryRepository = base.analyticsQueryRepository,
                        libraryRepository = base.libraryRepository,
                        libraryExclusionRepository = base.libraryExclusionRepository,
                        libraryBundleRepository = base.libraryBundleRepository,
                        accountRepository = base.accountRepository,
                        sessionRepository = base.sessionRepository,
                        apiKeyRepository = base.apiKeyRepository,
                        userPreferencesRepository = base.userPreferencesRepository,
                        wrappedSnapshotRepository = base.wrappedSnapshotRepository,
                        personalHighlightsSnapshotRepository = base.personalHighlightsSnapshotRepository,
                        activeSessionRepository = base.activeSessionRepository,
                        scheduledJobRepository = base.scheduledJobRepository,
                        releaseCheckStateRepository = base.releaseCheckStateRepository,
                        telemetryStateRepository = base.telemetryStateRepository,
                        backupSettingsRepository = base.backupSettingsRepository,
                        backupS3ConfigRepository = base.backupS3ConfigRepository,
                        externalIntegrationRepository = base.externalIntegrationRepository,
                        guardrailRuleRepository = base.guardrailRuleRepository,
                        streamTerminationAuditRepository = base.streamTerminationAuditRepository,
                        webhookTargetRepository = base.webhookTargetRepository,
                        webhookDeliveryRepository = base.webhookDeliveryRepository,
                        identityCache = base.identityCache,
                        trackingIgnoredUsersSnapshot = base.trackingIgnoredUsersSnapshot,
                        exposedLibraryRepository = mockk(relaxed = true),
                        cachingMediaServerRepository = mockk(relaxed = true),
                        cachingLibraryExclusionRepository = mockk(relaxed = true),
                        cachingLibraryBundleRepository = mockk(relaxed = true),
                        cachingAccountLinksRepository = mockk(relaxed = true),
                        cachingUserPreferencesRepository = mockk(relaxed = true),
                        reconcileOnLeaderTakeover = true,
                        onRollupsRebuilt = { statsCache.invalidateAll() },
                    )
                val pgLeaderConfig =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Postgres("jdbc:postgresql://localhost:5432/miru", "miru", "pw"),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = "0123456789abcdef0123456789abcdef"),
                        leaderElection = LeaderElectionConfig(enabled = true, retryIntervalSeconds = 1, healthCheckIntervalSeconds = 1),
                    )
                val lock = SingleNodeTestLeaderLock()
                val coordinator =
                    createLeaderElectionCoordinator(
                        appConfig = pgLeaderConfig,
                        bundles = listOf(persistenceRuntime),
                        leaderLockFactory = { _, _ -> lock },
                    ).shouldNotBeNull()

                try {
                    coordinator.start()
                    // Promotion must complete immediately while rollup reconciliation is still in progress
                    withTimeout(2.seconds) {
                        pollUntilCondition(2_000L) { coordinator.isLeader }
                        reconcileStarted.await()
                    }
                    coordinator.isLeader.shouldBeTrue()
                    reconcileCancelled.isCompleted.shouldBeFalse()

                    // Stopping coordinator cancels the in-flight async rollup reconciliation before releasing lock
                    coordinator.stop()
                    withTimeout(2.seconds) { reconcileCancelled.await() }
                    coordinator.isLeader.shouldBeFalse()
                    lock.releaseCalls.get() shouldBe 1
                } finally {
                    cleanupOnStartupFailure(bundles = listOf(persistenceRuntime), leaderElectionCoordinator = coordinator)
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("production wiring shares one AdminProbeRateLimiter and pins plexOAuthHttpClient strictly to plexTvBaseUrl") {
            val dir = Files.createTempDirectory("miru-shared-limiter-pin-")
            try {
                val dbPath = dir.resolve("miru.db").toString()
                val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
                val config =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                        mediaServers = MediaServersConfig(plexTvBaseUrl = "https://plex.tv"),
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging").toString()),
                    )
                val runtime = createServerRuntime(appConfig = config, appVersion = "1.0.0-test", databaseHandle = handle).shouldBeRight()
                try {
                    val sharedLimiter = runtime.authRuntime.adminProbeRateLimiter
                    runtime.integrationRuntime.probeRateLimiter shouldBeSameInstanceAs sharedLimiter

                    // Verify every core service received the exact same shared AdminProbeRateLimiter instance
                    fun readLimiter(service: Any): AdminProbeRateLimiter {
                        val field = service.javaClass.getDeclaredField("probeRateLimiter")
                        field.isAccessible = true
                        return field.get(service) as AdminProbeRateLimiter
                    }
                    readLimiter(runtime.coreRuntime.mediaServerOnboardingService) shouldBeSameInstanceAs sharedLimiter
                    readLimiter(runtime.coreRuntime.plexOAuthService) shouldBeSameInstanceAs sharedLimiter
                    readLimiter(runtime.coreRuntime.jellyfinQuickConnectService) shouldBeSameInstanceAs sharedLimiter
                    readLimiter(runtime.coreRuntime.webhookBundle.service) shouldBeSameInstanceAs sharedLimiter

                    // Verify plexOAuthHttpClient rejects requests to any non-plex.tv origin via ServerOriginGuard
                    shouldThrow<ServerOriginViolationException> {
                        runtime.coreRuntime.plexOAuthHttpClient.client.get("https://evil.example.com/api/v2/pins")
                    }
                    shouldThrow<ServerOriginViolationException> {
                        runtime.coreRuntime.plexOAuthHttpClient.client.get("http://plex.tv/api/v2/pins")
                    }
                } finally {
                    cleanupOnStartupFailure(bundles = runtime.bundles, leaderElectionCoordinator = runtime.leaderElectionCoordinator)
                }

                // Verify PlexOAuthClient with plexTv-pinned primary client + target-pinned identityHttpClientFactory
                val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                val mockEngine =
                    MockEngine { req ->
                        if (req.url.host == "192.168.1.50" && req.url.encodedPath == "/identity") {
                            respond("""{"MediaContainer":{"machineIdentifier":"custom-plex-mid"}}""", HttpStatusCode.OK, jsonHeaders)
                        } else {
                            respond("Not found", HttpStatusCode.NotFound)
                        }
                    }
                val pinnedPrimary =
                    createPlexHttpClient(
                        engine = mockEngine,
                        allowedOrigins = setOfNotNull(ServerOrigin.fromHttpUrl("https://plex.tv")),
                    )
                try {
                    val oauthClient =
                        PlexOAuthClient(
                            httpClientProvider = { pinnedPrimary },
                            plexTvBaseUrl = "https://plex.tv",
                            identityHttpClientFactory = { targetBaseUrl ->
                                createPlexHttpClient(
                                    engine = mockEngine,
                                    allowedOrigins = setOfNotNull(ServerOrigin.fromHttpUrl(targetBaseUrl)),
                                )
                            },
                        )
                    oauthClient.verifyServerIdentity("http://192.168.1.50:32400").shouldBeRight() shouldBe "custom-plex-mid"
                } finally {
                    pinnedPrimary.close()
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("IntegrationRuntime activates custom ExternalIntegrationModule plugins with zero runtime branching") {
            val dir = Files.createTempDirectory("miru-integration-module-")
            try {
                val dbPath = dir.resolve("miru.db").toString()
                val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
                val config =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                        integrations = IntegrationsConfig(seerr = SeerrIntegrationConfig(enabled = true)),
                    )
                val persistence =
                    createPersistenceRuntime(
                        databaseHandle = handle,
                        statsCache = StatsResultCache(),
                        isLeader = { true },
                        singleReplicaCacheActive = { true },
                    )
                val httpEngine = app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine()
                val invalidated = AtomicBoolean(false)
                val closed = AtomicBoolean(false)
                val started = AtomicBoolean(false)
                val stopped = AtomicBoolean(false)
                val customSpec =
                    object : ExternalIntegrationConfigSpec {
                        override val type: IntegrationType = IntegrationType.SEERR
                        override val requiredFeature: MiruFeature = MiruFeature.SEERR_INTEGRATION
                        override val allowedConfigKeys: Set<String> = setOf("customKey")
                    }
                val customModule =
                    object : ExternalIntegrationModule {
                        override val configSpec: ExternalIntegrationConfigSpec = customSpec

                        override fun activate(context: ExternalIntegrationModuleContext): ActivatedExternalIntegration =
                            object : ActivatedExternalIntegration {
                                override val type: IntegrationType = IntegrationType.SEERR
                                override val scheduledJobs: List<ScheduledJobDefinition> =
                                    listOf(
                                        ScheduledJobDefinition(
                                            id = "custom_integration_sync",
                                            name = "Custom Integration Sync",
                                            description = "Test module sync job",
                                            category = "sync",
                                            defaultCron = "0 * * * *",
                                            action = { "ok".right() },
                                        ),
                                    )
                                override val leaderLifecycles: List<LeaderManagedLifecycle> =
                                    listOf(
                                        leaderManagedLifecycle(
                                            name = "custom-integration-worker",
                                            start = { started.set(true) },
                                            stop = { stopped.set(true) },
                                        ),
                                    )
                                override val cacheInvalidatables: List<CacheInvalidatable> =
                                    listOf(CacheInvalidatable { invalidated.set(true) })
                                override val closeables: List<AutoCloseable> =
                                    listOf(AutoCloseable { closed.set(true) })

                                override fun registerRoutes(
                                    route: Route,
                                    leadershipState: LeadershipState,
                                ) {
                                    route.publicApi {
                                        requireFeatureFlag(MiruFeature.SEERR_INTEGRATION) {
                                            get("/api/v1/test/custom-module") { call.respondText("active") }
                                        }
                                    }
                                }
                            }

                        override fun registerDisabledRoutes(
                            route: Route,
                            leadershipState: LeadershipState,
                            probeRateLimiter: AdminProbeRateLimiter,
                        ) {
                            route.publicApi {
                                requireFeatureFlag(MiruFeature.SEERR_INTEGRATION) {
                                    get("/api/v1/test/custom-module") { call.respondText("disabled") }
                                }
                            }
                        }
                    }

                try {
                    val disabledRuntime =
                        createIntegrationRuntime(
                            appConfig = config.copy(integrations = IntegrationsConfig(seerr = SeerrIntegrationConfig(enabled = false))),
                            persistenceRuntime = persistence,
                            mediaServerHttpEngine = httpEngine,
                            modules = listOf(customModule),
                        )
                    disabledRuntime.isEnabled(IntegrationType.SEERR).shouldBeFalse()
                    disabledRuntime.scheduledJobs shouldBe emptyList()
                    disabledRuntime.leaderLifecycles shouldBe emptyList()
                    disabledRuntime.closeables shouldBe emptyList()

                    val enabledRuntime =
                        createIntegrationRuntime(
                            appConfig = config,
                            persistenceRuntime = persistence,
                            mediaServerHttpEngine = httpEngine,
                            modules = listOf(customModule),
                        )
                    enabledRuntime.isEnabled(IntegrationType.SEERR).shouldBeTrue()
                    enabledRuntime.scheduledJobs.map { it.id } shouldContainExactly listOf("custom_integration_sync")
                    invalidateRuntimeCaches(listOf(enabledRuntime))
                    invalidated.get().shouldBeTrue()
                    startLeaderManagedLifecycles(listOf(enabledRuntime))
                    started.get().shouldBeTrue()
                    buildLeaderManagedShutdownTasks(listOf(enabledRuntime)).forEach { it.stop() }
                    stopped.get().shouldBeTrue()
                    closeRuntimeResources(listOf(enabledRuntime), phase = "test")
                    closed.get().shouldBeTrue()
                } finally {
                    httpEngine.close()
                    persistence.close()
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("createServerRuntime returns Either.Left cleanly when initial admin bootstrap fails") {
            val dir = Files.createTempDirectory("miru-bootstrap-fail-")
            try {
                val dbPath = dir.resolve("bootstrap-fail.db").toString()
                val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
                val config =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth =
                            AuthConfig(
                                mode = AuthMode.LOCAL,
                                sessionSecret = TestCredentials.sessionSecret(seed = "bootstrap-fail"),
                                adminUsername = "admin",
                                adminPassword = TestCredentials.weakPassword(seed = "bootstrap-fail"),
                            ),
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging").toString()),
                    )

                val error =
                    createServerRuntime(
                        appConfig = config,
                        appVersion = "1.0.0-test",
                        databaseHandle = handle,
                    ).shouldBeLeft()
                error.shouldBeInstanceOf<MiruError.ValidationError>()
                shouldThrow<Exception> { handle.openWriteConnection() }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("StartupCleanupStack runs active entries in LIFO order, honors disarm, and isolates cleanup errors") {
            val events = CopyOnWriteArrayList<String>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val stack = StartupCleanupStack()

            stack.registerCloseable("first-db", AutoCloseable { events += "close-db" })
            val adoptedHandle = stack.register("adopted-resource") { events += "should-not-run" }
            stack.registerScope("worker-scope", scope)
            stack.register("failing-step") { error("cleanup boom") }
            stack.register("last-registered") { events += "close-last" }

            adoptedHandle.disarm()
            stack.cleanupAll(phase = "unit-test")

            scope.isActive.shouldBeFalse()
            events shouldContainExactly listOf("close-last", "close-db")

            // Subsequent cleanupAll is an idempotent no-op
            stack.cleanupAll(phase = "unit-test-second")
            events shouldContainExactly listOf("close-last", "close-db")
        }

        test("createServerRuntime cleans up all allocated bundles and closes DB pool when a late startup step throws") {
            val dir = Files.createTempDirectory("miru-partial-startup-fail-")
            try {
                val dbPath = dir.resolve("partial-fail.db").toString()
                val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
                val pgLeaderConfig =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database =
                            DatabaseConfig.Postgres(
                                url = "jdbc:postgresql://127.0.0.1:5432/miru",
                                user = "miru",
                                password = TestCredentials.password(seed = "partial-startup-fail"),
                            ),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                        leaderElection = LeaderElectionConfig(enabled = true, retryIntervalSeconds = 1, healthCheckIntervalSeconds = 1),
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging").toString()),
                    )

                val thrown =
                    shouldThrow<IllegalStateException> {
                        createServerRuntime(
                            appConfig = pgLeaderConfig,
                            appVersion = "1.0.0-test",
                            databaseHandle = handle,
                            leaderLockFactory = { _, _ -> throw IllegalStateException("advisory lock factory boom") },
                        )
                    }
                thrown.message shouldBe "advisory lock factory boom"
                // All 8 runtime bundles including PersistenceRuntime were torn down in LIFO order
                shouldThrow<Exception> { handle.openWriteConnection() }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("CoreRuntime wires StreamControlService with liveActiveSessionRepository and supports ActiveSessionRepository overrides") {
            val dir = Files.createTempDirectory("miru-stream-control-live-repo-")
            try {
                val dbPath = dir.resolve("stream-control.db").toString()
                val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
                val config =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging").toString()),
                    )
                val runtime = createServerRuntime(appConfig = config, appVersion = "1.0.0-test", databaseHandle = handle).shouldBeRight()
                try {
                    val repoField = runtime.coreRuntime.streamControlService.javaClass.getDeclaredField("activeSessionRepository")
                    repoField.isAccessible = true
                    val wiredRepo = repoField.get(runtime.coreRuntime.streamControlService)
                    wiredRepo.shouldBeInstanceOf<LiveActiveSessionRepository>()
                    wiredRepo shouldBeSameInstanceAs runtime.coreRuntime.mediaInfrastructure.liveActiveSessionRepository
                } finally {
                    cleanupOnStartupFailure(bundles = runtime.bundles, leaderElectionCoordinator = runtime.leaderElectionCoordinator)
                }

                // Verify StreamControlService accepts an ActiveSessionRepository override (non-Exposed) cleanly
                val handle2 = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("override.db").toString())).shouldBeRight()
                val statsCache = StatsResultCache()
                val persistence =
                    createPersistenceRuntime(
                        databaseHandle = handle2,
                        statsCache = statsCache,
                        isLeader = { true },
                        singleReplicaCacheActive = { true },
                    )
                val mediaInfra =
                    createMediaServerInfrastructure(
                        appConfig = config,
                        appVersion = "1.0.0-test",
                        persistenceRuntime = persistence,
                        mediaServerHttpEngine = SharedMediaServerHttpEngine(),
                        isCacheActive = { true },
                    )
                val platformRuntime =
                    createPlatformRuntime(
                        appConfig = config,
                        appVersion = "1.0.0-test",
                        persistenceRuntime = persistence,
                        mediaInfrastructure = mediaInfra,
                    )
                val analytics = createAnalyticsRuntime(config, persistence, statsCache, mediaInfra.mediaServerRegistry)
                val auth =
                    createAuthRuntime(
                        appConfig = config,
                        persistenceRuntime = persistence,
                        principalCacheActive = { true },
                        adapterResolver = mediaInfra.mediaServerRegistry,
                        artworkProxyService = platformRuntime.artworkProxyService,
                        webhookEmitter = platformRuntime.webhookBundle.rail,
                    ).shouldBeRight()
                val terminated = CopyOnWriteArrayList<Pair<String, String>>()
                val fakeAdapter =
                    object : MediaServerAdapter, SessionControlCapability {
                        override val serverType: String = "plex"

                        override suspend fun checkHealth() = throw UnsupportedOperationException()

                        override suspend fun fetchActiveSessions() = throw UnsupportedOperationException()

                        override suspend fun fetchArtwork(
                            path: String,
                            width: Int?,
                            height: Int?,
                        ) = throw UnsupportedOperationException()

                        override fun mediaArtworkPath(
                            ratingKey: String,
                            isBackdrop: Boolean,
                        ): String? = null

                        override suspend fun terminateSession(
                            sessionId: String,
                            reason: String,
                        ): Either<MiruError, Unit> {
                            terminated += sessionId to reason
                            return Unit.right()
                        }
                    }
                val liveOnlySession =
                    ActiveSessionRecord(
                        serverId = "srv-live-only",
                        sessionKey = "sk-live-1",
                        sessionId = "sid-live-1",
                        userId = "u-1",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-1",
                                mediaType = "movie",
                                title = "Live Movie",
                                durationMs = 7_200_000L,
                            ),
                        streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                        player = PlayerRecord(playerName = "Web", playerMachineId = "m-1", location = "lan"),
                        state = "playing",
                        viewOffsetMs = 1_000L,
                        startedAtMs = 1_000L,
                        lastSeenAtMs = 2_000L,
                    )
                val customActiveRepo =
                    object : ActiveSessionRepository {
                        override suspend fun upsert(session: ActiveSessionRecord) = Unit.right()

                        override suspend fun findByKey(key: ActiveSessionKey) = null.right()

                        override suspend fun findByServer(serverId: String) = listOf(liveOnlySession).right()

                        override suspend fun findAll() = listOf(liveOnlySession).right()

                        override suspend fun deleteByKey(key: ActiveSessionKey) = false.right()

                        override suspend fun deleteStaleMissing(
                            serverId: String,
                            activeKeys: Set<ActiveSessionKey>,
                        ) = 0.right()
                    }
                val core =
                    createCoreRuntimeForTesting(
                        appConfig = config,
                        appVersion = "1.0.0-test",
                        persistenceRuntime = persistence,
                        authRuntime = auth,
                        analyticsRuntime = analytics,
                        mediaInfrastructure = mediaInfra,
                        platformRuntime = platformRuntime,
                        activeSessionRepositoryOverride = customActiveRepo,
                    )
                try {
                    val admin =
                        MiruPrincipal(
                            accountId = "acc-1",
                            username = "admin",
                            role = MiruRole.ADMIN,
                            authSource = AuthSource.SESSION_COOKIE,
                        )
                    val repoField = core.streamControlService.javaClass.getDeclaredField("activeSessionRepository")
                    repoField.isAccessible = true
                    repoField.get(core.streamControlService) shouldBeSameInstanceAs customActiveRepo
                    // Terminating against the live-only session finds the session via customActiveRepo (not DB)
                    // and fails with UpstreamUnavailable only because no adapter is mounted for srv-live-only
                    core.streamControlService
                        .terminateStream(admin, "sid-live-1", "test reason")
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    // Direct StreamControlService with fakeAdapter + customActiveRepo succeeds cleanly
                    val directService =
                        app.hononeko.miru.service.StreamControlService(
                            adapter = fakeAdapter,
                            activeSessionRepository = customActiveRepo,
                            userRepository = persistence.userRepository,
                            guardrailRuleRepository = persistence.guardrailRuleRepository,
                            auditRepository = persistence.streamTerminationAuditRepository,
                        )
                    directService.terminateStream(admin, "sid-live-1", "stop now").shouldBeRight()
                    terminated shouldContainExactly listOf("sid-live-1" to "stop now")
                } finally {
                    cleanupOnStartupFailure(bundles = listOf(core, auth, analytics, platformRuntime, mediaInfra, persistence))
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("ImportRuntime stops each of the 4 import job managers exactly once on HA leader shutdown") {
            val tautulliManager =
                mockk<TautulliImportJobManager> {
                    every { shutdownTaskName } returns "tautulli-import-jobs"
                    every { start() } just runs
                    coEvery { stop() } just runs
                }
            val tracearrManager =
                mockk<TracearrImportJobManager> {
                    every { shutdownTaskName } returns "tracearr-import-jobs"
                    every { start() } just runs
                    coEvery { stop() } just runs
                }
            val serverHistoryManager =
                mockk<MediaServerHistoryImportJobManager> {
                    every { shutdownTaskName } returns "server-history-import-jobs"
                    every { start() } just runs
                    coEvery { stop() } just runs
                }
            val reconcileManager =
                mockk<DuplicateReconciliationJobManager> {
                    every { shutdownTaskName } returns "duplicate-reconciliation-jobs"
                    every { start() } just runs
                    coEvery { stop() } just runs
                }
            val importRuntime =
                ImportRuntime(
                    importPort = mockk<CanonicalHistoryImportPort>(relaxed = true),
                    importOperationCoordinator = ImportOperationCoordinator(),
                    tautulliImporterService = mockk<TautulliImporterService>(relaxed = true),
                    tautulliImportJobManager = tautulliManager,
                    tracearrImporterService = mockk<TracearrImporterService>(relaxed = true),
                    tracearrImportJobManager = tracearrManager,
                    serverHistoryImportJobManager = serverHistoryManager,
                    duplicateReconciliationJobManager = reconcileManager,
                )

            // Import job managers are strictly leader-managed (never duplicated in alwaysOnShutdownTasks)
            importRuntime.alwaysOnShutdownTasks.shouldBeEmpty()
            importRuntime.leaderLifecycles.map { it.name } shouldContainExactly
                listOf(
                    "tautulli-import-jobs",
                    "tracearr-import-jobs",
                    "server-history-import-jobs",
                    "duplicate-reconciliation-jobs",
                )

            val pgLeaderConfig =
                AppConfig(
                    server = ServerConfig("127.0.0.1", 0),
                    database = DatabaseConfig.Postgres("jdbc:postgresql://localhost:5432/miru", "miru", "pw"),
                    session = SessionConfig(),
                    auth = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = TestCredentials.sessionSecret(seed = "ha-import-stop")),
                    leaderElection = LeaderElectionConfig(enabled = true, retryIntervalSeconds = 1, healthCheckIntervalSeconds = 1),
                )
            val lock = SingleNodeTestLeaderLock()
            val coordinator =
                createLeaderElectionCoordinator(
                    appConfig = pgLeaderConfig,
                    bundles = listOf(importRuntime),
                    leaderLockFactory = { _, _ -> lock },
                ).shouldNotBeNull()

            testApplication {
                application {
                    registerLifecycleHandlers(bundles = listOf(importRuntime), leaderElectionCoordinator = coordinator)
                }
                startApplication()
                pollUntilCondition { coordinator.isLeader }
            }

            verify(exactly = 1) { tautulliManager.start() }
            verify(exactly = 1) { tracearrManager.start() }
            verify(exactly = 1) { serverHistoryManager.start() }
            verify(exactly = 1) { reconcileManager.start() }
            coVerify(exactly = 1) { tautulliManager.stop() }
            coVerify(exactly = 1) { tracearrManager.stop() }
            coVerify(exactly = 1) { serverHistoryManager.stop() }
            coVerify(exactly = 1) { reconcileManager.stop() }
        }

        test("createServerRuntime registers unified media_requests_sync once without duplicating legacy seerr_requests_sync") {
            val dir = Files.createTempDirectory("miru-seerr-job-dedup-")
            try {
                val baseConfig =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dir.resolve("disabled.db").toString()),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging-disabled").toString()),
                        integrations = IntegrationsConfig(seerr = SeerrIntegrationConfig(enabled = false)),
                    )
                val disabledHandle = DatabaseFactory.createAndMigrate(baseConfig.database).shouldBeRight()
                val disabledRuntime =
                    createServerRuntime(
                        appConfig = baseConfig,
                        appVersion = "1.0.0-test",
                        databaseHandle = disabledHandle,
                    ).shouldBeRight()
                try {
                    val jobs = disabledRuntime.coreRuntime.syncServices.scheduledJobService.shouldNotBeNull().listJobs().shouldBeRight()
                    jobs.map { it.id } shouldNotContain "seerr_requests_sync"
                    val requestJobs = jobs.filter { it.id == BuiltInScheduledJobs.MEDIA_REQUESTS_SYNC }
                    requestJobs shouldHaveSize 1
                    requestJobs.single().defaultCronExpression shouldBe "*/10 * * * *"
                    disabledRuntime.coreRuntime.triggerMediaRequestSyncAsync().shouldNotBeNull().join()
                } finally {
                    cleanupOnStartupFailure(bundles = disabledRuntime.bundles)
                }

                val enabledConfig =
                    baseConfig.copy(
                        database = DatabaseConfig.Sqlite(dir.resolve("enabled.db").toString()),
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging-enabled").toString()),
                        integrations = IntegrationsConfig(seerr = SeerrIntegrationConfig(enabled = true)),
                    )
                val enabledHandle = DatabaseFactory.createAndMigrate(enabledConfig.database).shouldBeRight()
                val enabledRuntime =
                    createServerRuntime(
                        appConfig = enabledConfig,
                        appVersion = "1.0.0-test",
                        databaseHandle = enabledHandle,
                    ).shouldBeRight()
                try {
                    val jobs = enabledRuntime.coreRuntime.syncServices.scheduledJobService.shouldNotBeNull().listJobs().shouldBeRight()
                    jobs.map { it.id } shouldNotContain "seerr_requests_sync"
                    jobs.filter { it.id == BuiltInScheduledJobs.MEDIA_REQUESTS_SYNC } shouldHaveSize 1
                } finally {
                    cleanupOnStartupFailure(bundles = enabledRuntime.bundles)
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("createPersistenceRuntime wraps mediaServerRepository as StatsInvalidating(Caching) with post-commit delete invalidation") {
            val dir = Files.createTempDirectory("miru-persistence-decorator-order-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("order.db").toString())).shouldBeRight()
            try {
                val statsCache = StatsResultCache(maxBytes = StatsResultCache.megabytes(1), ttlMs = 60_000L)
                val runtime =
                    createPersistenceRuntime(
                        databaseHandle = handle,
                        statsCache = statsCache,
                        isLeader = { true },
                        singleReplicaCacheActive = { true },
                    )
                val serverMeta = runtime.mediaServerRepository as ReferenceSnapshotMetadata
                serverMeta.isCachingEnabled().shouldBeTrue()
                val server =
                    MediaServerRecord(
                        id = "srv-del-1",
                        name = "Delete Test",
                        serverType = "plex",
                        machineId = "mach-del-1",
                        baseUrl = "http://127.0.0.1:32400",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                runtime.mediaServerRepository.upsert(server).shouldBeRight()
                runtime.mediaServerRepository.findAll().shouldBeRight() shouldHaveSize 1
                val genBeforeRollback = serverMeta.snapshotGeneration()
                val ignoredGenBefore = runtime.trackingIgnoredUsersSnapshot.generation()

                // Rolling back a delete inside withTransaction must keep all in-memory snapshot generations untouched
                runtime.transactionRunner
                    .withTransaction<Unit>("rollback_server_delete") {
                        runtime.mediaServerRepository.delete(server.id).map {}.bind()
                        serverMeta.snapshotGeneration() shouldBe genBeforeRollback
                        runtime.trackingIgnoredUsersSnapshot.generation() shouldBe ignoredGenBefore
                        raise(MiruError.Conflict("rollback server delete"))
                    }.shouldBeLeft()
                serverMeta.snapshotGeneration() shouldBe genBeforeRollback
                runtime.trackingIgnoredUsersSnapshot.generation() shouldBe ignoredGenBefore
                runtime.mediaServerRepository.findById(server.id).shouldBeRight().shouldNotBeNull()

                // Committing a delete invalidates both server snapshot and cascaded in-memory caches post-commit
                runtime.transactionRunner
                    .withTransaction("commit_server_delete") {
                        runtime.mediaServerRepository.delete(server.id).bind() shouldBe true
                        serverMeta.snapshotGeneration() shouldBe genBeforeRollback
                        runtime.trackingIgnoredUsersSnapshot.generation() shouldBe ignoredGenBefore
                    }.shouldBeRight()
                serverMeta.snapshotGeneration() shouldBe genBeforeRollback + 1
                runtime.trackingIgnoredUsersSnapshot.generation() shouldBe ignoredGenBefore + 1
                runtime.mediaServerRepository.findById(server.id).shouldBeRight() shouldBe null
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("createServerRuntime and createCoreRuntime wire ARTWORK_CACHE_MAX_MB=0 to disable both tiered L1 and originalCache") {
            val dir = Files.createTempDirectory("miru-artwork-max-mb-zero-")
            try {
                val config =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dir.resolve("server.db").toString()),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                        artworkCache = ArtworkCacheConfig(maxMegabytes = 0, diskMaxMegabytes = 0),
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging").toString()),
                    )
                val serverHandle = DatabaseFactory.createAndMigrate(config.database).shouldBeRight()
                val serverRuntime =
                    createServerRuntime(
                        appConfig = config,
                        appVersion = "1.0.0-test",
                        databaseHandle = serverHandle,
                    ).shouldBeRight()
                try {
                    serverRuntime.coreRuntime.artworkCache.l1.maxBytes shouldBe 0L
                    serverRuntime.coreRuntime.artworkProxyService.originalCacheMaxBytes shouldBe 0L
                } finally {
                    cleanupOnStartupFailure(bundles = serverRuntime.bundles)
                }

                // Direct createPlatformRuntime + createCoreRuntime path also respects ARTWORK_CACHE_MAX_MB=0
                val coreConfig = config.copy(database = DatabaseConfig.Sqlite(dir.resolve("core.db").toString()))
                val coreHandle = DatabaseFactory.createAndMigrate(coreConfig.database).shouldBeRight()
                val statsCache = StatsResultCache(maxBytes = StatsResultCache.megabytes(1), ttlMs = 60_000L)
                val persistence =
                    createPersistenceRuntime(
                        databaseHandle = coreHandle,
                        statsCache = statsCache,
                        isLeader = { true },
                        singleReplicaCacheActive = { true },
                    )
                val engine = SharedMediaServerHttpEngine()
                val mediaInfra =
                    createMediaServerInfrastructure(
                        appConfig = coreConfig,
                        appVersion = "1.0.0-test",
                        persistenceRuntime = persistence,
                        mediaServerHttpEngine = engine,
                        isCacheActive = { true },
                    )
                val platformRuntime =
                    createPlatformRuntime(
                        appConfig = coreConfig,
                        appVersion = "1.0.0-test",
                        persistenceRuntime = persistence,
                        mediaInfrastructure = mediaInfra,
                    )
                val analytics =
                    createAnalyticsRuntime(
                        appConfig = coreConfig,
                        persistenceRuntime = persistence,
                        statsCache = statsCache,
                        adapterResolver = mediaInfra.mediaServerRegistry,
                    )
                val auth =
                    createAuthRuntime(
                        appConfig = coreConfig,
                        persistenceRuntime = persistence,
                        principalCacheActive = { true },
                        adapterResolver = mediaInfra.mediaServerRegistry,
                        artworkProxyService = platformRuntime.artworkProxyService,
                        webhookEmitter = platformRuntime.webhookBundle.rail,
                    ).shouldBeRight()
                val coreRuntime =
                    createCoreRuntime(
                        appConfig = coreConfig,
                        appVersion = "1.0.0-test",
                        persistenceRuntime = persistence,
                        authRuntime = auth,
                        analyticsRuntime = analytics,
                        mediaInfrastructure = mediaInfra,
                        platformRuntime = platformRuntime,
                    )
                try {
                    coreRuntime.artworkCache.l1.maxBytes shouldBe 0L
                    coreRuntime.artworkProxyService.originalCacheMaxBytes shouldBe 0L
                } finally {
                    cleanupOnStartupFailure(bundles = listOf(coreRuntime, auth, analytics, platformRuntime, mediaInfra, persistence))
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("AuthRouteDeps.from binds single AuthRuntime source of truth and rejects split-brain overrides") {
            val dir = Files.createTempDirectory("miru-auth-route-deps-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("deps.db").toString())).shouldBeRight()
            try {
                val config =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dir.resolve("deps.db").toString()),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                    )
                val persistence =
                    createPersistenceRuntime(
                        databaseHandle = handle,
                        statsCache = StatsResultCache(),
                        isLeader = { true },
                        singleReplicaCacheActive = { true },
                    )
                val authRuntime =
                    createAuthRuntime(
                        appConfig = config,
                        persistenceRuntime = persistence,
                        principalCacheActive = { true },
                    ).shouldBeRight()
                var cleanedUp = false
                try {
                    val deps = AuthRouteDeps.from(authRuntime)
                    deps.authRuntime shouldBeSameInstanceAs authRuntime
                    deps.authService shouldBeSameInstanceAs authRuntime.authService
                    deps.oidcAuthService shouldBeSameInstanceAs authRuntime.oidcAuthService
                    deps.authRateLimiter shouldBeSameInstanceAs authRuntime.authRateLimiter
                    deps.adminProbeRateLimiter shouldBeSameInstanceAs authRuntime.adminProbeRateLimiter

                    shouldThrow<IllegalArgumentException> {
                        AuthRouteDeps(authRuntime = authRuntime, authService = mockk())
                    }
                    shouldThrow<IllegalArgumentException> {
                        AuthRouteDeps(authRuntime = authRuntime, oidcAuthService = mockk())
                    }
                    shouldThrow<IllegalArgumentException> {
                        AuthRouteDeps(authRuntime = authRuntime, authRateLimiter = mockk())
                    }
                    shouldThrow<IllegalArgumentException> {
                        AuthRouteDeps(authRuntime = authRuntime, adminProbeRateLimiter = AdminProbeRateLimiter())
                    }
                    // AuthRuntime owns and drains its own profileImportScope cleanly
                    authRuntime.profileImportScope.isActive.shouldBeTrue()
                    cleanupOnStartupFailure(bundles = listOf(authRuntime, persistence))
                    cleanedUp = true
                    authRuntime.profileImportScope.isActive.shouldBeFalse()
                } finally {
                    if (!cleanedUp) {
                        cleanupOnStartupFailure(bundles = listOf(authRuntime, persistence))
                    }
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("8-bundle stack starts in FIFO dependency order (preserving intra-bundle order) and tears down in LIFO order") {
            val events = CopyOnWriteArrayList<String>()
            val lifoNames =
                listOf(
                    "import",
                    "core",
                    "auth",
                    "integration",
                    "analytics",
                    "platform",
                    "media-server-infrastructure",
                    "persistence",
                )
            val bundles =
                lifoNames.map { bundleName ->
                    object : RuntimeBundle {
                        override val name: String = bundleName
                        override val alwaysOnStartHooks: List<() -> Unit> =
                            listOf { events += "always-start:$bundleName" }
                        override val leaderLifecycles: List<LeaderManagedLifecycle> =
                            if (bundleName == "platform") {
                                listOf(
                                    leaderManagedLifecycle("webhook-dispatcher", { events += "start:webhook-dispatcher" }, {}),
                                    leaderManagedLifecycle("webhook-rail", { events += "start:webhook-rail" }, {}),
                                    leaderManagedLifecycle("webhook-sources", { events += "start:webhook-sources" }, {}),
                                )
                            } else {
                                listOf(leaderManagedLifecycle("worker:$bundleName", { events += "start:$bundleName" }, {}))
                            }
                        override val scopeShutdownHooks: List<() -> Unit> =
                            listOf { events += "scope:$bundleName" }
                        override val closeables: List<AutoCloseable> =
                            listOf(AutoCloseable { events += "close:$bundleName" })
                    }
                }

            startLeaderManagedLifecycles(bundles)
            startAlwaysOnRuntimeHooks(bundles)
            runRuntimeScopeShutdownHooks(bundles)
            closeRuntimeResources(bundles, phase = "lifo-test")

            events shouldContainExactly
                listOf(
                    "start:persistence",
                    "start:media-server-infrastructure",
                    "start:webhook-dispatcher",
                    "start:webhook-rail",
                    "start:webhook-sources",
                    "start:analytics",
                    "start:integration",
                    "start:auth",
                    "start:core",
                    "start:import",
                    "always-start:persistence",
                    "always-start:media-server-infrastructure",
                    "always-start:platform",
                    "always-start:analytics",
                    "always-start:integration",
                    "always-start:auth",
                    "always-start:core",
                    "always-start:import",
                    "scope:import",
                    "scope:core",
                    "scope:auth",
                    "scope:integration",
                    "scope:analytics",
                    "scope:platform",
                    "scope:media-server-infrastructure",
                    "scope:persistence",
                    "close:import",
                    "close:core",
                    "close:auth",
                    "close:integration",
                    "close:analytics",
                    "close:platform",
                    "close:media-server-infrastructure",
                    "close:persistence",
                )
        }

        test("partial-init failures in MediaServerInfrastructure, PlatformRuntime, and CoreRuntime tear down allocated resources") {
            val dir = Files.createTempDirectory("miru-partial-bundle-init-")
            try {
                val config =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dir.resolve("partial.db").toString()),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging").toString()),
                    )

                // 1. MediaServerInfrastructure closes mediaServerHttpEngine when downstream construction throws
                val failingEngine = SharedMediaServerHttpEngine()
                val badInfraPersistence =
                    mockk<PersistenceRuntime>(relaxed = true) {
                        every { libraryRepository } throws IllegalStateException("library repo boom")
                    }
                shouldThrow<IllegalStateException> {
                    createMediaServerInfrastructure(
                        appConfig = config,
                        appVersion = "1.0.0-test",
                        persistenceRuntime = badInfraPersistence,
                        mediaServerHttpEngine = failingEngine,
                        isCacheActive = { true },
                    )
                }.message shouldBe "library repo boom"
                failingEngine.isClosed.shouldBeTrue()

                // 2. PlatformRuntime and createWebhookServices clean up earlier resources when webhook init throws
                val handle = DatabaseFactory.createAndMigrate(config.database).shouldBeRight()
                val statsCache = StatsResultCache()
                val persistence =
                    createPersistenceRuntime(
                        databaseHandle = handle,
                        statsCache = statsCache,
                        isLeader = { true },
                        singleReplicaCacheActive = { true },
                    )
                val engine = SharedMediaServerHttpEngine()
                val mediaInfra =
                    createMediaServerInfrastructure(
                        appConfig = config,
                        appVersion = "1.0.0-test",
                        persistenceRuntime = persistence,
                        mediaServerHttpEngine = engine,
                        isCacheActive = { true },
                    )
                val platformRuntime =
                    createPlatformRuntime(
                        appConfig = config,
                        appVersion = "1.0.0-test",
                        persistenceRuntime = persistence,
                        mediaInfrastructure = mediaInfra,
                    )
                val analytics =
                    createAnalyticsRuntime(
                        appConfig = config,
                        persistenceRuntime = persistence,
                        statsCache = statsCache,
                        adapterResolver = mediaInfra.mediaServerRegistry,
                    )
                val auth =
                    createAuthRuntime(
                        appConfig = config,
                        persistenceRuntime = persistence,
                        principalCacheActive = { true },
                        adapterResolver = mediaInfra.mediaServerRegistry,
                        artworkProxyService = platformRuntime.artworkProxyService,
                        webhookEmitter = platformRuntime.webhookBundle.rail,
                    ).shouldBeRight()
                try {
                    val badWebhookPersistence =
                        mockk<PersistenceRuntime>(relaxed = true) {
                            every { userRepository } returns persistence.userRepository
                            every { libraryRepository } returns persistence.libraryRepository
                            every { accountRepository } returns persistence.accountRepository
                            every { mediaServerRepository } returns persistence.mediaServerRepository
                            every { webhookTargetRepository } returns persistence.webhookTargetRepository
                            every { webhookDeliveryRepository } throws IllegalStateException("webhook repo boom")
                        }
                    shouldThrow<IllegalStateException> {
                        createPlatformRuntime(
                            appConfig = config,
                            appVersion = "1.0.0-test",
                            persistenceRuntime = badWebhookPersistence,
                            mediaInfrastructure = mediaInfra,
                        )
                    }.message shouldBe "webhook repo boom"

                    // Standalone createWebhookServices cleans up its scope and poster on internal exception
                    val failingAppConfig =
                        mockk<AppConfig> {
                            every { security } throws IllegalStateException("webhook config boom")
                        }
                    shouldThrow<IllegalStateException> {
                        createWebhookServices(
                            targetRepository = persistence.webhookTargetRepository,
                            deliveryRepository = persistence.webhookDeliveryRepository,
                            mediaServerRegistry = mediaInfra.mediaServerRegistry,
                            mediaServerRepository = persistence.mediaServerRepository,
                            userRepository = persistence.userRepository,
                            playbackHistoryRepository = persistence.historyReadRepository,
                            appConfig = failingAppConfig,
                            appVersion = "1.0.0-test",
                            authAccountRepository = persistence.accountRepository,
                        )
                    }.message shouldBe "webhook config boom"

                    // createWebhookServices with caller-owned StartupCleanupStack delegates cleanup to caller
                    val callerCleanup = StartupCleanupStack()
                    shouldThrow<IllegalStateException> {
                        createWebhookServices(
                            targetRepository = persistence.webhookTargetRepository,
                            deliveryRepository = persistence.webhookDeliveryRepository,
                            mediaServerRegistry = mediaInfra.mediaServerRegistry,
                            mediaServerRepository = persistence.mediaServerRepository,
                            userRepository = persistence.userRepository,
                            playbackHistoryRepository = persistence.historyReadRepository,
                            appConfig = failingAppConfig,
                            appVersion = "1.0.0-test",
                            authAccountRepository = persistence.accountRepository,
                            cleanup = callerCleanup,
                        )
                    }.message shouldBe "webhook config boom"
                    callerCleanup.cleanupAll(phase = "unit-test")

                    // createImportRuntime closes tautulliHttpEngine when downstream construction throws
                    val badImportConfig =
                        mockk<AppConfig> {
                            every { enabledFeatures() } returns emptySet()
                            every { session } returns config.session
                            every { tautulliImport } throws IllegalStateException("tautulli config boom")
                        }
                    shouldThrow<IllegalStateException> {
                        createImportRuntime(
                            appConfig = badImportConfig,
                            persistenceRuntime = persistence,
                            mediaServerHttpEngine = engine,
                            webhookEmitter = platformRuntime.webhookBundle.rail,
                            onAccountProfileChanged = {},
                            adapterResolver = mediaInfra.mediaServerRegistry,
                        )
                    }.message shouldBe "tautulli config boom"

                    // 3. CoreRuntime cleans up earlier onboarding/operations resources when web push init throws
                    val badCorePersistence =
                        mockk<PersistenceRuntime>(relaxed = true) {
                            every { databaseHandle } returns persistence.databaseHandle
                            every { transactionRunner } returns persistence.transactionRunner
                            every { mediaServerRepository } returns persistence.mediaServerRepository
                            every { mediaRequestRepository } returns persistence.mediaRequestRepository
                            every { libraryRepository } returns persistence.libraryRepository
                            every { libraryExclusionRepository } returns persistence.libraryExclusionRepository
                            every { libraryBundleRepository } returns persistence.libraryBundleRepository
                            every { userRepository } returns persistence.userRepository
                            every { accountRepository } returns persistence.accountRepository
                            every { historyReadRepository } returns persistence.historyReadRepository
                            every { playbackWriteRepository } returns persistence.playbackWriteRepository
                            every { externalIntegrationRepository } returns persistence.externalIntegrationRepository
                            every { guardrailRuleRepository } returns persistence.guardrailRuleRepository
                            every { streamTerminationAuditRepository } returns persistence.streamTerminationAuditRepository
                            every { trackingIgnoredUsersSnapshot } returns persistence.trackingIgnoredUsersSnapshot
                            every { identityCache } returns persistence.identityCache
                            every { releaseCheckStateRepository } returns persistence.releaseCheckStateRepository
                            every { telemetryStateRepository } returns persistence.telemetryStateRepository
                            every { backupSettingsRepository } returns persistence.backupSettingsRepository
                            every { backupS3ConfigRepository } returns persistence.backupS3ConfigRepository
                            every { scheduledJobRepository } returns persistence.scheduledJobRepository
                            every { webPushRepository } throws IllegalStateException("web push repo boom")
                        }
                    shouldThrow<IllegalStateException> {
                        createCoreRuntime(
                            appConfig = config,
                            appVersion = "1.0.0-test",
                            persistenceRuntime = badCorePersistence,
                            authRuntime = auth,
                            analyticsRuntime = analytics,
                            mediaInfrastructure = mediaInfra,
                            platformRuntime = platformRuntime,
                        )
                    }.message shouldBe "web push repo boom"
                } finally {
                    cleanupOnStartupFailure(bundles = listOf(auth, analytics, platformRuntime, mediaInfra, persistence))
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("createSyncServices rejects dead onExpiredSessionsCleaned when sessionCleanupServiceOverride is set") {
            shouldThrow<IllegalArgumentException> {
                app.hononeko.miru.createSyncServices(
                    mediaServerRegistry = mockk(relaxed = true),
                    libraryRepository = mockk(relaxed = true),
                    userRepository = mockk(relaxed = true),
                    onExpiredSessionsCleaned = {},
                    sessionCleanupServiceOverride = mockk(relaxed = true),
                )
            }
        }
    })
