package app.hononeko.miru

import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.analytics.http.historyStatsRoutes
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.AuthCacheInvalidationBus
import app.hononeko.miru.auth.AuthCacheInvalidationCodec
import app.hononeko.miru.auth.oidc.OidcAuthService
import app.hononeko.miru.auth.service.AuthRateLimiter
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.EmailMediaUserLinker
import app.hononeko.miru.auth.service.ProfileImportSources
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.config.CorsOrigin
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.health.NamedReadinessCheck
import app.hononeko.miru.health.ReadinessService
import app.hononeko.miru.http.SseShutdownController
import app.hononeko.miru.http.adminImportRoutes
import app.hononeko.miru.http.artworkRoutes
import app.hononeko.miru.http.auth.installMiruAuth
import app.hononeko.miru.http.auth.verifyApiRouteAuthPolicies
import app.hononeko.miru.http.auth.verifyApiRouteLeadershipPolicies
import app.hononeko.miru.http.authRoutes
import app.hononeko.miru.http.backupRoutes
import app.hononeko.miru.http.externalIntegrationRoutes
import app.hononeko.miru.http.findPayloadTooLargeCause
import app.hononeko.miru.http.healthRoutes
import app.hononeko.miru.http.inboundWebhookRoutes
import app.hononeko.miru.http.issueTrackerRoutes
import app.hononeko.miru.http.installCsrfGuard
import app.hononeko.miru.http.installRequestBodyLimit
import app.hononeko.miru.http.installRequestLogging
import app.hononeko.miru.http.installSecurityHeaders
import app.hononeko.miru.http.installSseShutdownController
import app.hononeko.miru.http.jellyfinQuickConnectRoutes
import app.hononeko.miru.http.libraryBundleRoutes
import app.hononeko.miru.http.libraryRoutes
import app.hononeko.miru.http.mediaDetailsRoutes
import app.hononeko.miru.http.mediaRequestAnalyticsRoutes
import app.hononeko.miru.http.mediaRequestRoutes
import app.hononeko.miru.http.reportedIssueRoutes
import app.hononeko.miru.http.metricsRoutes
import app.hononeko.miru.http.notificationRoutes
import app.hononeko.miru.http.openApiRoutes
import app.hononeko.miru.http.payloadTooLargeErrorForCall
import app.hononeko.miru.http.plexOAuthRoutes
import app.hononeko.miru.http.resolveWebContentSecurityPolicy
import app.hononeko.miru.http.respondError
import app.hononeko.miru.http.scheduledJobRoutes
import app.hononeko.miru.http.serverRoutes
import app.hononeko.miru.http.staticWebRoutes
import app.hononeko.miru.http.streamControlRoutes
import app.hononeko.miru.http.streamsAndUsersRoutes
import app.hononeko.miru.http.systemCapabilitiesRoutes
import app.hononeko.miru.http.systemUpdateRoutes
import app.hononeko.miru.http.tautulliCompatRoutes
import app.hononeko.miru.http.webPushRoutes
import app.hononeko.miru.http.webhookRoutes
import app.hononeko.miru.leadership.LeaderElectionCoordinator
import app.hononeko.miru.leadership.LeaderLock
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.leadership.MutableLeadershipState
import app.hononeko.miru.metrics.MiruMetricsTelemetry
import app.hononeko.miru.oidc.client.OidcClient
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.DatabaseReadinessCheck
import app.hononeko.miru.persistence.auth.PostgresAuthCacheInvalidationBus
import app.hononeko.miru.persistence.leadership.PostgresAdvisoryLeaderLock
import app.hononeko.miru.persistence.port.DatabaseTelemetryListener
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.webhook.PostgresTriggerRelayBus
import app.hononeko.miru.runtime.AdminImportRuntime
import app.hononeko.miru.runtime.AnalyticsRuntime
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.AuthRuntime
import app.hononeko.miru.runtime.CoreRuntime
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.ImportRuntime
import app.hononeko.miru.runtime.IntegrationRouteDeps
import app.hononeko.miru.runtime.IntegrationRuntime
import app.hononeko.miru.runtime.MediaRouteDeps
import app.hononeko.miru.runtime.MediaServerInfrastructure
import app.hononeko.miru.runtime.OperationsRouteDeps
import app.hononeko.miru.runtime.PersistenceRuntime
import app.hononeko.miru.runtime.PlatformRuntime
import app.hononeko.miru.runtime.RuntimeBundle
import app.hononeko.miru.runtime.StreamingRouteDeps
import app.hononeko.miru.runtime.buildLeaderManagedShutdownTasks
import app.hononeko.miru.runtime.createAnalyticsRuntime
import app.hononeko.miru.runtime.createAnalyticsStatsCache
import app.hononeko.miru.runtime.createAuthRuntime
import app.hononeko.miru.runtime.createCoreRuntime
import app.hononeko.miru.runtime.createImportRuntime
import app.hononeko.miru.runtime.createIntegrationRuntime
import app.hononeko.miru.runtime.createMediaServerInfrastructure
import app.hononeko.miru.runtime.createPersistenceRuntime
import app.hononeko.miru.runtime.createPlatformRuntime
import app.hononeko.miru.runtime.drainCoroutineScope
import app.hononeko.miru.runtime.invalidateRuntimeCaches
import app.hononeko.miru.runtime.resolveEffectiveImportRuntime
import app.hononeko.miru.runtime.startLeaderManagedLifecycles
import app.hononeko.miru.runtime.wireAuthCacheInvalidationListeners
import app.hononeko.miru.service.InboundWebhookRateLimiter
import app.hononeko.miru.service.SeerrInboundWebhookService
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.inbound.TriggerRelayBus
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.install
import io.ktor.server.application.isHandled
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.CannotTransformContentToTypeException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.UnsupportedMediaTypeException
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.condition
import io.ktor.server.plugins.compression.deflate
import io.ktor.server.plugins.compression.excludeContentType
import io.ktor.server.plugins.compression.gzip
import io.ktor.server.plugins.compression.minimumSize
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.server.routing.Routing
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.slf4j.bridge.SLF4JBridgeHandler
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

private val logger = LoggerFactory.getLogger("app.hononeko.miru.Application")
private val DEFAULT_SSE_KEEPALIVE_INTERVAL = 15.seconds
private val STARTUP_STATS_CACHE_DRAIN_BUDGET = 2.seconds
private const val COMPRESSION_MIN_SIZE_BYTES = 1024L
internal const val NETTY_SHUTDOWN_GRACE_PERIOD_MS = 1_000L
internal const val NETTY_SHUTDOWN_TIMEOUT_MS = 3_000L

/** Default request body size limit enforced on JSON and general API endpoints (64 KiB). */
const val DEFAULT_JSON_BODY_LIMIT_BYTES: Long = 64L * 1024L

val MiruJson: Json
    get() = app.hononeko.miru.domain.MiruJson

fun main(args: Array<String>) {
    SLF4JBridgeHandler.removeHandlersForRootLogger()
    SLF4JBridgeHandler.install()

    if (args.firstOrNull() == "import") {
        exitProcess(ImportCli.run(args.drop(1)))
    }
    if (args.firstOrNull() == "backup") {
        exitProcess(BackupCli.run(args.drop(1)))
    }

    runServer().fold(
        ifLeft = { exitProcess(1) },
        ifRight = {},
    )
}

internal data class ServerRuntime(
    val server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>,
    val persistenceRuntime: PersistenceRuntime,
    val mediaInfrastructure: MediaServerInfrastructure,
    val platformRuntime: PlatformRuntime,
    val authRuntime: AuthRuntime,
    val coreRuntime: CoreRuntime,
    val analyticsRuntime: AnalyticsRuntime,
    val importRuntime: ImportRuntime,
    val integrationRuntime: IntegrationRuntime,
    val leaderElectionCoordinator: LeaderElectionCoordinator?,
) {
    /** Bundles ordered strictly in reverse initialization (LIFO) order for safe teardown. */
    val bundles: List<RuntimeBundle>
        get() =
            listOf(
                importRuntime,
                coreRuntime,
                authRuntime,
                integrationRuntime,
                analyticsRuntime,
                platformRuntime,
                mediaInfrastructure,
                persistenceRuntime,
            )
}

private fun runServer(): Either<MiruError, Unit> =
    either {
        val appVersion = resolveAppVersion()
        val appConfig = loadStartupConfig().bind()
        val metricsTelemetry = if (appConfig.metrics.enabled) MiruMetricsTelemetry() else null
        val databaseHandle =
            initDatabase(
                appConfig = appConfig,
                telemetryListener = metricsTelemetry?.databaseTelemetryListener(),
            ).bind()
        val runtime =
            createServerRuntime(
                appConfig = appConfig,
                appVersion = appVersion,
                databaseHandle = databaseHandle,
                metricsTelemetry = metricsTelemetry,
            ).bind()
        try {
            runtime.coreRuntime.metricsRuntime?.dedicatedServer?.let { dedicatedMetricsServer ->
                logger.info(
                    "Starting Prometheus metrics listener on {}:{}",
                    appConfig.metrics.host,
                    appConfig.metrics.port,
                )
                dedicatedMetricsServer.start(wait = false)
            }
            runtime.server.start(wait = true)
        } catch (e: Throwable) {
            cleanupOnStartupFailure(
                bundles = runtime.bundles,
                leaderElectionCoordinator = runtime.leaderElectionCoordinator,
            )
            throw e
        }
    }

private fun runStartupPersistenceChecks(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
) {
    if (!appConfig.leaderElection.enabled) {
        runBlocking { persistenceRuntime.reconcileRollups("startup") }
    }
    if (!appConfig.mediaServers.features.music) {
        runBlocking<Unit> {
            val presence =
                warnIfLegacyMusicDataPresent(
                    libraryRepository = persistenceRuntime.libraryRepository,
                    historyReadRepository = persistenceRuntime.historyReadRepository,
                )
            logger.debug("Startup music data check complete (hasLegacyMusicData={})", presence.hasLegacyMusicData)
        }
    }
}

/**
 * Composes all 8 runtime bundles in strict acyclic order:
 * `PersistenceRuntime` -> `MediaServerInfrastructure` -> `PlatformRuntime` -> `AnalyticsRuntime`
 * -> `IntegrationRuntime` -> `AuthRuntime` -> `CoreRuntime` -> `ImportRuntime`,
 * tracking every bundle in an incremental LIFO cleanup stack so any partial startup failure tears
 * down cleanly without manual disarm juggling.
 */
@Suppress("LongMethod")
internal fun createServerRuntime(
    appConfig: AppConfig,
    appVersion: String,
    databaseHandle: DatabaseHandle,
    leaderLockFactory: (DatabaseConfig.Postgres, Long) -> LeaderLock = { pg, key ->
        PostgresAdvisoryLeaderLock.forConfig(pg, key)
    },
    authInvalidationBusFactory: (DatabaseConfig.Postgres) -> AuthCacheInvalidationBus = { pg ->
        PostgresAuthCacheInvalidationBus.forConfig(pg)
    },
    triggerRelayBusFactory: (DatabaseConfig.Postgres, DatabaseHandle) -> TriggerRelayBus = { pg, handle ->
        PostgresTriggerRelayBus.forConfig(pg, handle)
    },
    metricsTelemetry: MiruMetricsTelemetry? = if (appConfig.metrics.enabled) MiruMetricsTelemetry() else null,
): Either<MiruError, ServerRuntime> {
    val cleanup = StartupCleanupStack()
    return try {
        either {
            val dbHandleCleanup = cleanup.registerCloseable("database-handle", databaseHandle)
            val leadershipState = MutableLeadershipState(initialLeader = !appConfig.leaderElection.enabled)
            val isLeader: () -> Boolean = { leadershipState.isLeader }
            val singleReplicaCacheActive: () -> Boolean = { !appConfig.leaderElection.enabled && isLeader() }
            val pgHaConfig = (appConfig.database as? DatabaseConfig.Postgres)?.takeIf { appConfig.leaderElection.enabled }
            val authCacheInvalidationBus = pgHaConfig?.let(authInvalidationBusFactory)
            val authCacheInvalidationHandle =
                authCacheInvalidationBus?.let { bus -> cleanup.registerCloseable("auth-cache-invalidation-bus", bus) }
            val authCacheActive: () -> Boolean =
                authCacheInvalidationBus?.let { bus -> { bus.isHealthy } } ?: singleReplicaCacheActive
            val authInvalidationChannel =
                if (authCacheInvalidationBus != null) AuthCacheInvalidationCodec.DEFAULT_CHANNEL else null
            val authCacheTtlMs =
                if (authCacheInvalidationBus != null) {
                    AuthService.DEFAULT_HA_PRINCIPAL_CACHE_TTL_MS
                } else {
                    AuthService.DEFAULT_PRINCIPAL_CACHE_TTL_MS
                }
            val authLinksCacheTtlMs =
                if (authCacheInvalidationBus != null) AuthService.DEFAULT_HA_PRINCIPAL_CACHE_TTL_MS else null
            val sseShutdownController = SseShutdownController()

            val statsCache =
                createAnalyticsStatsCache(
                    appConfig = appConfig,
                    isCacheActive = isLeader,
                    metricsTelemetry = metricsTelemetry,
                )
            val statsCacheHandle =
                cleanup.register("stats-cache") {
                    statsCache.close()
                    drainCoroutineScope(statsCache.managedRefreshScope, STARTUP_STATS_CACHE_DRAIN_BUDGET, "stats-cache-swr")
                }
            val persistenceRuntime =
                createPersistenceRuntime(
                    databaseHandle = databaseHandle,
                    statsCache = statsCache,
                    isLeader = isLeader,
                    singleReplicaCacheActive = singleReplicaCacheActive,
                    reconcileOnLeaderTakeover = appConfig.leaderElection.enabled,
                    authCacheInvalidationBus = authCacheInvalidationBus,
                    authInvalidationChannel = authInvalidationChannel,
                    authLinksCacheTtlMs = authLinksCacheTtlMs,
                )
            authCacheInvalidationHandle?.disarm()
            dbHandleCleanup.disarm()
            cleanup.registerBundle(persistenceRuntime)
            runStartupPersistenceChecks(appConfig, persistenceRuntime)

            val adminProbeRateLimiter = AdminProbeRateLimiter()
            val mediaInfra =
                createMediaServerInfrastructure(
                    appConfig = appConfig,
                    appVersion = appVersion,
                    persistenceRuntime = persistenceRuntime,
                    mediaServerHttpEngine = SharedMediaServerHttpEngine(),
                    isCacheActive = isLeader,
                )
            cleanup.registerBundle(mediaInfra)
            val platformRuntime =
                createPlatformRuntime(
                    appConfig = appConfig,
                    appVersion = appVersion,
                    persistenceRuntime = persistenceRuntime,
                    mediaInfrastructure = mediaInfra,
                    adminProbeRateLimiter = adminProbeRateLimiter,
                    metricsTelemetry = metricsTelemetry,
                )
            cleanup.registerBundle(platformRuntime)
            val analyticsRuntime =
                createAnalyticsRuntime(
                    appConfig = appConfig,
                    persistenceRuntime = persistenceRuntime,
                    statsCache = statsCache,
                    adapterResolver = mediaInfra.mediaServerRegistry,
                )
            statsCacheHandle.disarm()
            cleanup.registerBundle(analyticsRuntime)
            val requestSyncTrigger = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
            val issueSyncTrigger = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
            val seerrInboundWebhookServiceRef = java.util.concurrent.atomic.AtomicReference<SeerrInboundWebhookService?>(null)
            val integrationRuntime =
                createIntegrationRuntime(
                    appConfig = appConfig,
                    persistenceRuntime = persistenceRuntime,
                    mediaServerHttpEngine = mediaInfra.mediaServerHttpEngine,
                    probeRateLimiter = adminProbeRateLimiter,
                    statsCache = statsCache,
                    sectionAccessChecker = mediaInfra.sectionAccessChecker,
                    onCacheInvalidated = { statsCache.invalidateAll() },
                    onRequestSourceActivated = { requestSyncTrigger.get()?.invoke() },
                    onIssueSourceActivated = { issueSyncTrigger.get()?.invoke() },
                    seerrInboundWebhookServiceProvider = { seerrInboundWebhookServiceRef.get() },
                )
            cleanup.registerBundle(integrationRuntime)

            val authRuntime =
                createAuthRuntime(
                    appConfig = appConfig,
                    persistenceRuntime = persistenceRuntime,
                    principalCacheActive = authCacheActive,
                    principalCacheTtlMs = authCacheTtlMs,
                    adapterResolver = mediaInfra.mediaServerRegistry,
                    artworkProxyService = platformRuntime.artworkProxyService,
                    webhookEmitter = platformRuntime.webhookBundle.rail,
                    adminProbeRateLimiter = adminProbeRateLimiter,
                ).bind()
            authCacheInvalidationBus?.let { bus ->
                val unregister =
                    wireAuthCacheInvalidationListeners(
                        bus = bus,
                        authService = authRuntime.authService,
                        persistenceRuntime = persistenceRuntime,
                        statsCache = statsCache,
                    )
                cleanup.register("auth-cache-invalidation-unsubscribe", unregister)
            }
            cleanup.registerBundle(authRuntime)

            val triggerRelayBus = pgHaConfig?.let { pg -> triggerRelayBusFactory(pg, databaseHandle) } ?: TriggerRelayBus.Noop
            val triggerRelayBusHandle =
                if (triggerRelayBus !== TriggerRelayBus.Noop) {
                    cleanup.registerCloseable("inbound-trigger-relay-bus", triggerRelayBus)
                } else {
                    null
                }
            val coreRuntime =
                createCoreRuntime(
                    appConfig = appConfig,
                    appVersion = appVersion,
                    persistenceRuntime = persistenceRuntime,
                    authRuntime = authRuntime,
                    analyticsRuntime = analyticsRuntime,
                    mediaInfrastructure = mediaInfra,
                    platformRuntime = platformRuntime,
                    integrationRuntime = integrationRuntime,
                    metricsTelemetry = metricsTelemetry,
                    leadershipState = leadershipState,
                    triggerRelayBus = triggerRelayBus,
                )
            triggerRelayBusHandle?.disarm()
            cleanup.registerBundle(coreRuntime)
            requestSyncTrigger.set { coreRuntime.triggerMediaRequestSyncAsync() }
            issueSyncTrigger.set { coreRuntime.triggerReportedIssueSyncAsync() }
            seerrInboundWebhookServiceRef.set(coreRuntime.seerrInboundWebhookService)

            val importRuntime =
                createImportRuntime(
                    appConfig = appConfig,
                    persistenceRuntime = persistenceRuntime,
                    mediaServerHttpEngine = mediaInfra.mediaServerHttpEngine,
                    webhookEmitter = platformRuntime.webhookBundle.rail,
                    onAccountProfileChanged = { authRuntime.authService.invalidateAccount(it) },
                    adapterResolver = mediaInfra.mediaServerRegistry,
                    userNotificationEmitter = coreRuntime.userNotificationEmitter,
                )
            cleanup.registerBundle(importRuntime)

            val bundles: List<RuntimeBundle> =
                listOf(
                    importRuntime,
                    coreRuntime,
                    authRuntime,
                    integrationRuntime,
                    analyticsRuntime,
                    platformRuntime,
                    mediaInfra,
                    persistenceRuntime,
                )
            val leaderElectionCoordinator =
                createLeaderElectionCoordinator(
                    appConfig = appConfig,
                    bundles = bundles,
                    leadershipState = leadershipState,
                    sseShutdownController = sseShutdownController,
                    leaderLockFactory = leaderLockFactory,
                )
            leaderElectionCoordinator?.let { coordinator ->
                cleanup.register("leader-election-coordinator") {
                    runBlocking<Unit> {
                        val stopped =
                            stopLeaderCoordinatorWithBudget(
                                coordinator = coordinator,
                                phase = "startup failure cleanup",
                            )
                        logger.debug("Stopped leader election coordinator during startup cleanup (completed={})", stopped)
                    }
                }
            }
            val server =
                buildMainServer(
                    appConfig = appConfig,
                    appVersion = appVersion,
                    persistenceRuntime = persistenceRuntime,
                    authRuntime = authRuntime,
                    coreRuntime = coreRuntime,
                    analyticsRuntime = analyticsRuntime,
                    importRuntime = importRuntime,
                    integrationRuntime = integrationRuntime,
                    bundles = bundles,
                    leaderElectionCoordinator = leaderElectionCoordinator,
                    leadershipState = leadershipState,
                    sseShutdownController = sseShutdownController,
                )
            ServerRuntime(
                server = server,
                persistenceRuntime = persistenceRuntime,
                mediaInfrastructure = mediaInfra,
                platformRuntime = platformRuntime,
                authRuntime = authRuntime,
                coreRuntime = coreRuntime,
                analyticsRuntime = analyticsRuntime,
                importRuntime = importRuntime,
                integrationRuntime = integrationRuntime,
                leaderElectionCoordinator = leaderElectionCoordinator,
            )
        }.onLeft {
            cleanup.cleanupAll(phase = "startup failure cleanup")
        }
    } catch (t: Throwable) {
        cleanup.cleanupAll(phase = "startup failure cleanup")
        throw t
    }
}

@Suppress("LongParameterList")
internal fun buildMainServer(
    appConfig: AppConfig,
    appVersion: String,
    persistenceRuntime: PersistenceRuntime,
    authRuntime: AuthRuntime,
    coreRuntime: CoreRuntime,
    analyticsRuntime: AnalyticsRuntime,
    importRuntime: ImportRuntime,
    integrationRuntime: IntegrationRuntime? = null,
    bundles: List<RuntimeBundle> =
        listOfNotNull(
            importRuntime,
            coreRuntime,
            authRuntime,
            integrationRuntime,
            analyticsRuntime,
            coreRuntime.platformRuntime,
            coreRuntime.mediaInfrastructure,
            persistenceRuntime,
        ),
    leaderElectionCoordinator: LeaderElectionCoordinator? = null,
    leadershipState: LeadershipState = leaderElectionCoordinator ?: LeadershipState.ALWAYS_LEADER,
    sseShutdownController: SseShutdownController? = null,
): EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> {
    val readinessChecks = listOf(NamedReadinessCheck("database", DatabaseReadinessCheck(persistenceRuntime.databaseHandle)))
    return embeddedServer(
        factory = Netty,
        configure = {
            connector {
                host = appConfig.server.host
                port = appConfig.server.port
            }
            maxHeaderSize = appConfig.server.maxHeaderSizeBytes
            shutdownGracePeriod = NETTY_SHUTDOWN_GRACE_PERIOD_MS
            shutdownTimeout = NETTY_SHUTDOWN_TIMEOUT_MS
        },
    ) {
        sseShutdownController?.let { installSseShutdownController(it) }
        registerLifecycleHandlers(
            bundles = bundles,
            leaderElectionCoordinator = leaderElectionCoordinator,
        )
        installProductionMiruModule(
            appConfig = appConfig,
            appVersion = appVersion,
            readinessChecks = readinessChecks,
            authRuntime = authRuntime,
            coreRuntime = coreRuntime,
            analyticsRuntime = analyticsRuntime,
            importRuntime = importRuntime,
            integrationRuntime = integrationRuntime,
            leadershipState = leadershipState,
            sseShutdownController = sseShutdownController,
        )
    }
}

internal fun Application.installProductionMiruModule(
    appConfig: AppConfig,
    appVersion: String,
    readinessChecks: List<NamedReadinessCheck> = emptyList(),
    authRuntime: AuthRuntime,
    coreRuntime: CoreRuntime,
    analyticsRuntime: AnalyticsRuntime,
    importRuntime: ImportRuntime,
    integrationRuntime: IntegrationRuntime? = null,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    sseShutdownController: SseShutdownController? = null,
) {
    val mediaServerRegistry = coreRuntime.mediaInfrastructure.mediaServerRegistry
    miruModule(
        config = appConfig,
        serverOptions =
            HttpServerOptions(
                readinessChecks = readinessChecks,
                appVersion = appVersion,
                realtime = mediaServerRegistry,
                manageRealtimeLifecycle = false,
                sseKeepaliveInterval = DEFAULT_SSE_KEEPALIVE_INTERVAL,
                leadershipState = leadershipState,
                sseShutdownController = sseShutdownController,
            ),
        auth = AuthRouteDeps.from(authRuntime),
        media =
            MediaRouteDeps(
                artworkProxyService = coreRuntime.artworkProxyService,
                mediaDetailsService = coreRuntime.mediaDetailsService,
                libraryQueryService = coreRuntime.libraryQueryService,
                librarySyncTrigger = coreRuntime.syncServices.compositeLibrarySyncTrigger,
                libraryExclusionService = coreRuntime.libraryExclusionService,
                libraryBundleService = coreRuntime.libraryBundleService,
                mediaServerRegistry = mediaServerRegistry,
                mediaServerStatusService = coreRuntime.mediaServerStatusService,
                mediaServerManagementService = coreRuntime.mediaServerManagementService,
                mediaServerOnboardingService = coreRuntime.mediaServerOnboardingService,
                plexOAuthService = coreRuntime.plexOAuthService,
                jellyfinQuickConnectService = coreRuntime.jellyfinQuickConnectService,
                selfServiceMediaLinkService = coreRuntime.selfServiceMediaLinkService,
                syncServerUsers = { serverId -> mediaServerRegistry.syncUsersOf(serverId) },
            ),
        streaming =
            StreamingRouteDeps(
                streamsAndUsersService = coreRuntime.streamsAndUsersService,
                streamControlService = coreRuntime.streamControlService,
                sessionEvents = mediaServerRegistry.sessionEvents,
                userNotificationBus = coreRuntime.userNotificationBus,
                userNotificationEmitter = coreRuntime.userNotificationEmitter,
                webPushService = coreRuntime.webPushService,
                webPushDispatcher = coreRuntime.webPushDispatcher,
                notificationPolicyService = coreRuntime.notificationPolicyService,
                accountNotificationPreferencesService = coreRuntime.accountNotificationPreferencesService,
                analyticsServices = analyticsRuntime.services,
                tautulliCompatService = coreRuntime.tautulliCompatService,
            ),
        operations =
            OperationsRouteDeps(
                importRuntime = importRuntime.adminImportRuntime,
                webhookService = coreRuntime.webhookBundle.service,
                webhookEmitter = coreRuntime.webhookBundle.rail,
                inboundWebhookService = coreRuntime.inboundWebhookService,
                inboundWebhookRateLimiter = coreRuntime.inboundWebhookRateLimiter,
                metricsService = coreRuntime.metricsRuntime?.service,
                releaseCheckService = coreRuntime.releaseCheckService,
                scheduledJobService = coreRuntime.syncServices.scheduledJobService,
                databaseBackupService = coreRuntime.databaseBackupService,
            ),
        integrations =
            IntegrationRouteDeps(
                integrationRuntime = integrationRuntime,
                seerrIntegrationService = integrationRuntime?.seerrIntegrationService,
                zombieRequestService = coreRuntime.zombieRequestService,
                requestFunnelService = coreRuntime.requestFunnelService,
                mediaRequestQueryService = coreRuntime.mediaRequestQueryService,
                mediaRequestTriageService = coreRuntime.mediaRequestTriageService,
                mediaRequestSyncService = coreRuntime.mediaRequestSyncService,
                mediaRequestConfigService = coreRuntime.mediaRequestConfigService,
                serverIntegrationConfigService = coreRuntime.serverIntegrationConfigService,
                serverInboundWebhookService = coreRuntime.serverInboundWebhookService,
                serverCompanionPluginService = coreRuntime.serverCompanionPluginService,
                reportedIssueQueryService = coreRuntime.reportedIssueQueryService,
                reportedIssueSyncService = coreRuntime.reportedIssueSyncService,
                reportedIssueTriageService = coreRuntime.reportedIssueTriageService,
                issueTrackerReceiverService = coreRuntime.issueTrackerReceiverService,
                integrationProbeRateLimiter = integrationRuntime?.probeRateLimiter ?: authRuntime.adminProbeRateLimiter,
            ),
    )
}

internal fun createCacheInvalidator(
    bundles: List<RuntimeBundle>,
): () -> Unit = { invalidateRuntimeCaches(bundles) }

/**
 * Creates a [LeaderElectionCoordinator] whose acquire/step-down callbacks iterate uniformly over
 * [bundles] and coordinate SSE streams via [sseShutdownController] without referencing [Application].
 */
internal fun createLeaderElectionCoordinator(
    appConfig: AppConfig,
    bundles: List<RuntimeBundle>,
    leadershipState: MutableLeadershipState = MutableLeadershipState(initialLeader = false),
    sseShutdownController: SseShutdownController? = null,
    leaderLockFactory: (DatabaseConfig.Postgres, Long) -> LeaderLock = { pg, key ->
        PostgresAdvisoryLeaderLock.forConfig(pg, key)
    },
    onBeforeLeaderReady: suspend () -> Unit = {},
): LeaderElectionCoordinator? {
    if (!appConfig.leaderElection.enabled) {
        return null
    }
    val pgConfig =
        requireNotNull(appConfig.database as? DatabaseConfig.Postgres) {
            "Leader election requires DB_ENGINE=postgres"
        }
    val leaderLock = leaderLockFactory(pgConfig, appConfig.leaderElection.lockKey)
    val invalidateAllCaches = createCacheInvalidator(bundles)
    return LeaderElectionCoordinator(
        leaderLock = leaderLock,
        retryInterval = appConfig.leaderElection.retryIntervalSeconds.seconds,
        healthCheckInterval = appConfig.leaderElection.healthCheckIntervalSeconds.seconds,
        leadershipState = leadershipState,
        onBeforeBecomeLeader = {
            sseShutdownController?.resetIfNotStopping()
            onBeforeLeaderReady()
            invalidateAllCaches()
        },
        onLeadershipAcquired = {
            startLeaderManagedLifecycles(bundles)
        },
        onLeadershipLost = {
            sseShutdownController?.cancelCurrent(markAppStopping = false)
            invalidateAllCaches()
            val tasks = buildLeaderManagedShutdownTasks(bundles)
            val summary = stopAllWithBudget(OVERALL_SHUTDOWN_BUDGET, tasks)
            logShutdownSummary(summary, OVERALL_SHUTDOWN_BUDGET, phase = "leadership loss")
        },
    )
}

private fun loadStartupConfig(): Either<MiruError.ValidationError, AppConfig> {
    val hoconConfig = ConfigSource.fromClasspathResource("application.conf")
    return AppConfigLoader
        .load(env = System.getenv(), hocon = hoconConfig)
        .onLeft { error ->
            logger.error("Startup configuration failed: {}", error.message)
            error.fieldErrors.forEach { (field, detail) ->
                logger.error("  - {}: {}", field, detail)
            }
        }.onRight { appConfig ->
            logger.info(
                "Starting Miru on {}:{} (db={}, auth={})",
                appConfig.server.host,
                appConfig.server.port,
                appConfig.database::class.simpleName,
                appConfig.auth.mode,
            )
        }
}

private fun initDatabase(
    appConfig: AppConfig,
    telemetryListener: DatabaseTelemetryListener? = null,
): Either<MiruError, DatabaseHandle> =
    DatabaseFactory
        .createAndMigrate(appConfig.database, telemetryListener = telemetryListener)
        .onLeft { error ->
            logger.error("Database initialization failed: {}", error.message)
        }

internal fun initOidcServices(
    appConfig: AppConfig,
    authService: AuthService,
    accountRepository: AuthAccountRepository,
    emailLinker: EmailMediaUserLinker,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
): Pair<OidcClient?, OidcAuthService?> {
    if (!appConfig.auth.oidcEnabled) return null to null
    val oidcClient = OidcClient(config = appConfig.auth.oidc)
    val oidcAuthService =
        OidcAuthService(
            oidcClient = oidcClient,
            authService = authService,
            accountRepository = accountRepository,
            emailLinker = emailLinker,
            authConfig = appConfig.auth,
            encryptionKey = appConfig.security.encryptionKey,
            webhookEmitter = webhookEmitter,
        )
    return oidcClient to oidcAuthService
}

fun Application.miruModule(
    config: AppConfig,
    serverOptions: HttpServerOptions = HttpServerOptions(),
    auth: AuthRouteDeps = AuthRouteDeps(),
    media: MediaRouteDeps = MediaRouteDeps(),
    streaming: StreamingRouteDeps = StreamingRouteDeps(),
    operations: OperationsRouteDeps = OperationsRouteDeps(),
    integrations: IntegrationRouteDeps = IntegrationRouteDeps(),
) {
    val effectiveImportRuntime =
        resolveEffectiveImportRuntime(
            config = config,
            importRuntime = operations.importRuntime,
            tautulliImporterService = operations.tautulliImporterService,
            tautulliImportJobManager = operations.tautulliImportJobManager,
            jellystatImporterService = operations.jellystatImporterService,
            jellystatImportJobManager = operations.jellystatImportJobManager,
            tracearrImportJobManager = operations.tracearrImportJobManager,
            streamystatsImporterService = operations.streamystatsImporterService,
            streamystatsImportJobManager = operations.streamystatsImportJobManager,
            serverHistoryImportJobManager = operations.serverHistoryImportJobManager,
            duplicateReconciliationJobManager = operations.duplicateReconciliationJobManager,
            playbackReportingImporterService = operations.playbackReportingImporterService,
            playbackReportingImportJobManager = operations.playbackReportingImportJobManager,
        )
    if (serverOptions.sseShutdownController != null) {
        installSseShutdownController(serverOptions.sseShutdownController)
    } else {
        ensureSseShutdownJob()
    }
    if (serverOptions.manageRealtimeLifecycle) {
        registerRealtimeLifecycleHooks(serverOptions.realtime)
    }

    install(ContentNegotiation) {
        json(MiruJson)
    }
    installResponseCompression()
    install(SSE)
    installRequestLogging()
    installSecurityHeaders(resolveWebContentSecurityPolicy(config.server.staticWebDir))
    installConfiguredCors(config.server.corsAllowedOrigins)
    installCsrfGuard(
        corsAllowedOrigins = config.server.corsAllowedOrigins,
        trustProxyHeaders = config.server.trustProxyHeaders,
    )
    installDefaultStatusPages(jsonMaxBodyBytes = serverOptions.jsonMaxBodyBytes)

    val readinessService = ReadinessService(serverOptions.readinessChecks)
    val resolvedAuthService = auth.authService ?: auth.authRuntime?.authService
    if (auth.authRuntime != null) {
        auth.authRuntime.installAuth(this)
    } else if (resolvedAuthService != null) {
        installMiruAuth(
            authService = resolvedAuthService,
            authConfig = config.auth,
            enabledFeatures = config.enabledFeatures(),
        )
    }

    routing {
        this@routing.installRequestBodyLimit(jsonMaxBodyBytes = serverOptions.jsonMaxBodyBytes)
        healthRoutes(readinessService = readinessService, appVersion = serverOptions.appVersion)
        openApiRoutes()
        if (resolvedAuthService != null) {
            registerAuthenticatedRoutes(
                config = config,
                appVersion = serverOptions.appVersion,
                authService = resolvedAuthService,
                auth = auth,
                media = media,
                streaming = streaming,
                operations = operations,
                importRuntime = effectiveImportRuntime,
                integrations = integrations,
                serverOptions = serverOptions,
            )
        }
        val samePortMetrics = config.metrics.enabled && config.metrics.port == config.server.port
        if (operations.metricsService != null && samePortMetrics) {
            metricsRoutes(operations.metricsService)
        }
        staticWebRoutes(config.server.staticWebDir)
    }
    verifyApiRouteAuthPolicies(this)
    verifyApiRouteLeadershipPolicies(this)
}

private fun Application.registerRealtimeLifecycleHooks(
    realtime: RealtimeLifecycle?,
) {
    if (realtime == null) return
    monitor.subscribe(ApplicationStarted) {
        logger.info("Starting real-time media server pipeline")
        realtime.start()
    }
    monitor.subscribe(ApplicationStopping) {
        cancelSseStreams()
        logger.info("Stopping real-time media server pipeline")
        val summary =
            runBlocking {
                stopAllWithBudget(
                    OVERALL_SHUTDOWN_BUDGET,
                    listOf(NamedShutdownTask("realtime-pipeline") { realtime.stop() }),
                )
            }
        logShutdownSummary(summary, OVERALL_SHUTDOWN_BUDGET, phase = "realtime shutdown")
    }
}

private fun Routing.registerAuthenticatedRoutes(
    config: AppConfig,
    appVersion: String,
    authService: AuthService,
    auth: AuthRouteDeps,
    media: MediaRouteDeps,
    streaming: StreamingRouteDeps,
    operations: OperationsRouteDeps,
    importRuntime: AdminImportRuntime,
    integrations: IntegrationRouteDeps,
    serverOptions: HttpServerOptions,
) {
    val leadershipState = serverOptions.leadershipState
    val authRateLimiter = auth.authRateLimiter ?: AuthRateLimiter(config.auth.rateLimit)
    authRoutes(
        authService = authService,
        cookieSecureMode = config.auth.cookieSecure,
        authRateLimiter = authRateLimiter,
        trustProxyHeaders = config.server.trustProxyHeaders,
        oidcAuthService = auth.oidcAuthService,
        profileImport =
            ProfileImportSources(
                artworkProxyService = media.artworkProxyService,
                syncServerUsers = media.syncServerUsers ?: {},
            ),
        webhookEmitter = operations.webhookEmitter,
        leadershipState = leadershipState,
        appVersion = appVersion,
    )
    media.mountSelfServiceMediaLinkRoutes(
        this,
        authRateLimiter,
        config.server.trustProxyHeaders,
        operations.webhookEmitter,
        leadershipState,
    )
    webPushRoutes(
        webPushService = streaming.webPushService,
        webPushDispatcher = streaming.webPushDispatcher,
        probeRateLimiter = auth.adminProbeRateLimiter,
        leadershipState = leadershipState,
    )
    notificationRoutes(
        notificationPolicyService = streaming.notificationPolicyService,
        accountNotificationPreferencesService = streaming.accountNotificationPreferencesService,
        leadershipState = leadershipState,
    )
    registerMediaAndStreamingRoutes(
        config = config,
        appVersion = appVersion,
        media = media,
        streaming = streaming,
        serverOptions = serverOptions,
    )
    registerOperationsAndIntegrationRoutes(
        config = config,
        auth = auth,
        media = media,
        streaming = streaming,
        operations = operations,
        importRuntime = importRuntime,
        integrations = integrations,
        leadershipState = leadershipState,
    )
}

private fun Routing.registerMediaAndStreamingRoutes(
    config: AppConfig,
    appVersion: String,
    media: MediaRouteDeps,
    streaming: StreamingRouteDeps,
    serverOptions: HttpServerOptions,
) {
    val leadershipState = serverOptions.leadershipState
    media.plexOAuthService?.let { plexOAuthRoutes(plexOAuthService = it, leadershipState = leadershipState) }
    media.jellyfinQuickConnectService?.let {
        jellyfinQuickConnectRoutes(jellyfinQuickConnectService = it, leadershipState = leadershipState)
    }
    media.mediaServerStatusService?.let {
        serverRoutes(
            mediaServerStatusService = it,
            mediaServerManagementService = media.mediaServerManagementService,
            mediaServerOnboardingService = media.mediaServerOnboardingService,
            libraryExclusionService = media.libraryExclusionService,
            leadershipState = leadershipState,
        )
    }
    media.artworkProxyService?.let { artworkRoutes(artworkProxyService = it) }
    media.mediaDetailsService?.let { mediaDetailsRoutes(mediaDetailsService = it) }
    streaming.streamsAndUsersService?.let {
        streamsAndUsersRoutes(
            streamsAndUsersService = it,
            sessionEvents = streaming.sessionEvents,
            keepaliveInterval = serverOptions.sseKeepaliveInterval,
            leadershipState = leadershipState,
            mediaServerRegistry = media.mediaServerRegistry,
            mediaServerStatusService = media.mediaServerStatusService,
            userNotificationBus = streaming.userNotificationBus,
        )
    }
    streaming.streamControlService?.let {
        streamControlRoutes(streamControlService = it, leadershipState = leadershipState)
    }
    streaming.analyticsServices?.let { historyStatsRoutes(analyticsServices = it) }
    media.libraryQueryService?.let {
        libraryRoutes(
            libraryQueryService = it,
            librarySyncTrigger = media.librarySyncTrigger,
            leadershipState = leadershipState,
            userNotificationEmitter = streaming.userNotificationEmitter,
        )
    }
    media.libraryBundleService?.let {
        libraryBundleRoutes(libraryBundleService = it, leadershipState = leadershipState)
    }
    streaming.tautulliCompatService?.let {
        tautulliCompatRoutes(
            tautulliCompatService = it,
            watchedThresholdPercent = config.session.watchedThresholdPercent,
            appVersion = appVersion,
        )
    }
}

@Suppress("LongParameterList")
private fun Routing.registerOperationsAndIntegrationRoutes(
    config: AppConfig,
    auth: AuthRouteDeps,
    media: MediaRouteDeps,
    streaming: StreamingRouteDeps,
    operations: OperationsRouteDeps,
    importRuntime: AdminImportRuntime,
    integrations: IntegrationRouteDeps,
    leadershipState: LeadershipState,
) {
    val notificationEmitter = streaming.userNotificationEmitter
    operations.webhookService?.let { webhookRoutes(webhookService = it, leadershipState = leadershipState) }
    operations.inboundWebhookService?.let { inboundService ->
        val rateLimiter = operations.inboundWebhookRateLimiter ?: InboundWebhookRateLimiter()
        inboundWebhookRoutes(
            inboundWebhookService = inboundService,
            rateLimiter = rateLimiter,
            trustProxyHeaders = config.server.trustProxyHeaders,
            leadershipState = leadershipState,
        )
        integrations.issueTrackerReceiverService?.let { trackerReceiver ->
            issueTrackerRoutes(
                inboundWebhookService = inboundService,
                issueTrackerReceiverService = trackerReceiver,
                trustProxyHeaders = config.server.trustProxyHeaders,
                leadershipState = leadershipState,
            )
        }
    }
    if (importRuntime.hasAnyRoutes) {
        adminImportRoutes(
            tautulliImporterService = importRuntime.tautulliImporterService,
            watchedThresholdPercent = config.session.watchedThresholdPercent,
            maxUploadBytes = operations.tautulliMaxUploadBytes,
            tautulliImportJobManager = importRuntime.tautulliImportJobManager,
            jellystatImporterService = importRuntime.jellystatImporterService,
            jellystatImportJobManager = importRuntime.jellystatImportJobManager,
            tracearrImportJobManager = importRuntime.tracearrImportJobManager,
            streamystatsImporterService = importRuntime.streamystatsImporterService,
            streamystatsImportJobManager = importRuntime.streamystatsImportJobManager,
            serverHistoryImportJobManager = importRuntime.serverHistoryImportJobManager,
            duplicateReconciliationJobManager = importRuntime.duplicateReconciliationJobManager,
            playbackReportingImporterService = importRuntime.playbackReportingImporterService,
            playbackReportingImportJobManager = importRuntime.playbackReportingImportJobManager,
            importCoordinator = importRuntime.importOperationCoordinator,
            probeRateLimiter = auth.adminProbeRateLimiter,
            leadershipState = leadershipState,
            tempDir = operations.tautulliTempDir,
        )
    }
    systemCapabilitiesRoutes(enabledFeatures = config.enabledFeatures())
    operations.releaseCheckService?.let { systemUpdateRoutes(releaseCheckService = it) }
    operations.scheduledJobService?.let {
        scheduledJobRoutes(
            scheduledJobService = it,
            leadershipState = leadershipState,
            userNotificationEmitter = notificationEmitter,
        )
    }
    operations.databaseBackupService?.let {
        backupRoutes(
            backupService = it,
            scheduledJobService = operations.scheduledJobService,
            leadershipState = leadershipState,
            probeRateLimiter = auth.adminProbeRateLimiter,
            userNotificationEmitter = notificationEmitter,
        )
    }
    if (integrations.integrationRuntime != null) {
        integrations.integrationRuntime.registerRoutes(this, leadershipState)
        mediaRequestAnalyticsRoutes(
            zombieRequestService = integrations.zombieRequestService,
            requestFunnelService = integrations.requestFunnelService,
        )
    } else {
        externalIntegrationRoutes(
            seerrIntegrationService = integrations.seerrIntegrationService,
            seerrInboundWebhookService = integrations.seerrInboundWebhookService,
            zombieRequestService = integrations.zombieRequestService,
            requestFunnelService = integrations.requestFunnelService,
            probeRateLimiter = integrations.integrationProbeRateLimiter ?: auth.adminProbeRateLimiter,
            leadershipState = leadershipState,
        )
    }
    integrations.mountServerIntegrationRoutes(this, auth.adminProbeRateLimiter, leadershipState)
    val reqQuery = integrations.mediaRequestQueryService
    val reqTriage = integrations.mediaRequestTriageService
    val reqSync = integrations.mediaRequestSyncService
    if (reqQuery != null && reqTriage != null && reqSync != null) {
        mediaRequestRoutes(
            queryService = reqQuery,
            triageService = reqTriage,
            syncService = reqSync,
            configService = integrations.mediaRequestConfigService,
            leadershipState = leadershipState,
            requestPosterProxy = media.artworkProxyService,
        )
    }
    val issueQuery = integrations.reportedIssueQueryService
    val issueSync = integrations.reportedIssueSyncService
    if (issueQuery != null && issueSync != null) {
        reportedIssueRoutes(
            queryService = issueQuery,
            syncService = issueSync,
            triageService = integrations.reportedIssueTriageService,
            probeRateLimiter = integrations.integrationProbeRateLimiter ?: auth.adminProbeRateLimiter,
            leadershipState = leadershipState,
        )
    }
}

private fun Application.installResponseCompression() {
    install(Compression) {
        gzip {
            priority = 1.0
            minimumSize(COMPRESSION_MIN_SIZE_BYTES)
        }
        deflate {
            priority = 0.9
            minimumSize(COMPRESSION_MIN_SIZE_BYTES)
        }
        excludeContentType(
            ContentType.Text.EventStream,
            ContentType.Image.Any,
            ContentType.Application.GZip,
        )
        condition {
            val path = request.path()
            val isBackupDownload = path.startsWith("/api/v1/admin/backups/") && path.endsWith("/download")
            path != "/api/v1/streams/events" &&
                !isBackupDownload &&
                !response.headers.contains(HttpHeaders.ContentEncoding)
        }
    }
}

private fun Application.installConfiguredCors(allowedOrigins: List<String>) {
    if (allowedOrigins.isEmpty()) return
    val parsedOrigins =
        allowedOrigins.map { raw ->
            requireNotNull(CorsOrigin.parse(raw)) {
                "Invalid CORS allowed origin '$raw': expected explicit http:// or https:// origin without wildcards or paths"
            }
        }
    install(CORS) {
        parsedOrigins.forEach { origin ->
            allowHost(origin.canonicalHostPort, schemes = listOf(origin.scheme))
        }
        allowCredentials = true
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.ContentType)
        allowHeader("X-Api-Key")
        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Delete)
    }
}

private fun Application.installDefaultStatusPages(jsonMaxBodyBytes: Long) {
    install(StatusPages) {
        exception<PayloadTooLargeException> { call, _ ->
            if (call.isHandled) return@exception
            call.respondError(payloadTooLargeErrorForCall(call, jsonMaxBodyBytes))
        }
        exception<BadRequestException> { call, cause ->
            val error =
                if (findPayloadTooLargeCause(cause) != null) {
                    payloadTooLargeErrorForCall(call, jsonMaxBodyBytes)
                } else {
                    MiruError.ValidationError(
                        message = cause.message ?: "Malformed request payload",
                    )
                }
            call.respondError(error)
        }
        // Both are IOExceptions, not BadRequestExceptions: without these, a body that is not JSON is a 500
        exception<UnsupportedMediaTypeException> { call, _ -> call.respondError(nonJsonRequestBodyError()) }
        exception<CannotTransformContentToTypeException> { call, _ -> call.respondError(nonJsonRequestBodyError()) }
        exception<CancellationException> { call, cause ->
            logger.debug("Request cancelled at {}: {}", call.request.path(), cause.message)
            throw cause
        }
        exception<Throwable> { call, cause ->
            call.respondError(
                MiruError.InternalError(
                    message = cause.message ?: "Unhandled server exception",
                    cause = cause,
                ),
            )
        }
    }
}

/** The 400 for a JSON endpoint whose request body is sent without `Content-Type: application/json`. */
internal fun nonJsonRequestBodyError(): MiruError.ValidationError =
    MiruError.ValidationError(
        message = "The request body must be JSON, sent with Content-Type: application/json",
        fieldErrors = mapOf(HttpHeaders.ContentType to "must be application/json"),
    )
