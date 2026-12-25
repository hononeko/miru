package app.hononeko.miru

import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.runtime.ServerRuntimeFactory
import app.hononeko.miru.adapter.dispatcharr.DispatcharrMediaServerProvider
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectClient
import app.hononeko.miru.adapter.jellyfin.createJellyfinHttpClient
import app.hononeko.miru.adapter.navidrome.NavidromeMediaServerProvider
import app.hononeko.miru.adapter.opensubsonic.OpenSubsonicMediaServerProvider
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.silo.SiloMediaServerProvider
import app.hononeko.miru.adapter.plex.PlexOAuthClient
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.artwork.ArtworkCacheTierStats
import app.hononeko.miru.artwork.ArtworkProxyService
import app.hononeko.miru.artwork.ImageTranscoder
import app.hononeko.miru.artwork.NativeImageTranscoder
import app.hononeko.miru.artwork.NoOpImageTranscoder
import app.hononeko.miru.artwork.TieredArtworkCache
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.AuthRateLimiter
import app.hononeko.miru.auth.AuthService
import app.hononeko.miru.auth.EmailMediaUserLinker
import app.hononeko.miru.auth.ProfileImportSources
import app.hononeko.miru.auth.SessionCleanupService
import app.hononeko.miru.auth.installMiruAuth
import app.hononeko.miru.auth.mediaServerSecretDecryptor
import app.hononeko.miru.auth.verifyApiRouteAuthPolicies
import app.hononeko.miru.auth.verifyApiRouteLeadershipPolicies
import app.hononeko.miru.auth.oidc.OidcAuthService
import app.hononeko.miru.auth.oidc.OidcClient
import app.hononeko.miru.backup.JdkHttpS3BackupClient
import app.hononeko.miru.backup.S3BackupClient
import app.hononeko.miru.backup.UnsupportedDatabaseBackupSnapshotPort
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.config.BackupDirResolution
import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.resolveBackupDir
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.health.NamedReadinessCheck
import app.hononeko.miru.health.ReadinessService
import app.hononeko.miru.leadership.LeaderElectionCoordinator
import app.hononeko.miru.leadership.LeaderLock
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.leadership.PostgresAdvisoryLeaderLock
import app.hononeko.miru.http.MAX_TAUTULLI_UPLOAD_BYTES
import app.hononeko.miru.http.adminImportRoutes
import app.hononeko.miru.http.artworkRoutes
import app.hononeko.miru.http.authRoutes
import app.hononeko.miru.http.backupRoutes
import app.hononeko.miru.http.externalIntegrationRoutes
import app.hononeko.miru.http.createDedicatedMetricsServer
import app.hononeko.miru.http.findPayloadTooLargeCause
import app.hononeko.miru.http.healthRoutes
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
import app.hononeko.miru.analytics.http.historyStatsRoutes
import app.hononeko.miru.analytics.service.AnalyticsServices
import app.hononeko.miru.analytics.service.RequestFunnelService
import arrow.core.Either
import app.hononeko.miru.http.installCsrfGuard
import app.hononeko.miru.http.installRequestBodyLimit
import app.hononeko.miru.http.installRequestLogging
import app.hononeko.miru.http.installSecurityHeaders
import app.hononeko.miru.http.jellyfinQuickConnectRoutes
import app.hononeko.miru.http.libraryBundleRoutes
import app.hononeko.miru.http.libraryRoutes
import app.hononeko.miru.http.mediaDetailsRoutes
import app.hononeko.miru.http.metricsRoutes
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
import app.hononeko.miru.http.webhookRoutes
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.reconcile.DuplicateReconciliationJobManager
import app.hononeko.miru.importer.server.MediaServerHistoryImportJobManager
import app.hononeko.miru.importer.tracearr.TracearrImportJobManager
import app.hononeko.miru.library.LibraryStatsCollector
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.metrics.MiruMetricsService
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.DatabaseReadinessCheck
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.SqliteDatabaseBackupSnapshotPort
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import app.hononeko.miru.persistence.repository.BackupS3ConfigRepository
import app.hononeko.miru.persistence.repository.BackupSettingsRepository
import app.hononeko.miru.persistence.repository.CachingGuardrailRuleRepository
import app.hononeko.miru.persistence.repository.CachingLibraryBundleRepository
import app.hononeko.miru.persistence.repository.CachingLibraryExclusionRepository
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.repository.CachingWebhookTargetRepository
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.repository.ExposedBackupS3ConfigRepository
import app.hononeko.miru.persistence.repository.ExposedBackupSettingsRepository
import app.hononeko.miru.persistence.repository.ExposedGuardrailRuleRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryBundleRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedReleaseCheckStateRepository
import app.hononeko.miru.persistence.repository.ExposedScheduledJobRepository
import app.hononeko.miru.persistence.repository.ExposedTelemetryStateRepository
import app.hononeko.miru.persistence.repository.ExposedStreamTerminationAuditRepository
import app.hononeko.miru.persistence.repository.ExposedWebhookDeliveryRepository
import app.hononeko.miru.persistence.repository.ExposedWebhookTargetRepository
import app.hononeko.miru.persistence.repository.GuardrailRuleRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryBundleRepository
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ScheduledJobRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.WebhookTargetRepository
import app.hononeko.miru.runtime.AnalyticsRuntime
import app.hononeko.miru.runtime.AuthRuntime
import app.hononeko.miru.runtime.CoreRuntime
import app.hononeko.miru.runtime.ImportRuntime
import app.hononeko.miru.runtime.IntegrationRuntime
import app.hononeko.miru.runtime.PersistenceRuntime
import app.hononeko.miru.runtime.RuntimeBundle
import app.hononeko.miru.runtime.buildLeaderManagedShutdownTasks
import app.hononeko.miru.runtime.createAnalyticsRuntime
import app.hononeko.miru.runtime.createAnalyticsStatsCache
import app.hononeko.miru.runtime.createAuthRuntime
import app.hononeko.miru.runtime.createCoreRuntime
import app.hononeko.miru.runtime.createImportRuntime
import app.hononeko.miru.runtime.createIntegrationRuntime
import app.hononeko.miru.runtime.createPersistenceRuntime
import app.hononeko.miru.runtime.invalidateRuntimeCaches
import app.hononeko.miru.runtime.resolveEffectiveImportRuntime
import app.hononeko.miru.runtime.startLeaderManagedLifecycles
import app.hononeko.miru.scheduler.ScheduledJobService
import app.hononeko.miru.scheduler.createBuiltInScheduledJobDefinitions
import app.hononeko.miru.scheduler.runStatsRollupMaintenance
import app.hononeko.miru.service.DatabaseBackupService
import app.hononeko.miru.service.JellyfinQuickConnectService
import app.hononeko.miru.service.LibraryBundleService
import app.hononeko.miru.service.LibraryExclusionService
import app.hononeko.miru.service.LibraryQueryService
import app.hononeko.miru.service.LibrarySyncTrigger
import app.hononeko.miru.service.MediaDetailsService
import app.hononeko.miru.service.MediaSectionAccessChecker
import app.hononeko.miru.service.MediaSeerrContextResolver
import app.hononeko.miru.service.MediaUserIdentityCache
import app.hononeko.miru.service.MediaServerManagementService
import app.hononeko.miru.service.MediaServerOnboardingService
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.service.MediaUserSyncService
import app.hononeko.miru.service.PlexOAuthService
import app.hononeko.miru.service.ReleaseCheckService
import app.hononeko.miru.service.SeerrIntegrationService
import app.hononeko.miru.service.SeerrRequestSyncService
import app.hononeko.miru.service.ZombieRequestService
import app.hononeko.miru.service.createReleaseCheckHttpClient
import app.hononeko.miru.service.VersionTelemetryService
import app.hononeko.miru.service.createTelemetryHttpClient
import app.hononeko.miru.service.StreamControlService
import app.hononeko.miru.service.StreamGuardrailRunner
import app.hononeko.miru.service.StreamsAndUsersService
import app.hononeko.miru.service.TautulliCompatService
import app.hononeko.miru.service.WebhookService
import app.hononeko.miru.session.LiveActiveSessionRepository
import app.hononeko.miru.session.SessionEvent
import app.hononeko.miru.webhook.DefaultWebhookContextResolver
import app.hononeko.miru.webhook.PinnedWebhookHttpPoster
import app.hononeko.miru.webhook.RealtimeConnectionWebhookSource
import app.hononeko.miru.webhook.RepositoryWebhookTargetProvider
import app.hononeko.miru.webhook.ServerHealthWebhookSource
import app.hononeko.miru.webhook.SessionWebhookSource
import app.hononeko.miru.webhook.WebhookDispatcher
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookRail
import app.hononeko.miru.webhook.WebhookSourceRunner
import app.hononeko.miru.webhook.toWebhookServerPayload
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.install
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
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.slf4j.bridge.SLF4JBridgeHandler
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = LoggerFactory.getLogger("app.hononeko.miru.Application")
private val DEFAULT_SSE_KEEPALIVE_INTERVAL = 15.seconds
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

    runServer()
}

internal data class CoreServiceWiring(
    val mediaServerHttpEngine: SharedMediaServerHttpEngine,
    val mediaServerRegistry: MediaServerRegistry,
    val mediaServerStatusService: MediaServerStatusService,
    val mediaServerOnboardingService: MediaServerOnboardingService,
    val libraryRepository: LibraryRepository,
    val plexOAuthHttpClient: LazyCloseableHttpClient,
    val plexOAuthService: PlexOAuthService,
    val jellyfinQuickConnectHttpClient: LazyCloseableHttpClient,
    val jellyfinQuickConnectClient: JellyfinQuickConnectClient,
    val jellyfinQuickConnectService: JellyfinQuickConnectService,
    val artworkCache: TieredArtworkCache,
    val artworkProxyService: ArtworkProxyService,
    val sectionAccessChecker: MediaSectionAccessChecker,
    val liveActiveSessionRepository: LiveActiveSessionRepository,
    val streamsAndUsersService: StreamsAndUsersService,
    val guardrailRuleRepository: CachingGuardrailRuleRepository,
    val streamControlService: StreamControlService,
    val libraryQueryService: LibraryQueryService,
    val libraryExclusionService: LibraryExclusionService,
    val libraryBundleService: LibraryBundleService,
    val webhookBundle: WebhookServicesBundle,
    val mediaDetailsService: MediaDetailsService,
    val tautulliCompatService: TautulliCompatService,
    val releaseCheckHttpClient: LazyCloseableHttpClient,
    val releaseCheckService: ReleaseCheckService,
    val telemetryHttpClient: LazyCloseableHttpClient,
    val versionTelemetryService: VersionTelemetryService,
    val databaseBackupService: DatabaseBackupService,
    val syncServices: SyncServices,
)

private val INITIAL_FOLLOWER_STATE: LeadershipState =
    object : LeadershipState {
        private val followerFlow = MutableStateFlow(false).asStateFlow()
        override val isLeader: Boolean = false
        override val state: StateFlow<Boolean> = followerFlow
    }

internal data class ServerRuntime(
    val server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>,
    val persistenceRuntime: PersistenceRuntime,
    val authRuntime: AuthRuntime,
    val coreRuntime: CoreRuntime,
    val analyticsRuntime: AnalyticsRuntime,
    val importRuntime: ImportRuntime,
    val integrationRuntime: IntegrationRuntime,
    val leaderElectionCoordinator: LeaderElectionCoordinator?,
) {
    val bundles: List<RuntimeBundle>
        get() = listOf(coreRuntime, authRuntime, analyticsRuntime, importRuntime, integrationRuntime, persistenceRuntime)

    val wiring: CoreServiceWiring
        get() = coreRuntime.wiring

    val authService: AuthService
        get() = authRuntime.authService

    val statsCache: StatsResultCache
        get() = analyticsRuntime.statsCache

    val mediaServerRepository: CachingMediaServerRepository
        get() = persistenceRuntime.mediaServerRepository

    val metricsRuntime: MetricsRuntime?
        get() = coreRuntime.metricsRuntime

    val oidcClient: OidcClient?
        get() = authRuntime.oidcClient

    val authActivityScope: CoroutineScope
        get() = authRuntime.authActivityScope

    val tautulliImportJobManager: TautulliImportJobManager
        get() = importRuntime.tautulliImportJobManager

    val tracearrImportJobManager: TracearrImportJobManager
        get() = importRuntime.tracearrImportJobManager
}

private fun runServer() {
    val appVersion = resolveAppVersion()
    val appConfig = loadStartupConfig()
    val databaseHandle = initDatabase(appConfig)
    val runtime =
        createServerRuntime(
            appConfig = appConfig,
            appVersion = appVersion,
            databaseHandle = databaseHandle,
        )
    try {
        runtime.metricsRuntime?.dedicatedServer?.let { dedicatedMetricsServer ->
            logger.info("Starting Prometheus metrics listener on {}:{}", appConfig.metrics.host, appConfig.metrics.port)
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

internal fun createServerRuntime(
    appConfig: AppConfig,
    appVersion: String,
    databaseHandle: DatabaseHandle,
    leaderLockFactory: (DatabaseConfig.Postgres, Long) -> LeaderLock = { pg, key ->
        PostgresAdvisoryLeaderLock.forConfig(pg, key)
    },
): ServerRuntime {
    val leadershipRef =
        AtomicReference(
            if (appConfig.leaderElection.enabled) INITIAL_FOLLOWER_STATE else LeadershipState.ALWAYS_LEADER,
        )
    val isLeader: () -> Boolean = { leadershipRef.get().isLeader }
    val singleReplicaCacheActive: () -> Boolean = { !appConfig.leaderElection.enabled && isLeader() }

    val statsCache = createAnalyticsStatsCache(appConfig, isCacheActive = isLeader)
    val persistenceRuntime =
        createPersistenceRuntime(
            databaseHandle = databaseHandle,
            statsCache = statsCache,
            isLeader = isLeader,
            singleReplicaCacheActive = singleReplicaCacheActive,
            reconcileOnLeaderTakeover = appConfig.leaderElection.enabled,
        )
    if (!appConfig.leaderElection.enabled) {
        runBlocking { persistenceRuntime.reconcileRollups("startup") }
    }
    if (!appConfig.mediaServers.features.music) {
        runBlocking {
            warnIfLegacyMusicDataPresent(
                libraryRepository = persistenceRuntime.libraryRepository,
                historyReadRepository = persistenceRuntime.historyReadRepository,
            )
        }
    }
    val adapterResolverRef = AtomicReference<app.hononeko.miru.adapter.ServerAdapterResolver?>(null)
    val baseAuthRuntime =
        createAuthRuntime(
            appConfig = appConfig,
            persistenceRuntime = persistenceRuntime,
            principalCacheActive = singleReplicaCacheActive,
            adapterResolverProvider = { adapterResolverRef.get() },
        )
    val analyticsRuntime =
        createAnalyticsRuntime(
            appConfig = appConfig,
            persistenceRuntime = persistenceRuntime,
            statsCache = statsCache,
            adapterResolverProvider = { adapterResolverRef.get() },
        )
    val mediaServerHttpEngine = SharedMediaServerHttpEngine()
    val sectionAccessCheckerRef = AtomicReference<MediaSectionAccessChecker?>(null)
    val integrationRuntime =
        createIntegrationRuntime(
            appConfig = appConfig,
            persistenceRuntime = persistenceRuntime,
            mediaServerHttpEngine = mediaServerHttpEngine,
            statsCache = statsCache,
            sectionAccessCheckerProvider = { sectionAccessCheckerRef.get() },
            onCacheInvalidated = { statsCache.invalidateAll() },
        )
    val coreRuntime =
        createCoreRuntime(
            appConfig = appConfig,
            appVersion = appVersion,
            persistenceRuntime = persistenceRuntime,
            authRuntime = baseAuthRuntime,
            analyticsRuntime = analyticsRuntime,
            isLeader = isLeader,
            mediaServerHttpEngine = mediaServerHttpEngine,
            seerrRequestSyncService = integrationRuntime.seerrRequestSyncService,
            mediaSeerrContextResolver = integrationRuntime.mediaSeerrContextResolver,
        )
    adapterResolverRef.set(coreRuntime.mediaServerRegistry)
    sectionAccessCheckerRef.set(coreRuntime.sectionAccessChecker)
    val authRuntime = baseAuthRuntime.withOidc(webhookEmitter = coreRuntime.webhookBundle.rail)
    authRuntime.attachProfileAutoImporter(
        artworkProxyService = coreRuntime.artworkProxyService,
        scope = coreRuntime.syncServices.userSyncScope,
    )
    val importRuntime =
        createImportRuntime(
            appConfig = appConfig,
            persistenceRuntime = persistenceRuntime,
            mediaServerHttpEngine = coreRuntime.mediaServerHttpEngine,
            webhookEmitter = coreRuntime.webhookBundle.rail,
            onAccountProfileChanged = { authRuntime.authService.invalidateAccount(it) },
            adapterResolver = coreRuntime.mediaServerRegistry,
        )

    val bundles: List<RuntimeBundle> =
        listOf(coreRuntime, authRuntime, analyticsRuntime, importRuntime, integrationRuntime, persistenceRuntime)
    val applicationRef = AtomicReference<Application?>(null)
    val leaderElectionCoordinator =
        createLeaderElectionCoordinator(
            appConfig = appConfig,
            bundles = bundles,
            applicationProvider = { applicationRef.get() },
            leaderLockFactory = leaderLockFactory,
        )
    if (leaderElectionCoordinator != null) {
        leadershipRef.set(leaderElectionCoordinator)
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
            onApplicationCreated = { applicationRef.set(it) },
        )
    return ServerRuntime(
        server = server,
        persistenceRuntime = persistenceRuntime,
        authRuntime = authRuntime,
        coreRuntime = coreRuntime,
        analyticsRuntime = analyticsRuntime,
        importRuntime = importRuntime,
        integrationRuntime = integrationRuntime,
        leaderElectionCoordinator = leaderElectionCoordinator,
    )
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
        listOfNotNull(coreRuntime, authRuntime, analyticsRuntime, importRuntime, integrationRuntime, persistenceRuntime),
    leaderElectionCoordinator: LeaderElectionCoordinator? = null,
    onApplicationCreated: (Application) -> Unit = {},
): EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> {
    val readinessChecks = listOf(NamedReadinessCheck("database", DatabaseReadinessCheck(persistenceRuntime.databaseHandle)))
    val leadershipState: LeadershipState = leaderElectionCoordinator ?: LeadershipState.ALWAYS_LEADER
    return embeddedServer(
        factory = Netty,
        configure = {
            connector {
                host = appConfig.server.host
                port = appConfig.server.port
            }
            shutdownGracePeriod = NETTY_SHUTDOWN_GRACE_PERIOD_MS
            shutdownTimeout = NETTY_SHUTDOWN_TIMEOUT_MS
        },
    ) {
        onApplicationCreated(this)
        registerLifecycleHandlers(
            bundles = bundles,
            leaderElectionCoordinator = leaderElectionCoordinator,
        )
        miruModule(
            config = appConfig,
            readinessChecks = readinessChecks,
            appVersion = appVersion,
            realtime = coreRuntime.mediaServerRegistry,
            authRuntime = authRuntime,
            authService = authRuntime.authService,
            oidcAuthService = authRuntime.oidcAuthService,
            artworkProxyService = coreRuntime.artworkProxyService,
            streamsAndUsersService = coreRuntime.streamsAndUsersService,
            streamControlService = coreRuntime.streamControlService,
            webhookService = coreRuntime.webhookBundle.service,
            sessionEvents = coreRuntime.mediaServerRegistry.sessionEvents,
            sseKeepaliveInterval = DEFAULT_SSE_KEEPALIVE_INTERVAL,
            analyticsServices = analyticsRuntime.services,
            libraryQueryService = coreRuntime.libraryQueryService,
            librarySyncTrigger = coreRuntime.syncServices.compositeLibrarySyncTrigger,
            mediaDetailsService = coreRuntime.mediaDetailsService,
            importRuntime = importRuntime.adminImportRuntime,
            tautulliCompatService = coreRuntime.tautulliCompatService,
            plexOAuthService = coreRuntime.plexOAuthService,
            jellyfinQuickConnectService = coreRuntime.jellyfinQuickConnectService,
            authRateLimiter = authRuntime.authRateLimiter,
            metricsService = coreRuntime.metricsRuntime?.service,
            mediaServerRegistry = coreRuntime.mediaServerRegistry,
            mediaServerStatusService = coreRuntime.mediaServerStatusService,
            mediaServerManagementService = coreRuntime.mediaServerManagementService,
            mediaServerOnboardingService = coreRuntime.mediaServerOnboardingService,
            libraryExclusionService = coreRuntime.libraryExclusionService,
            libraryBundleService = coreRuntime.libraryBundleService,
            syncServerUsers = { serverId -> coreRuntime.mediaServerRegistry.syncUsersOf(serverId) },
            leadershipState = leadershipState,
            webhookEmitter = coreRuntime.webhookBundle.rail,
            releaseCheckService = coreRuntime.releaseCheckService,
            scheduledJobService = coreRuntime.scheduledJobService,
            databaseBackupService = coreRuntime.databaseBackupService,
            seerrIntegrationService = integrationRuntime?.seerrIntegrationService,
            zombieRequestService = integrationRuntime?.zombieRequestService,
            requestFunnelService = integrationRuntime?.requestFunnelService,
            integrationProbeRateLimiter = integrationRuntime?.probeRateLimiter ?: AdminProbeRateLimiter(),
        )
    }
}

@Suppress("LongParameterList")
internal fun buildMainServer(
    appConfig: AppConfig,
    appVersion: String,
    databaseHandle: DatabaseHandle,
    wiring: CoreServiceWiring,
    authService: AuthService,
    oidcClient: OidcClient?,
    oidcAuthService: OidcAuthService?,
    tautulliImporterService: TautulliImporterService? = null,
    analyticsServices: AnalyticsServices,
    metricsRuntime: MetricsRuntime?,
    mediaServerManagementService: MediaServerManagementService,
    tautulliImportJobManager: TautulliImportJobManager? = null,
    tracearrImportJobManager: TracearrImportJobManager? = null,
    importRuntime: AdminImportRuntime? = null,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    leaderElectionCoordinator: LeaderElectionCoordinator? = null,
    authActivityScope: CoroutineScope? = null,
    onApplicationCreated: (Application) -> Unit = {},
): EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> {
    val effectiveImportRuntime =
        importRuntime
            ?: AdminImportRuntime(
                tautulliImporterService = tautulliImporterService,
                tautulliImportJobManager = tautulliImportJobManager,
                tracearrImportJobManager = tracearrImportJobManager,
            )
    val readinessChecks = listOf(NamedReadinessCheck("database", DatabaseReadinessCheck(databaseHandle)))
    return embeddedServer(
        factory = Netty,
        configure = {
            connector {
                host = appConfig.server.host
                port = appConfig.server.port
            }
            shutdownGracePeriod = NETTY_SHUTDOWN_GRACE_PERIOD_MS
            shutdownTimeout = NETTY_SHUTDOWN_TIMEOUT_MS
        },
    ) {
        onApplicationCreated(this)
        registerLifecycleHandlers(
            syncServices = wiring.syncServices,
            databaseHandle = databaseHandle,
            metricsRuntime = metricsRuntime,
            realtime = wiring.mediaServerRegistry,
            tautulliImportJobManager = null,
            wiring.plexOAuthHttpClient,
            AutoCloseable {
                runBlocking {
                    withTimeoutOrNull(3_000L) { wiring.jellyfinQuickConnectService.cleanupPendingAttempts() }
                }
            },
            wiring.jellyfinQuickConnectHttpClient,
            wiring.mediaServerHttpEngine,
            wiring.releaseCheckHttpClient,
            wiring.artworkCache,
            oidcClient,
            leaderElectionCoordinator = leaderElectionCoordinator,
            authActivityScope = authActivityScope,
            importJobManagers = effectiveImportRuntime.jobLifecycles,
        )
        miruModule(
            config = appConfig,
            readinessChecks = readinessChecks,
            appVersion = appVersion,
            realtime = wiring.mediaServerRegistry,
            authService = authService,
            oidcAuthService = oidcAuthService,
            artworkProxyService = wiring.artworkProxyService,
            streamsAndUsersService = wiring.streamsAndUsersService,
            streamControlService = wiring.streamControlService,
            webhookService = wiring.webhookBundle.service,
            sessionEvents = wiring.mediaServerRegistry.sessionEvents,
            sseKeepaliveInterval = DEFAULT_SSE_KEEPALIVE_INTERVAL,
            analyticsServices = analyticsServices,
            libraryQueryService = wiring.libraryQueryService,
            librarySyncTrigger = wiring.syncServices.compositeLibrarySyncTrigger,
            mediaDetailsService = wiring.mediaDetailsService,
            importRuntime = effectiveImportRuntime,
            tautulliCompatService = wiring.tautulliCompatService,
            plexOAuthService = wiring.plexOAuthService,
            jellyfinQuickConnectService = wiring.jellyfinQuickConnectService,
            metricsService = metricsRuntime?.service,
            mediaServerRegistry = wiring.mediaServerRegistry,
            mediaServerStatusService = wiring.mediaServerStatusService,
            mediaServerManagementService = mediaServerManagementService,
            mediaServerOnboardingService = wiring.mediaServerOnboardingService,
            libraryExclusionService = wiring.libraryExclusionService,
            libraryBundleService = wiring.libraryBundleService,
            syncServerUsers = { serverId -> wiring.mediaServerRegistry.syncUsersOf(serverId) },
            leadershipState = leadershipState,
            webhookEmitter = wiring.webhookBundle.rail,
            releaseCheckService = wiring.releaseCheckService,
            scheduledJobService = wiring.syncServices.scheduledJobService,
            databaseBackupService = wiring.databaseBackupService,
        )
    }
}

@Suppress("LongParameterList", "LongMethod")
internal fun createCoreServiceWiring(
    appConfig: AppConfig,
    appVersion: String,
    databaseHandle: DatabaseHandle,
    mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    playbackHistoryRepository: PlaybackHistoryRepository? = null,
    playbackWriteRepository: PlaybackWriteRepository =
        requireNotNull(playbackHistoryRepository) { "Either playbackWriteRepository or playbackHistoryRepository is required" },
    historyReadRepository: HistoryReadRepository =
        requireNotNull(playbackHistoryRepository) { "Either historyReadRepository or playbackHistoryRepository is required" },
    sessionRepository: ExposedAuthSessionRepository,
    emailLinker: EmailMediaUserLinker,
    accountRepository: AuthAccountRepository? = null,
    onExpiredSessionsCleaned: (Long) -> Unit = {},
    onAccountProfileChanged: (String) -> Unit = {},
    isCacheActive: () -> Boolean = { true },
    transactionRunner: DatabaseTransactionRunner = ExposedTransactionRunner(databaseHandle),
    refreshWrappedPatterns: (suspend () -> Either<MiruError, String>)? = null,
    refreshPersonalHighlights: (suspend () -> Either<MiruError, String>)? = null,
    onDeepLibrarySynced: (suspend () -> Unit)? = null,
    statsCache: StatsResultCache? = null,
    libraryRepository: LibraryRepository =
        ExposedLibraryRepository(databaseHandle).let { repo ->
            if (statsCache != null) repo.invalidatingStats(statsCache) else repo
        },
    libraryExclusionRepository: LibraryExclusionRepository =
        CachingLibraryExclusionRepository(
            delegate = ExposedLibraryExclusionRepository(databaseHandle),
            isCacheActive = isCacheActive,
        ).let { repo ->
            if (statsCache != null) repo.invalidatingStats(statsCache) else repo
        },
    libraryBundleRepository: LibraryBundleRepository =
        CachingLibraryBundleRepository(
            delegate = ExposedLibraryBundleRepository(databaseHandle),
            isCacheActive = isCacheActive,
        ).let { repo ->
            if (statsCache != null) repo.invalidatingStats(statsCache) else repo
        },
    identityCache: MediaUserIdentityCache? = null,
    sessionCleanupScopeOverride: CoroutineScope? = null,
    sessionCleanupServiceOverride: SessionCleanupService? = null,
    activeSessionRepositoryOverride: ExposedActiveSessionRepository? = null,
    scheduledJobRepositoryOverride: ScheduledJobRepository? = null,
    releaseCheckStateRepositoryOverride: ExposedReleaseCheckStateRepository? = null,
    telemetryStateRepositoryOverride: ExposedTelemetryStateRepository? = null,
    backupSettingsRepositoryOverride: BackupSettingsRepository? = null,
    backupS3ConfigRepositoryOverride: BackupS3ConfigRepository? = null,
    mediaServerHttpEngineOverride: SharedMediaServerHttpEngine? = null,
    seerrRequestSyncService: SeerrRequestSyncService? = null,
    mediaSeerrContextResolver: MediaSeerrContextResolver? = null,
): CoreServiceWiring {
    val mediaServerHttpEngine = mediaServerHttpEngineOverride ?: SharedMediaServerHttpEngine()
    val jellyfinQuickConnectHttpClient =
        LazyCloseableHttpClient { createJellyfinHttpClient(engine = mediaServerHttpEngine.engine) }
    val jellyfinQuickConnectClient = JellyfinQuickConnectClient({ jellyfinQuickConnectHttpClient.client }, appVersion)
    val excludedSectionsProvider: suspend (String) -> Set<String> = { sid ->
        libraryExclusionRepository.findByServer(sid).getOrNull().orEmpty()
    }
    val activeSessionRepository = activeSessionRepositoryOverride ?: ExposedActiveSessionRepository(databaseHandle)
    val mediaServerRegistry =
        createMediaServerRegistry(
            appConfig = appConfig,
            databaseHandle = databaseHandle,
            mediaServerRepository = mediaServerRepository,
            userRepository = userRepository,
            playbackHistoryRepository = playbackWriteRepository,
            jellyfinQuickConnectClient = jellyfinQuickConnectClient,
            mediaServerHttpEngine = mediaServerHttpEngine,
            transactionRunner = transactionRunner,
            excludedSectionsProvider = excludedSectionsProvider,
            libraryRepository = libraryRepository,
            onSkippedDisabledServer = { sid -> activeSessionRepository.deleteStaleMissing(sid, emptySet()) },
        )
    val mediaServerStatusService =
        MediaServerStatusService(
            mediaServerRegistry = mediaServerRegistry,
            mediaServerRepository = mediaServerRepository,
            userRepository = userRepository,
            encryptionKey = appConfig.security.encryptionKey,
            tautulliCompatEnabled = appConfig.tautulliCompat.enabled,
            libraryExclusionRepository = libraryExclusionRepository,
        )
    val liveActiveSessionRepository =
        LiveActiveSessionRepository(
            delegate = activeSessionRepository,
            enginesProvider = { mediaServerRegistry.runtimes.map { it.sessionEngine } },
            mediaServerRepository = mediaServerRepository,
            useLiveEngines = isCacheActive,
            topologyVersionProvider = { mediaServerRegistry.topologyVersion() },
            featurePolicy = mediaServerRegistry.featurePolicy,
        )
    val sectionAccessChecker =
        MediaSectionAccessChecker(
            libraryRepository = libraryRepository,
            adapterResolver = mediaServerRegistry,
            isCacheActive = isCacheActive,
            userRepository = userRepository,
            ownsLiveTvRatingKey =
                MediaSectionAccessChecker.createLiveTvOwnershipChecker(liveActiveSessionRepository, historyReadRepository),
        )
    val mediaServerOnboardingService =
        MediaServerOnboardingService(
            mediaServerRegistry = mediaServerRegistry,
            mediaServerRepository = mediaServerRepository,
            encryptionKey = appConfig.security.encryptionKey,
            libraryExclusionRepository = libraryExclusionRepository,
            onExclusionsChanged = { sectionAccessChecker.invalidateCache() },
        )
    val plexOAuthHttpClient =
        LazyCloseableHttpClient { createPlexHttpClient(engine = mediaServerHttpEngine.engine) }
    val plexOAuthService =
        createPlexOAuthService(
            appConfig = appConfig,
            plexOAuthHttpClient = plexOAuthHttpClient,
            appVersion = appVersion,
            onboardingService = mediaServerOnboardingService,
        )
    val jellyfinQuickConnectService =
        createJellyfinQuickConnectService(
            appConfig = appConfig,
            jellyfinQuickConnectClient = jellyfinQuickConnectClient,
            mediaServerRepository = mediaServerRepository,
            onboardingService = mediaServerOnboardingService,
        )
    val imageTranscoder = NativeImageTranscoder.tryLoad()
    val artworkCache = TieredArtworkCache.fromConfig(appConfig)
    val artworkProxyService =
        createArtworkProxyService(
            adapterResolver = mediaServerRegistry,
            userRepository = userRepository,
            libraryRepository = libraryRepository,
            sectionAccessChecker = sectionAccessChecker,
            authAccountRepository = accountRepository,
            imageTranscoder = imageTranscoder,
            tieredCache = artworkCache,
            mediaServerRepository = mediaServerRepository,
        )
    val streamsAndUsersService =
        createStreamsAndUsersService(
            liveActiveSessionRepository,
            userRepository,
            historyReadRepository,
            mediaServerRepository,
            mediaServerRegistry,
            accountRepository,
            onAccountProfileChanged,
            libraryRepository,
            transactionRunner,
            identityCache,
        )
    val webhookBundle =
        createWebhookServices(
            databaseHandle, mediaServerRegistry, mediaServerRepository, userRepository,
            historyReadRepository, appConfig, appVersion, accountRepository, isCacheActive,
        )
    val guardrailRuleRepository =
        CachingGuardrailRuleRepository(
            delegate = ExposedGuardrailRuleRepository(databaseHandle),
            isCacheActive = isCacheActive,
        )
    val streamControlService =
        createStreamControlService(
            adapterResolver = mediaServerRegistry,
            activeSessionRepository = activeSessionRepository,
            userRepository = userRepository,
            guardrailRuleRepository = guardrailRuleRepository,
            databaseHandle = databaseHandle,
            appConfig = appConfig,
            authAccountRepository = accountRepository,
            webhookEmitter = webhookBundle.rail,
        )
    val libraryQueryService =
        LibraryQueryService(
            libraryRepository = libraryRepository,
            mediaServerRepository = mediaServerRepository,
            statsCache = statsCache,
            libraryBundleRepository = libraryBundleRepository,
            historyReadRepository = historyReadRepository,
            sectionAccessChecker = sectionAccessChecker,
            featurePolicy = mediaServerRegistry.featurePolicy,
        )
    val libraryExclusionService =
        LibraryExclusionService(
            mediaServerRegistry = mediaServerRegistry,
            mediaServerRepository = mediaServerRepository,
            libraryRepository = libraryRepository,
            libraryExclusionRepository = libraryExclusionRepository,
            libraryBundleRepository = libraryBundleRepository,
            onExclusionsChanged = { sectionAccessChecker.invalidateCache() },
        )
    val libraryBundleService =
        LibraryBundleService(
            libraryBundleRepository = libraryBundleRepository,
            libraryRepository = libraryRepository,
            libraryExclusionRepository = libraryExclusionRepository,
            mediaServerRepository = mediaServerRepository,
            featurePolicy = mediaServerRegistry.featurePolicy,
        )
    val mediaDetailsService =
        createMediaDetailsService(
            adapterResolver = mediaServerRegistry,
            playbackHistoryRepository = historyReadRepository,
            libraryRepository = libraryRepository,
            sectionAccessChecker = sectionAccessChecker,
            mediaServerRepository = mediaServerRepository,
            userRepository = userRepository,
            authAccountRepository = accountRepository,
            seerrContextResolver = mediaSeerrContextResolver,
            featurePolicy = mediaServerRegistry.featurePolicy,
        )
    val tautulliCompatService =
        createTautulliCompatService(
            playbackHistoryRepository = historyReadRepository,
            userRepository = userRepository,
            libraryRepository = libraryRepository,
            mediaServerRepository = mediaServerRepository,
            mediaServerRegistry = mediaServerRegistry,
            authAccountRepository = accountRepository,
            activeSessionRepository = liveActiveSessionRepository,
        )
    val (releaseCheckHttpClient, releaseCheckService) =
        createReleaseCheckServices(
            appConfig,
            appVersion,
            releaseCheckStateRepositoryOverride ?: ExposedReleaseCheckStateRepository(databaseHandle),
        )
    val (telemetryHttpClient, versionTelemetryService) =
        createVersionTelemetryServices(
            appConfig = appConfig,
            appVersion = appVersion,
            stateRepository = telemetryStateRepositoryOverride ?: ExposedTelemetryStateRepository(databaseHandle),
        )
    val databaseBackupService =
        createDatabaseBackupService(
            appConfig = appConfig,
            appVersion = appVersion,
            databaseHandle = databaseHandle,
            settingsRepository = backupSettingsRepositoryOverride ?: ExposedBackupSettingsRepository(databaseHandle),
            s3ConfigRepository = backupS3ConfigRepositoryOverride ?: ExposedBackupS3ConfigRepository(databaseHandle),
            webhookEmitter = webhookBundle.rail,
        )
    val syncServices =
        createSyncServices(
            mediaServerRegistry = mediaServerRegistry,
            libraryRepository = libraryRepository,
            userRepository = userRepository,
            streamControlService = streamControlService,
            webhookSourceRunner = webhookBundle.sourceRunner,
            webhookRail = webhookBundle.rail,
            webhookDispatcher = webhookBundle.dispatcher,
            webhookScope = webhookBundle.scope,
            webhookTargetRepository = webhookBundle.targetRepository,
            sessionRepository = sessionRepository,
            onExpiredSessionsCleaned = onExpiredSessionsCleaned,
            scheduledJobRepository = scheduledJobRepositoryOverride ?: ExposedScheduledJobRepository(databaseHandle),
            refreshWrappedPatterns = refreshWrappedPatterns,
            refreshPersonalHighlights = refreshPersonalHighlights,
            runRollupMaintenance = {
                runStatsRollupMaintenance(
                    playbackHistoryRepository = playbackWriteRepository,
                    optimizeQueryPlanner = databaseHandle::optimizeQueryPlanner,
                )
            },
            releaseCheckService = releaseCheckService,
            versionTelemetryService = versionTelemetryService,
            databaseBackupService = databaseBackupService,
            backupConfig = appConfig.backup,
            onLibrarySynced = { sectionAccessChecker.invalidateCache() },
            onDeepLibrarySynced = onDeepLibrarySynced,
            excludedSectionsProvider = excludedSectionsProvider,
            sessionCleanupScopeOverride = sessionCleanupScopeOverride,
            sessionCleanupServiceOverride = sessionCleanupServiceOverride,
            seerrRequestSyncService = seerrRequestSyncService,
        ) {
            emailLinker.relinkAll().onLeft { error ->
                logger.warn("Linking SSO accounts by email after the user sync failed: {}", error.message)
            }
        }
    return CoreServiceWiring(
        mediaServerHttpEngine = mediaServerHttpEngine,
        mediaServerRegistry = mediaServerRegistry,
        mediaServerStatusService = mediaServerStatusService,
        mediaServerOnboardingService = mediaServerOnboardingService,
        libraryRepository = libraryRepository,
        plexOAuthHttpClient = plexOAuthHttpClient,
        plexOAuthService = plexOAuthService,
        jellyfinQuickConnectHttpClient = jellyfinQuickConnectHttpClient,
        jellyfinQuickConnectClient = jellyfinQuickConnectClient,
        jellyfinQuickConnectService = jellyfinQuickConnectService,
        artworkCache = artworkCache,
        artworkProxyService = artworkProxyService,
        sectionAccessChecker = sectionAccessChecker,
        liveActiveSessionRepository = liveActiveSessionRepository,
        streamsAndUsersService = streamsAndUsersService,
        guardrailRuleRepository = guardrailRuleRepository,
        streamControlService = streamControlService,
        libraryQueryService = libraryQueryService,
        libraryExclusionService = libraryExclusionService,
        libraryBundleService = libraryBundleService,
        webhookBundle = webhookBundle,
        mediaDetailsService = mediaDetailsService,
        tautulliCompatService = tautulliCompatService,
        releaseCheckHttpClient = releaseCheckHttpClient,
        releaseCheckService = releaseCheckService,
        telemetryHttpClient = telemetryHttpClient,
        versionTelemetryService = versionTelemetryService,
        databaseBackupService = databaseBackupService,
        syncServices = syncServices,
    )
}

internal fun createDatabaseBackupService(
    appConfig: AppConfig,
    appVersion: String,
    databaseHandle: DatabaseHandle,
    settingsRepository: BackupSettingsRepository? = ExposedBackupSettingsRepository(databaseHandle),
    s3ConfigRepository: BackupS3ConfigRepository? = ExposedBackupS3ConfigRepository(databaseHandle),
    s3Client: S3BackupClient? = JdkHttpS3BackupClient(),
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
): DatabaseBackupService {
    val resolution = resolveBackupDir(appConfig)
    val (snapshotPort, backupDir, unsupportedReason) =
        when (resolution) {
            is BackupDirResolution.Available ->
                Triple(
                    SqliteDatabaseBackupSnapshotPort(
                        sqlitePath = resolution.sqlitePath,
                        writeGate = databaseHandle.writeGate,
                    ),
                    resolution.directory,
                    null,
                )

            is BackupDirResolution.Unsupported ->
                Triple(
                    UnsupportedDatabaseBackupSnapshotPort(
                        dialect = databaseHandle.dialect,
                        unsupportedReason = resolution.reason,
                    ),
                    null,
                    resolution.reason,
                )

            is BackupDirResolution.Unavailable ->
                Triple(
                    UnsupportedDatabaseBackupSnapshotPort(
                        dialect = databaseHandle.dialect,
                        unsupportedReason = resolution.reason,
                    ),
                    null,
                    resolution.reason,
                )
        }
    return DatabaseBackupService(
        snapshotPort = snapshotPort,
        backupDir = backupDir,
        unsupportedReason = unsupportedReason,
        appVersion = appVersion,
        backupConfig = appConfig.backup,
        settingsRepository = settingsRepository,
        s3ConfigRepository = s3ConfigRepository,
        s3Client = s3Client,
        encryptionKey = appConfig.security.encryptionKey,
        webhookEmitter = webhookEmitter,
    ).also { it.initializeOnStartup() }
}

private fun createReleaseCheckServices(
    appConfig: AppConfig,
    appVersion: String,
    stateRepository: ExposedReleaseCheckStateRepository,
): Pair<LazyCloseableHttpClient, ReleaseCheckService> {
    val httpClient = LazyCloseableHttpClient { createReleaseCheckHttpClient() }
    val service =
        ReleaseCheckService(
            currentVersion = appVersion,
            enabled = appConfig.updateCheck.enabled,
            httpClientProvider = { httpClient.client },
            stateRepository = stateRepository,
        )
    return httpClient to service
}

private fun createVersionTelemetryServices(
    appConfig: AppConfig,
    appVersion: String,
    stateRepository: ExposedTelemetryStateRepository,
): Pair<LazyCloseableHttpClient, VersionTelemetryService> {
    val isInMemoryDatabase =
        (appConfig.database as? DatabaseConfig.Sqlite)
            ?.let { DatabaseConfig.Sqlite.isInMemoryPath(it.path) } == true
    val httpClient = LazyCloseableHttpClient { createTelemetryHttpClient() }
    val service =
        VersionTelemetryService(
            currentVersion = appVersion,
            enabled = appConfig.telemetry.enabled,
            isInMemoryDatabase = isInMemoryDatabase,
            httpClientProvider = { httpClient.client },
            stateRepository = stateRepository,
        )
    if (service.isEnabled && !isInMemoryDatabase) {
        runBlocking { service.resolveInstallationId() }
    }
    return httpClient to service
}

internal fun createMediaServerManagementService(
    appConfig: AppConfig,
    wiring: CoreServiceWiring,
    mediaServerRepository: MediaServerRepository,
    metricsRuntime: MetricsRuntime?,
    authService: AuthService,
): MediaServerManagementService =
    MediaServerManagementService(
        mediaServerRegistry = wiring.mediaServerRegistry,
        mediaServerRepository = mediaServerRepository,
        mediaServerStatusService = wiring.mediaServerStatusService,
        encryptionKey = appConfig.security.encryptionKey,
        onServerDisconnected = { serverId ->
            wiring.webhookBundle.sourceRunner.onServerDisconnected(serverId)
            metricsRuntime?.service?.onServerDisconnected(serverId)
        },
        onServerRemoved = { serverId ->
            wiring.webhookBundle.sourceRunner.onServerDisconnected(serverId)
            metricsRuntime?.service?.onServerRemoved(serverId)
            wiring.webhookBundle.targetRepository.invalidateCache()
            wiring.sectionAccessChecker.invalidateCache()
            authService.invalidateAll()
        },
    )

@Suppress("LongParameterList")
private fun createMediaServerRegistry(
    appConfig: AppConfig,
    databaseHandle: DatabaseHandle,
    mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    playbackHistoryRepository: PlaybackWriteRepository,
    jellyfinQuickConnectClient: JellyfinQuickConnectClient,
    mediaServerHttpEngine: SharedMediaServerHttpEngine,
    transactionRunner: DatabaseTransactionRunner = ExposedTransactionRunner(databaseHandle),
    excludedSectionsProvider: suspend (String) -> Set<String> = { emptySet() },
    libraryRepository: LibraryRepository? = null,
    onSkippedDisabledServer: (suspend (serverId: String) -> Unit)? = null,
): MediaServerRegistry {
    val secretDecryptor = mediaServerSecretDecryptor(appConfig.security.encryptionKey)
    val plexProvider =
        PlexMediaServerProvider(
            plexTvBaseUrl = appConfig.mediaServers.plexTvBaseUrl,
            sharedHttpEngine = mediaServerHttpEngine,
        )
    val jellyfinProvider =
        JellyfinMediaServerProvider(
            revokeApiKey = { baseUrl, apiKey, deviceId ->
                jellyfinQuickConnectClient.deleteApiKey(baseUrl, apiKey, apiKey, deviceId)
            },
            defaultDeviceId = "miru",
            sharedHttpEngine = mediaServerHttpEngine,
        )
    val siloProvider =
        SiloMediaServerProvider(
            sharedHttpEngine = mediaServerHttpEngine,
        )
    val navidromeProvider =
        NavidromeMediaServerProvider(
            sharedHttpEngine = mediaServerHttpEngine,
        )
    val openSubsonicProvider =
        OpenSubsonicMediaServerProvider(
            sharedHttpEngine = mediaServerHttpEngine,
        )
    val dispatcharrProvider =
        DispatcharrMediaServerProvider(
            sharedHttpEngine = mediaServerHttpEngine,
        )
    val enabledFeatures = appConfig.enabledFeatures()
    val featurePolicy = MediaFeaturePolicy(enabledFeatures)
    val allProviders =
        listOf(
            plexProvider,
            jellyfinProvider,
            siloProvider,
            navidromeProvider,
            openSubsonicProvider,
            dispatcharrProvider,
        )
    val providers =
        allProviders
            .filter { provider -> provider.requiredFeature == null || provider.requiredFeature in enabledFeatures }
            .associateBy { it.serverType }
    val runtimeFactory =
        ServerRuntimeFactory { provider, runtimeKey, options, targetServerId, onServerIdResolved ->
            ServerInstanceRuntime(
                provider = provider,
                options = options,
                databaseHandle = databaseHandle,
                sessionConfig = appConfig.session,
                mediaServerRepository = mediaServerRepository,
                secretDecryptor = secretDecryptor,
                userRepository = userRepository,
                playbackHistoryRepository = playbackHistoryRepository,
                transactionRunner = transactionRunner,
                targetServerId = targetServerId,
                runtimeKey = runtimeKey,
                onServerIdResolved = onServerIdResolved,
                excludedSectionsProvider = excludedSectionsProvider,
                libraryRepository = libraryRepository,
                featurePolicy = featurePolicy,
            )
        }
    return MediaServerRegistry(
        mediaServerRepository = mediaServerRepository,
        providers = providers,
        mediaServersConfig = appConfig.mediaServers,
        runtimeFactory = runtimeFactory,
        enabledFeatures = enabledFeatures,
        onSkippedDisabledServer = onSkippedDisabledServer,
    )
}

@Suppress("LongParameterList")
private fun createMediaDetailsService(
    adapterResolver: ServerAdapterResolver,
    playbackHistoryRepository: HistoryReadRepository,
    libraryRepository: LibraryRepository,
    sectionAccessChecker: MediaSectionAccessChecker,
    mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    authAccountRepository: AuthAccountRepository?,
    seerrContextResolver: MediaSeerrContextResolver? = null,
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
): MediaDetailsService =
    MediaDetailsService(
        adapterResolver = adapterResolver,
        playbackHistoryRepository = playbackHistoryRepository,
        libraryRepository = libraryRepository,
        sectionAccessChecker = sectionAccessChecker,
        mediaServerRepository = mediaServerRepository,
        userRepository = userRepository,
        authAccountRepository = authAccountRepository,
        seerrContextResolver = seerrContextResolver,
        featurePolicy = featurePolicy,
    )

private fun createPlexOAuthService(
    appConfig: AppConfig,
    plexOAuthHttpClient: LazyCloseableHttpClient,
    appVersion: String,
    onboardingService: MediaServerOnboardingService,
): PlexOAuthService =
    PlexOAuthService(
        oauthClient = PlexOAuthClient({ plexOAuthHttpClient.client }, appConfig.mediaServers.plexTvBaseUrl, appVersion),
        onboarding = onboardingService,
    )

private fun createJellyfinQuickConnectService(
    appConfig: AppConfig,
    jellyfinQuickConnectClient: JellyfinQuickConnectClient,
    mediaServerRepository: MediaServerRepository,
    onboardingService: MediaServerOnboardingService,
): JellyfinQuickConnectService =
    JellyfinQuickConnectService(
        encryptionKey = appConfig.security.encryptionKey,
        quickConnectClient = jellyfinQuickConnectClient,
        mediaServerRepository = mediaServerRepository,
        onboarding = onboardingService,
    )

internal data class WebhookServicesBundle(
    val scope: CoroutineScope,
    val targetRepository: CachingWebhookTargetRepository,
    val dispatcher: WebhookDispatcher,
    val rail: WebhookRail,
    val sourceRunner: WebhookSourceRunner,
    val service: WebhookService,
)

@Suppress("LongParameterList")
private fun createWebhookServices(
    databaseHandle: DatabaseHandle,
    mediaServerRegistry: MediaServerRegistry,
    mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    playbackHistoryRepository: HistoryReadRepository,
    appConfig: AppConfig,
    appVersion: String,
    authAccountRepository: AuthAccountRepository?,
    isCacheActive: () -> Boolean = { true },
): WebhookServicesBundle {
    val targetRepository =
        CachingWebhookTargetRepository(
            delegate = ExposedWebhookTargetRepository(databaseHandle),
            isCacheActive = isCacheActive,
        )
    val deliveryRepository = ExposedWebhookDeliveryRepository(databaseHandle)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("outbound-webhooks"))
    val dispatcher =
        WebhookDispatcher(
            deliveryRepository = deliveryRepository,
            encryptionKey = appConfig.security.encryptionKey,
            appVersion = appVersion,
            scope = scope,
            httpPoster = PinnedWebhookHttpPoster(),
        )
    val defaultServerSummary: suspend () -> app.hononeko.miru.adapter.ServerSummary? = {
        mediaServerRegistry.runtimes.firstNotNullOfOrNull { it.currentServerSummary() }
    }
    val contextResolver =
        DefaultWebhookContextResolver(
            userRepository = userRepository,
            authAccountRepository = authAccountRepository,
            serverSummaryById = { sid -> mediaServerRegistry.serverSummaryById(sid) },
            defaultServerSummary = defaultServerSummary,
        )
    val rail =
        WebhookRail(
            targetProvider = RepositoryWebhookTargetProvider(targetRepository),
            contextResolver = contextResolver,
            deliverySink = dispatcher,
            scope = scope,
        )
    val sessionSource =
        SessionWebhookSource(
            rail = rail,
            watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
            deviceSeenChecker = { uid, machineId ->
                val serverId = userRepository.findById(uid).getOrNull()?.serverId
                if (serverId != null && !mediaServerRegistry.capabilitiesForServer(serverId).supportsUserIdentity) {
                    null
                } else {
                    playbackHistoryRepository.hasUserSeenDevice(uid, machineId).getOrNull()
                }
            },
            supportsUserIdentityProvider = { serverId ->
                mediaServerRegistry.capabilitiesForServer(serverId).supportsUserIdentity
            },
        )
    val healthSource = ServerHealthWebhookSource(emitter = rail)
    val realtimeSource = RealtimeConnectionWebhookSource(emitter = rail, scope = scope)
    val sourceRunner =
        WebhookSourceRunner(
            sessionEvents = mediaServerRegistry.sessionEvents,
            currentSessionsProvider = { mediaServerRegistry.currentSessions() },
            reconcileHealthSignals = mediaServerRegistry.reconcileHealth,
            sessionSource = sessionSource,
            healthSource = healthSource,
            scope = scope,
            realtimeConnectionSignals = mediaServerRegistry.realtimeConnection,
            realtimeConnectionSource = realtimeSource,
        )
    val service =
        WebhookService(
            targetRepository = targetRepository,
            deliveryRepository = deliveryRepository,
            dispatcher = dispatcher,
            encryptionKey = appConfig.security.encryptionKey,
            serverInfoProvider = { defaultServerSummary()?.toWebhookServerPayload() },
            serverInfoByIdProvider = { sid -> mediaServerRegistry.serverSummaryById(sid)?.toWebhookServerPayload() },
            mediaServerRepository = mediaServerRepository,
        )
    return WebhookServicesBundle(
        scope = scope,
        targetRepository = targetRepository,
        dispatcher = dispatcher,
        rail = rail,
        sourceRunner = sourceRunner,
        service = service,
    )
}

@Suppress("LongParameterList")
internal fun createArtworkProxyService(
    adapterResolver: ServerAdapterResolver,
    userRepository: UserRepository,
    libraryRepository: LibraryRepository,
    sectionAccessChecker: MediaSectionAccessChecker,
    authAccountRepository: AuthAccountRepository? = null,
    imageTranscoder: ImageTranscoder = NoOpImageTranscoder,
    tieredCache: TieredArtworkCache = TieredArtworkCache(),
    mediaServerRepository: MediaServerRepository? = null,
): ArtworkProxyService =
    ArtworkProxyService(
        adapterResolver = adapterResolver,
        userRepository = userRepository,
        libraryRepository = libraryRepository,
        sectionAccessChecker = sectionAccessChecker,
        authAccountRepository = authAccountRepository,
        imageTranscoder = imageTranscoder,
        tieredCache = tieredCache,
        mediaServerRepository = mediaServerRepository,
    )

internal fun createCacheInvalidator(
    bundles: List<RuntimeBundle>,
): () -> Unit = { invalidateRuntimeCaches(bundles) }

internal fun createCacheInvalidator(
    authService: AuthService,
    statsCache: StatsResultCache,
    mediaServerRepository: CachingMediaServerRepository,
    webhookTargetRepository: CachingWebhookTargetRepository,
    liveActiveSessionRepository: LiveActiveSessionRepository,
    extraInvalidators: List<() -> Unit> = emptyList(),
): () -> Unit =
    {
        authService.invalidateAll()
        statsCache.invalidate()
        mediaServerRepository.invalidateCache()
        webhookTargetRepository.invalidateCache()
        liveActiveSessionRepository.invalidateCache()
        extraInvalidators.forEach { it() }
    }

/**
 * Creates a [LeaderElectionCoordinator] whose acquire/step-down callbacks iterate uniformly over
 * [bundles] so cache invalidation and leader-gated background lifecycles stay in sync.
 */
internal fun createLeaderElectionCoordinator(
    appConfig: AppConfig,
    bundles: List<RuntimeBundle>,
    applicationProvider: () -> Application?,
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
        onBeforeBecomeLeader = {
            applicationProvider()?.resetSseStreamsIfNotStopping()
            onBeforeLeaderReady()
            invalidateAllCaches()
        },
        onLeadershipAcquired = {
            startLeaderManagedLifecycles(bundles)
        },
        onLeadershipLost = {
            applicationProvider()?.cancelSseStreams()
            invalidateAllCaches()
            val tasks = buildLeaderManagedShutdownTasks(bundles)
            val summary = stopAllWithBudget(OVERALL_SHUTDOWN_BUDGET, tasks)
            logShutdownSummary(summary, OVERALL_SHUTDOWN_BUDGET, phase = "leadership loss")
        },
    )
}

@Suppress("LongParameterList")
internal fun createLeaderElectionCoordinator(
    appConfig: AppConfig,
    wiring: CoreServiceWiring,
    tautulliImportJobManager: TautulliImportJobManager?,
    invalidateAllCaches: () -> Unit,
    applicationProvider: () -> Application?,
    leaderLockFactory: (DatabaseConfig.Postgres, Long) -> LeaderLock = { pg, key ->
        PostgresAdvisoryLeaderLock.forConfig(pg, key)
    },
    onBeforeLeaderReady: suspend () -> Unit = {},
    importJobManagers: List<ImportJobLifecycle> = emptyList(),
): LeaderElectionCoordinator? {
    if (!appConfig.leaderElection.enabled) {
        return null
    }
    val pgConfig =
        requireNotNull(appConfig.database as? DatabaseConfig.Postgres) {
            "Leader election requires DB_ENGINE=postgres"
        }
    val allImportJobManagers = (importJobManagers + listOfNotNull(tautulliImportJobManager)).distinct()
    val leaderLock = leaderLockFactory(pgConfig, appConfig.leaderElection.lockKey)
    return LeaderElectionCoordinator(
        leaderLock = leaderLock,
        retryInterval = appConfig.leaderElection.retryIntervalSeconds.seconds,
        healthCheckInterval = appConfig.leaderElection.healthCheckIntervalSeconds.seconds,
        onBeforeBecomeLeader = {
            applicationProvider()?.resetSseStreamsIfNotStopping()
            onBeforeLeaderReady()
            invalidateAllCaches()
        },
        onLeadershipAcquired = {
            startLeaderBackgroundWorkers(
                syncServices = wiring.syncServices,
                realtimes = listOf(wiring.mediaServerRegistry),
                importJobManagers = allImportJobManagers,
            )
        },
        onLeadershipLost = {
            applicationProvider()?.cancelSseStreams()
            invalidateAllCaches()
            val tasks =
                buildLeaderShutdownTasks(
                    syncServices = wiring.syncServices,
                    realtimes = listOf(wiring.mediaServerRegistry),
                    importJobManagers = allImportJobManagers,
                )
            val summary = stopAllWithBudget(OVERALL_SHUTDOWN_BUDGET, tasks)
            logShutdownSummary(summary, OVERALL_SHUTDOWN_BUDGET, phase = "leadership loss")
        },
    )
}

@Suppress("LongParameterList")
private fun createStreamsAndUsersService(
    activeSessionRepository: ActiveSessionRepository,
    userRepository: UserRepository,
    playbackHistoryRepository: HistoryReadRepository,
    mediaServerRepository: MediaServerRepository,
    mediaServerRegistry: MediaServerRegistry,
    authAccountRepository: AuthAccountRepository? = null,
    onAccountProfileChanged: (String) -> Unit = {},
    libraryRepository: LibraryRepository? = null,
    transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    identityCache: MediaUserIdentityCache? = null,
): StreamsAndUsersService =
    StreamsAndUsersService(
        activeSessionRepository = activeSessionRepository,
        userRepository = userRepository,
        playbackHistoryRepository = playbackHistoryRepository,
        liveTechnicalProvider = { mediaServerRegistry.currentLiveTechnical() },
        serverNameProvider = { mediaServerRegistry.currentDefaultServerName() },
        mediaServerRepository = mediaServerRepository,
        authAccountRepository = authAccountRepository,
        onAccountProfileChanged = onAccountProfileChanged,
        libraryRepository = libraryRepository,
        transactionRunner = transactionRunner,
        identityCache = identityCache,
        capabilitiesForServer = { srvId -> mediaServerRegistry.capabilitiesForServer(srvId) },
    )

@Suppress("LongParameterList")
private fun createStreamControlService(
    adapterResolver: ServerAdapterResolver,
    activeSessionRepository: ExposedActiveSessionRepository,
    userRepository: UserRepository,
    guardrailRuleRepository: GuardrailRuleRepository,
    databaseHandle: DatabaseHandle,
    appConfig: AppConfig,
    authAccountRepository: AuthAccountRepository?,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
): StreamControlService =
    StreamControlService(
        adapterResolver = adapterResolver,
        activeSessionRepository = activeSessionRepository,
        userRepository = userRepository,
        guardrailRuleRepository = guardrailRuleRepository,
        auditRepository = ExposedStreamTerminationAuditRepository(databaseHandle),
        guardrailsConfig = appConfig.guardrails,
        authAccountRepository = authAccountRepository,
        webhookEmitter = webhookEmitter,
    )

internal data class SyncServices(
    val libraryCollectorScope: CoroutineScope,
    val userSyncScope: CoroutineScope,
    val guardrailScope: CoroutineScope? = null,
    val streamGuardrailRunner: StreamGuardrailRunner? = null,
    val webhookScope: CoroutineScope? = null,
    val webhookDispatcher: WebhookDispatcher? = null,
    val webhookRail: WebhookRail? = null,
    val webhookSourceRunner: WebhookSourceRunner? = null,
    val sessionCleanupScope: CoroutineScope? = null,
    val sessionCleanupService: SessionCleanupService? = null,
    val scheduledJobScope: CoroutineScope? = null,
    val scheduledJobService: ScheduledJobService? = null,
    val compositeLibrarySyncTrigger: LibrarySyncTrigger,
)

@Suppress("LongParameterList", "LongMethod")
internal fun createSyncServices(
    mediaServerRegistry: MediaServerRegistry,
    libraryRepository: LibraryRepository,
    userRepository: UserRepository,
    streamControlService: StreamControlService? = null,
    webhookSourceRunner: WebhookSourceRunner? = null,
    webhookRail: WebhookRail? = null,
    webhookDispatcher: WebhookDispatcher? = null,
    webhookScope: CoroutineScope? = null,
    webhookTargetRepository: WebhookTargetRepository? = null,
    sessionRepository: AuthSessionRepository? = null,
    onExpiredSessionsCleaned: (Long) -> Unit = {},
    scheduledJobRepository: ScheduledJobRepository? = null,
    refreshWrappedPatterns: (suspend () -> Either<MiruError, String>)? = null,
    refreshPersonalHighlights: (suspend () -> Either<MiruError, String>)? = null,
    runRollupMaintenance: (suspend () -> Either<MiruError, String>)? = null,
    releaseCheckService: ReleaseCheckService? = null,
    versionTelemetryService: VersionTelemetryService? = null,
    databaseBackupService: DatabaseBackupService? = null,
    backupConfig: app.hononeko.miru.config.BackupConfig = app.hononeko.miru.config.BackupConfig(),
    onLibrarySynced: (suspend () -> Unit)? = null,
    onDeepLibrarySynced: (suspend () -> Unit)? = null,
    excludedSectionsProvider: suspend (String) -> Set<String> = { emptySet() },
    sessionCleanupScopeOverride: CoroutineScope? = null,
    sessionCleanupServiceOverride: SessionCleanupService? = null,
    seerrRequestSyncService: SeerrRequestSyncService? = null,
    afterUserSync: suspend () -> Unit = {},
): SyncServices {
    val webhookEmitter: WebhookEmitter = webhookRail ?: WebhookEmitter.Noop
    val enablePeriodicLoops = scheduledJobRepository == null
    val libraryCollectorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("library-stats-collector"))
    val userSyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("media-user-sync"))

    mediaServerRegistry.setSyncWorkerAttacher { runtime ->
        val collector =
            if (runtime.capabilities.supportsLibraries) {
                LibraryStatsCollector(
                    adapter = runtime.adapter,
                    serverIdProvider = runtime.serverIdProvider,
                    libraryRepository = libraryRepository,
                    scope = libraryCollectorScope,
                    webhookEmitter = webhookEmitter,
                    enablePeriodicLoop = enablePeriodicLoops,
                    onLibrarySynced = onLibrarySynced,
                    onDeepSyncCompleted = onDeepLibrarySynced,
                    excludedSectionsProvider = excludedSectionsProvider,
                    featurePolicy = mediaServerRegistry.featurePolicy,
                )
            } else {
                null
            }
        val userSync =
            if (runtime.capabilities.supportsUserRoster) {
                MediaUserSyncService(
                    adapter = runtime.adapter,
                    serverIdProvider = runtime.serverIdProvider,
                    userRepository = userRepository,
                    scope = userSyncScope,
                    onUsersSynced = afterUserSync,
                    webhookEmitter = webhookEmitter,
                    enablePeriodicLoop = enablePeriodicLoops,
                )
            } else {
                null
            }
        runtime.attachSyncWorkers(libraryStatsCollector = collector, userSyncService = userSync)
    }

    val guardrailScope =
        streamControlService?.let {
            CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("stream-guardrail-runner"))
        }
    val streamGuardrailRunner =
        if (streamControlService != null && guardrailScope != null) {
            StreamGuardrailRunner(
                sessionEvents = mediaServerRegistry.sessionEvents,
                currentSessionsProvider = { mediaServerRegistry.currentSessions() },
                streamControlService = streamControlService,
                scope = guardrailScope,
            )
        } else {
            null
        }
    val sessionCleanupScope =
        sessionCleanupScopeOverride
            ?: sessionRepository?.let {
                CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("auth-session-cleanup"))
            }
    val sessionCleanupService =
        sessionCleanupServiceOverride
            ?: if (sessionRepository != null && sessionCleanupScope != null) {
                SessionCleanupService(
                    sessionRepository = sessionRepository,
                    scope = sessionCleanupScope,
                    onExpiredCleaned = onExpiredSessionsCleaned,
                    enablePeriodicLoop = enablePeriodicLoops,
                )
            } else {
                null
            }
    val scheduledJobScope =
        scheduledJobRepository?.let {
            CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("scheduled-jobs"))
        }
    val scheduledJobService =
        if (scheduledJobRepository != null && scheduledJobScope != null) {
            ScheduledJobService(
                repository = scheduledJobRepository,
                definitions =
                    createBuiltInScheduledJobDefinitions(
                        sessionCleanupService = sessionCleanupService,
                        mediaServerRegistry = mediaServerRegistry,
                        refreshWrappedPatterns = refreshWrappedPatterns,
                        refreshPersonalHighlights = refreshPersonalHighlights,
                        runRollupMaintenance = runRollupMaintenance,
                        releaseCheckService = releaseCheckService,
                        versionTelemetryService = versionTelemetryService,
                        databaseBackupService = databaseBackupService,
                        backupConfig = backupConfig,
                        libraryRepository = libraryRepository,
                        webhookTargetRepository = webhookTargetRepository,
                        webhookEmitter = webhookEmitter,
                        seerrRequestSyncService = seerrRequestSyncService,
                    ),
                scope = scheduledJobScope,
            )
        } else {
            null
        }

    return SyncServices(
        libraryCollectorScope = libraryCollectorScope,
        userSyncScope = userSyncScope,
        guardrailScope = guardrailScope,
        streamGuardrailRunner = streamGuardrailRunner,
        webhookScope = webhookScope,
        webhookDispatcher = webhookDispatcher,
        webhookRail = webhookRail,
        webhookSourceRunner = webhookSourceRunner,
        sessionCleanupScope = sessionCleanupScope,
        sessionCleanupService = sessionCleanupService,
        scheduledJobScope = scheduledJobScope,
        scheduledJobService = scheduledJobService,
        compositeLibrarySyncTrigger = mediaServerRegistry,
    )
}

internal data class MetricsRuntime(
    val scope: CoroutineScope,
    val service: MiruMetricsService,
    val dedicatedServer: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null,
)

@Suppress("LongParameterList")
internal fun createMetricsRuntime(
    appConfig: AppConfig,
    libraryRepository: LibraryRepository,
    mediaServerRepository: MediaServerRepository,
    mediaServerRegistry: MediaServerRegistry,
    librarySyncEvents: Flow<LibrarySyncSummary> = mediaServerRegistry.librarySyncEvents(),
    artworkCacheStatsProvider: ((ArtworkCacheTier) -> ArtworkCacheTierStats)? = null,
): MetricsRuntime? {
    if (!appConfig.metrics.enabled) return null
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("miru-metrics"))
    val service =
        MiruMetricsService(
            sessionEvents = mediaServerRegistry.sessionEvents,
            activeSessionsProvider = { mediaServerRegistry.currentSessions() },
            librarySectionsProvider = {
                libraryRepository.findAllSections().map { sections ->
                    sections.filter { mediaServerRegistry.featurePolicy.isLibrarySectionTypeAllowed(it.sectionType) }
                }
            },
            librarySyncEvents = librarySyncEvents,
            serverNameByIdProvider = { serverId ->
                mediaServerRepository.findById(serverId).getOrNull()?.name
            },
            activeWebsocketServerLabelProvider = {
                mediaServerRegistry.currentDefaultServerName()
            },
            allServerNamesProvider = {
                mediaServerRepository
                    .findAll()
                    .getOrNull()
                    .orEmpty()
                    .associate { it.id to it.name }
            },
            websocketStateEvents = mediaServerRegistry.websocketStateChanges,
            websocketReconnectEvents = mediaServerRegistry.websocketReconnected,
            currentWebsocketStatesProvider = { mediaServerRegistry.currentWebsocketStates() },
            artworkCacheStatsProvider = artworkCacheStatsProvider,
            scope = scope,
        )
    val dedicatedServer =
        if (appConfig.metrics.port != appConfig.server.port) {
            createDedicatedMetricsServer(
                host = appConfig.metrics.host,
                port = appConfig.metrics.port,
                metricsService = service,
            )
        } else {
            null
        }
    return MetricsRuntime(scope = scope, service = service, dedicatedServer = dedicatedServer)
}

private fun loadStartupConfig(): AppConfig {
    val hoconConfig = ConfigSource.fromClasspathResource("application.conf")
    val appConfig =
        AppConfigLoader
            .load(env = System.getenv(), hocon = hoconConfig)
            .fold(
                ifLeft = { error ->
                    logger.error("Startup configuration failed: {}", error.message)
                    error.fieldErrors.forEach { (field, detail) ->
                        logger.error("  - {}: {}", field, detail)
                    }
                    exitProcess(1)
                },
                ifRight = { it },
            )
    logger.info(
        "Starting Miru on {}:{} (db={}, auth={})",
        appConfig.server.host,
        appConfig.server.port,
        appConfig.database::class.simpleName,
        appConfig.auth.mode,
    )
    return appConfig
}

private fun initDatabase(appConfig: AppConfig): DatabaseHandle =
    DatabaseFactory
        .createAndMigrate(appConfig.database)
        .fold(
            ifLeft = { error ->
                logger.error("Database initialization failed: {}", error.message)
                exitProcess(1)
            },
            ifRight = { it },
        )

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

@Suppress("LongParameterList")
fun Application.miruModule(
    config: AppConfig,
    readinessChecks: List<NamedReadinessCheck> = emptyList(),
    appVersion: String = resolveAppVersion(),
    realtime: RealtimeLifecycle? = null,
    authRuntime: AuthRuntime? = null,
    authService: AuthService? = authRuntime?.authService,
    oidcAuthService: OidcAuthService? = authRuntime?.oidcAuthService,
    artworkProxyService: ArtworkProxyService? = null,
    streamsAndUsersService: StreamsAndUsersService? = null,
    streamControlService: StreamControlService? = null,
    webhookService: WebhookService? = null,
    sessionEvents: SharedFlow<SessionEvent>? = null,
    sseKeepaliveInterval: Duration = DEFAULT_SSE_KEEPALIVE_INTERVAL,
    analyticsServices: AnalyticsServices? = null,
    libraryQueryService: LibraryQueryService? = null,
    librarySyncTrigger: LibrarySyncTrigger? = null,
    mediaDetailsService: MediaDetailsService? = null,
    tautulliImporterService: TautulliImporterService? = null,
    tautulliImportJobManager: TautulliImportJobManager? = null,
    tracearrImportJobManager: TracearrImportJobManager? = null,
    serverHistoryImportJobManager: MediaServerHistoryImportJobManager? = null,
    duplicateReconciliationJobManager: DuplicateReconciliationJobManager? = null,
    importRuntime: AdminImportRuntime? = null,
    tautulliCompatService: TautulliCompatService? = null,
    plexOAuthService: PlexOAuthService? = null,
    jellyfinQuickConnectService: JellyfinQuickConnectService? = null,
    authRateLimiter: AuthRateLimiter = AuthRateLimiter(config.auth.rateLimit),
    metricsService: MiruMetricsService? = null,
    mediaServerRegistry: MediaServerRegistry? = null,
    mediaServerStatusService: MediaServerStatusService? = null,
    mediaServerManagementService: MediaServerManagementService? = null,
    mediaServerOnboardingService: MediaServerOnboardingService? = null,
    libraryExclusionService: LibraryExclusionService? = null,
    libraryBundleService: LibraryBundleService? = null,
    syncServerUsers: (suspend (serverId: String) -> Unit)? = null,
    tautulliMaxUploadBytes: Long = MAX_TAUTULLI_UPLOAD_BYTES,
    tautulliTempDir: Path? = null,
    jsonMaxBodyBytes: Long = DEFAULT_JSON_BODY_LIMIT_BYTES,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    releaseCheckService: ReleaseCheckService? = null,
    scheduledJobService: ScheduledJobService? = null,
    databaseBackupService: DatabaseBackupService? = null,
    seerrIntegrationService: SeerrIntegrationService? = null,
    zombieRequestService: ZombieRequestService? = null,
    requestFunnelService: RequestFunnelService? = null,
    integrationProbeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
) {
    val effectiveImportRuntime =
        resolveEffectiveImportRuntime(
            config = config,
            importRuntime = importRuntime,
            tautulliImporterService = tautulliImporterService,
            tautulliImportJobManager = tautulliImportJobManager,
            tracearrImportJobManager = tracearrImportJobManager,
            serverHistoryImportJobManager = serverHistoryImportJobManager,
            duplicateReconciliationJobManager = duplicateReconciliationJobManager,
        )
    ensureSseShutdownJob()
    if (realtime != null) {
        val shutdownState = lifecycleShutdownState()
        shutdownState.registerRealtime(realtime)
        monitor.subscribe(ApplicationStarted) {
            if (!shutdownState.deferRealtimeStartToLeader.get() && shutdownState.markStartedIfNew(realtime)) {
                logger.info("Starting real-time media server pipeline")
                realtime.start()
            }
        }
        monitor.subscribe(ApplicationStopping) {
            if (!shutdownState.hasUnifiedHandler.get()) {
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
    installRequestBodyLimit(jsonMaxBodyBytes = jsonMaxBodyBytes, tautulliMaxUploadBytes = tautulliMaxUploadBytes)
    installDefaultStatusPages(jsonMaxBodyBytes = jsonMaxBodyBytes, tautulliMaxUploadBytes = tautulliMaxUploadBytes)

    val readinessService = ReadinessService(readinessChecks)
    if (authRuntime != null) {
        authRuntime.installAuth(this)
    } else if (authService != null) {
        installMiruAuth(authService = authService, authConfig = config.auth, enabledFeatures = config.enabledFeatures())
    }

    routing {
        healthRoutes(readinessService = readinessService, appVersion = appVersion)
        openApiRoutes()
        if (authService != null) {
            registerAuthenticatedRoutes(
                config = config,
                appVersion = appVersion,
                authService = authService,
                oidcAuthService = oidcAuthService,
                artworkProxyService = artworkProxyService,
                streamsAndUsersService = streamsAndUsersService,
                streamControlService = streamControlService,
                webhookService = webhookService,
                sessionEvents = sessionEvents,
                sseKeepaliveInterval = sseKeepaliveInterval,
                analyticsServices = analyticsServices,
                libraryQueryService = libraryQueryService,
                librarySyncTrigger = librarySyncTrigger,
                mediaDetailsService = mediaDetailsService,
                importRuntime = effectiveImportRuntime,
                tautulliCompatService = tautulliCompatService,
                plexOAuthService = plexOAuthService,
                jellyfinQuickConnectService = jellyfinQuickConnectService,
                authRateLimiter = authRateLimiter,
                mediaServerRegistry = mediaServerRegistry,
                mediaServerStatusService = mediaServerStatusService,
                mediaServerManagementService = mediaServerManagementService,
                mediaServerOnboardingService = mediaServerOnboardingService,
                libraryExclusionService = libraryExclusionService,
                libraryBundleService = libraryBundleService,
                syncServerUsers = syncServerUsers,
                tautulliMaxUploadBytes = tautulliMaxUploadBytes,
                tautulliTempDir = tautulliTempDir,
                leadershipState = leadershipState,
                webhookEmitter = webhookEmitter,
                releaseCheckService = releaseCheckService,
                scheduledJobService = scheduledJobService,
                databaseBackupService = databaseBackupService,
                seerrIntegrationService = seerrIntegrationService,
                zombieRequestService = zombieRequestService,
                requestFunnelService = requestFunnelService,
                integrationProbeRateLimiter = integrationProbeRateLimiter,
            )
        }
        if (metricsService != null && config.metrics.enabled && config.metrics.port == config.server.port) {
            metricsRoutes(metricsService)
        }
        staticWebRoutes(config.server.staticWebDir)
    }
    verifyApiRouteAuthPolicies(this)
    verifyApiRouteLeadershipPolicies(this)
}

@Suppress("LongMethod", "LongParameterList")
private fun io.ktor.server.routing.Routing.registerAuthenticatedRoutes(
    config: AppConfig,
    appVersion: String,
    authService: AuthService,
    oidcAuthService: OidcAuthService?,
    artworkProxyService: ArtworkProxyService?,
    streamsAndUsersService: StreamsAndUsersService?,
    streamControlService: StreamControlService?,
    webhookService: WebhookService?,
    sessionEvents: SharedFlow<SessionEvent>?,
    sseKeepaliveInterval: Duration,
    analyticsServices: AnalyticsServices?,
    libraryQueryService: LibraryQueryService?,
    librarySyncTrigger: LibrarySyncTrigger?,
    mediaDetailsService: MediaDetailsService?,
    importRuntime: AdminImportRuntime,
    tautulliCompatService: TautulliCompatService?,
    plexOAuthService: PlexOAuthService?,
    jellyfinQuickConnectService: JellyfinQuickConnectService?,
    authRateLimiter: AuthRateLimiter,
    mediaServerRegistry: MediaServerRegistry?,
    mediaServerStatusService: MediaServerStatusService?,
    mediaServerManagementService: MediaServerManagementService?,
    mediaServerOnboardingService: MediaServerOnboardingService?,
    libraryExclusionService: LibraryExclusionService? = null,
    libraryBundleService: LibraryBundleService? = null,
    syncServerUsers: (suspend (serverId: String) -> Unit)?,
    tautulliMaxUploadBytes: Long,
    tautulliTempDir: Path?,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    releaseCheckService: ReleaseCheckService? = null,
    scheduledJobService: ScheduledJobService? = null,
    databaseBackupService: DatabaseBackupService? = null,
    seerrIntegrationService: SeerrIntegrationService? = null,
    zombieRequestService: ZombieRequestService? = null,
    requestFunnelService: RequestFunnelService? = null,
    integrationProbeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
) {
    authRoutes(
        authService = authService,
        cookieSecureMode = config.auth.cookieSecure,
        authRateLimiter = authRateLimiter,
        trustProxyHeaders = config.server.trustProxyHeaders,
        oidcAuthService = oidcAuthService,
        profileImport = ProfileImportSources(artworkProxyService = artworkProxyService, syncServerUsers = syncServerUsers ?: {}),
        webhookEmitter = webhookEmitter,
        leadershipState = leadershipState,
        appVersion = appVersion,
    )
    if (plexOAuthService != null) {
        plexOAuthRoutes(
            plexOAuthService = plexOAuthService,
            leadershipState = leadershipState,
        )
    }
    if (jellyfinQuickConnectService != null) {
        jellyfinQuickConnectRoutes(
            jellyfinQuickConnectService = jellyfinQuickConnectService,
            leadershipState = leadershipState,
        )
    }
    if (mediaServerStatusService != null) {
        serverRoutes(
            mediaServerStatusService = mediaServerStatusService,
            mediaServerManagementService = mediaServerManagementService,
            mediaServerOnboardingService = mediaServerOnboardingService,
            libraryExclusionService = libraryExclusionService,
            leadershipState = leadershipState,
        )
    }
    if (artworkProxyService != null) {
        artworkRoutes(artworkProxyService = artworkProxyService)
    }
    if (mediaDetailsService != null) {
        mediaDetailsRoutes(mediaDetailsService = mediaDetailsService)
    }
    if (streamsAndUsersService != null) {
        streamsAndUsersRoutes(
            streamsAndUsersService = streamsAndUsersService,
            sessionEvents = sessionEvents,
            keepaliveInterval = sseKeepaliveInterval,
            leadershipState = leadershipState,
            mediaServerRegistry = mediaServerRegistry,
            mediaServerStatusService = mediaServerStatusService,
        )
    }
    if (streamControlService != null) {
        streamControlRoutes(
            streamControlService = streamControlService,
            leadershipState = leadershipState,
        )
    }
    if (webhookService != null) {
        webhookRoutes(
            webhookService = webhookService,
            leadershipState = leadershipState,
        )
    }
    if (analyticsServices != null) {
        historyStatsRoutes(analyticsServices = analyticsServices)
    }
    if (libraryQueryService != null) {
        libraryRoutes(
            libraryQueryService = libraryQueryService,
            librarySyncTrigger = librarySyncTrigger,
            leadershipState = leadershipState,
        )
    }
    if (libraryBundleService != null) {
        libraryBundleRoutes(
            libraryBundleService = libraryBundleService,
            leadershipState = leadershipState,
        )
    }
    if (importRuntime.hasAnyRoutes) {
        adminImportRoutes(
            tautulliImporterService = importRuntime.tautulliImporterService,
            watchedThresholdPercent = config.session.watchedThresholdPercent,
            maxUploadBytes = tautulliMaxUploadBytes,
            tautulliImportJobManager = importRuntime.tautulliImportJobManager,
            tracearrImportJobManager = importRuntime.tracearrImportJobManager,
            serverHistoryImportJobManager = importRuntime.serverHistoryImportJobManager,
            duplicateReconciliationJobManager = importRuntime.duplicateReconciliationJobManager,
            importCoordinator = importRuntime.importOperationCoordinator,
            leadershipState = leadershipState,
            tempDir = tautulliTempDir,
        )
    }
    if (tautulliCompatService != null && config.tautulliCompat.enabled) {
        tautulliCompatRoutes(
            tautulliCompatService = tautulliCompatService,
            watchedThresholdPercent = config.session.watchedThresholdPercent,
            appVersion = appVersion,
        )
    }
    systemCapabilitiesRoutes(enabledFeatures = config.enabledFeatures())
    if (releaseCheckService != null) {
        systemUpdateRoutes(releaseCheckService = releaseCheckService)
    }
    if (scheduledJobService != null) {
        scheduledJobRoutes(
            scheduledJobService = scheduledJobService,
            leadershipState = leadershipState,
        )
    }
    if (databaseBackupService != null) {
        backupRoutes(
            backupService = databaseBackupService,
            scheduledJobService = scheduledJobService,
            leadershipState = leadershipState,
        )
    }
    externalIntegrationRoutes(
        seerrIntegrationService = seerrIntegrationService,
        zombieRequestService = zombieRequestService,
        requestFunnelService = requestFunnelService,
        probeRateLimiter = integrationProbeRateLimiter,
        leadershipState = leadershipState,
    )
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
            path != "/api/v1/streams/events" &&
                !(path.startsWith("/api/v1/admin/backups/") && path.endsWith("/download")) &&
                !response.headers.contains(HttpHeaders.ContentEncoding)
        }
    }
}

private fun Application.installConfiguredCors(allowedOrigins: List<String>) {
    if (allowedOrigins.isEmpty()) return
    val parsedOrigins =
        allowedOrigins.map { raw ->
            requireNotNull(app.hononeko.miru.config.CorsOrigin.parse(raw)) {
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

private fun Application.installDefaultStatusPages(
    jsonMaxBodyBytes: Long,
    tautulliMaxUploadBytes: Long,
) {
    install(StatusPages) {
        exception<PayloadTooLargeException> { call, _ ->
            call.respondError(payloadTooLargeErrorForCall(call, jsonMaxBodyBytes, tautulliMaxUploadBytes))
        }
        exception<BadRequestException> { call, cause ->
            val error =
                if (findPayloadTooLargeCause(cause) != null) {
                    payloadTooLargeErrorForCall(call, jsonMaxBodyBytes, tautulliMaxUploadBytes)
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

internal class LazyCloseableHttpClient(
    private val factory: () -> io.ktor.client.HttpClient,
) : AutoCloseable {
    private val lock = Any()

    @Volatile
    private var instance: io.ktor.client.HttpClient? = null

    val isInitialized: Boolean
        get() = instance != null

    val client: io.ktor.client.HttpClient
        get() =
            instance ?: synchronized(lock) {
                instance ?: factory().also { instance = it }
            }

    override fun close() {
        val current = synchronized(lock) { instance.also { instance = null } }
        current?.close()
    }
}

internal fun resolveAppVersion(): String =
    resolveAppVersion(
        systemPropertyVersion = System.getProperty("miru.version"),
        buildVersion = System.getenv("MIRU_BUILD_VERSION"),
        envVersion = System.getenv("MIRU_VERSION"),
        manifestVersion = object {}::class.java.`package`?.implementationVersion,
    )

internal fun resolveAppVersion(
    envVersion: String?,
    manifestVersion: String?,
    buildVersion: String? = null,
    systemPropertyVersion: String? = null,
): String =
    systemPropertyVersion?.trim()?.takeIf { it.isNotEmpty() }
        ?: buildVersion?.trim()?.takeIf { it.isNotEmpty() }
        ?: envVersion?.trim()?.takeIf { it.isNotEmpty() }
        ?: manifestVersion?.trim()?.takeIf { it.isNotEmpty() }
        ?: "dev"
