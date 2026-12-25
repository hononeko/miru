package app.hononeko.miru

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectClient
import app.hononeko.miru.adapter.jellyfin.createJellyfinHttpClient
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.adapter.providers.createBuiltInMediaServerProviders
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.runtime.ServerRuntimeFactory
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
import app.hononeko.miru.analytics.http.historyStatsRoutes
import app.hononeko.miru.analytics.service.LibraryQueryService
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.artwork.ArtworkCacheTierStats
import app.hononeko.miru.artwork.ImageTranscodeMetricsListener
import app.hononeko.miru.artwork.ImageTranscoder
import app.hononeko.miru.artwork.NoOpImageTranscoder
import app.hononeko.miru.artwork.runtime.ArtworkProxyService
import app.hononeko.miru.artwork.runtime.NativeImageTranscoder
import app.hononeko.miru.artwork.runtime.TieredArtworkCache
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.mediaServerSecretDecryptor
import app.hononeko.miru.auth.oidc.OidcAuthService
import app.hononeko.miru.auth.service.AuthRateLimiter
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.EmailMediaUserLinker
import app.hononeko.miru.auth.service.ProfileImportSources
import app.hononeko.miru.auth.service.SessionCleanupService
import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.backup.S3BackupClient
import app.hononeko.miru.backup.UnsupportedDatabaseBackupSnapshotPort
import app.hononeko.miru.backup.client.JdkHttpS3BackupClient
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.config.BackupConfig
import app.hononeko.miru.config.BackupDirResolution
import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.config.CorsOrigin
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.resolveBackupDir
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
import app.hononeko.miru.http.createDedicatedMetricsServer
import app.hononeko.miru.http.externalIntegrationRoutes
import app.hononeko.miru.http.findPayloadTooLargeCause
import app.hononeko.miru.http.healthRoutes
import app.hononeko.miru.http.installCsrfGuard
import app.hononeko.miru.http.installRequestBodyLimit
import app.hononeko.miru.http.installRequestLogging
import app.hononeko.miru.http.installSecurityHeaders
import app.hononeko.miru.http.installSseShutdownController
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
import app.hononeko.miru.importer.tracearr.TracearrImportJobManager
import app.hononeko.miru.leadership.LeaderElectionCoordinator
import app.hononeko.miru.leadership.LeaderLock
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.leadership.MutableLeadershipState
import app.hononeko.miru.library.LibraryStatsCollector
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.metrics.MiruMetricsService
import app.hononeko.miru.metrics.MiruMetricsTelemetry
import app.hononeko.miru.oidc.client.OidcClient
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.DatabaseReadinessCheck
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.SqliteDatabaseBackupSnapshotPort
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedBackupS3ConfigRepository
import app.hononeko.miru.persistence.exposed.ExposedBackupSettingsRepository
import app.hononeko.miru.persistence.exposed.ExposedGuardrailRuleRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryBundleRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedReleaseCheckStateRepository
import app.hononeko.miru.persistence.exposed.ExposedScheduledJobRepository
import app.hononeko.miru.persistence.exposed.ExposedStreamTerminationAuditRepository
import app.hononeko.miru.persistence.exposed.ExposedTelemetryStateRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookDeliveryRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookTargetRepository
import app.hononeko.miru.persistence.leadership.PostgresAdvisoryLeaderLock
import app.hononeko.miru.persistence.port.DatabaseTelemetryListener
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import app.hononeko.miru.persistence.repository.BackupS3ConfigRepository
import app.hononeko.miru.persistence.repository.BackupSettingsRepository
import app.hononeko.miru.persistence.repository.CachingGuardrailRuleRepository
import app.hononeko.miru.persistence.repository.CachingLibraryBundleRepository
import app.hononeko.miru.persistence.repository.CachingLibraryExclusionRepository
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.repository.CachingWebhookTargetRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryBundleRepository
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ScheduledJobRepository
import app.hononeko.miru.persistence.repository.StreamTerminationAuditRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.WebhookDeliveryRepository
import app.hononeko.miru.persistence.repository.WebhookTargetRepository
import app.hononeko.miru.runtime.AnalyticsRuntime
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.AuthRuntime
import app.hononeko.miru.runtime.CoreRuntime
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.ImportRuntime
import app.hononeko.miru.runtime.IntegrationRouteDeps
import app.hononeko.miru.runtime.IntegrationRuntime
import app.hononeko.miru.runtime.MediaRouteDeps
import app.hononeko.miru.runtime.OperationsRouteDeps
import app.hononeko.miru.runtime.PersistenceRuntime
import app.hononeko.miru.runtime.PrebuiltCoreComponents
import app.hononeko.miru.runtime.RuntimeBundle
import app.hononeko.miru.runtime.ServerInstanceRuntime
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
import app.hononeko.miru.runtime.invalidateRuntimeCaches
import app.hononeko.miru.runtime.resolveEffectiveImportRuntime
import app.hononeko.miru.runtime.startLeaderManagedLifecycles
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.scheduler.ScheduledJobService
import app.hononeko.miru.scheduler.builtin.createBuiltInScheduledJobDefinitions
import app.hononeko.miru.scheduler.builtin.runStatsRollupMaintenance
import app.hononeko.miru.service.DatabaseBackupService
import app.hononeko.miru.service.JellyfinQuickConnectService
import app.hononeko.miru.service.LibraryBundleService
import app.hononeko.miru.service.LibraryExclusionService
import app.hononeko.miru.service.LibrarySyncTrigger
import app.hononeko.miru.service.MediaDetailsService
import app.hononeko.miru.service.MediaSectionAccessChecker
import app.hononeko.miru.service.MediaSeerrContextResolver
import app.hononeko.miru.service.MediaServerManagementService
import app.hononeko.miru.service.MediaServerOnboardingService
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.service.MediaUserIdentityCache
import app.hononeko.miru.service.MediaUserSyncService
import app.hononeko.miru.service.PlexOAuthService
import app.hononeko.miru.service.ReleaseCheckService
import app.hononeko.miru.service.SeerrRequestSyncService
import app.hononeko.miru.service.StreamControlService
import app.hononeko.miru.service.StreamGuardrailRunner
import app.hononeko.miru.service.TautulliCompatService
import app.hononeko.miru.service.VersionTelemetryService
import app.hononeko.miru.service.WebhookService
import app.hononeko.miru.service.http.ReleaseCheckService
import app.hononeko.miru.service.http.VersionTelemetryService
import app.hononeko.miru.service.http.createReleaseCheckHttpClient
import app.hononeko.miru.service.http.createTelemetryHttpClient
import app.hononeko.miru.session.LiveActiveSessionRepository
import app.hononeko.miru.webhook.DefaultWebhookContextResolver
import app.hononeko.miru.webhook.RealtimeConnectionWebhookSource
import app.hononeko.miru.webhook.RepositoryWebhookTargetProvider
import app.hononeko.miru.webhook.ServerHealthWebhookSource
import app.hononeko.miru.webhook.SessionWebhookSource
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookRail
import app.hononeko.miru.webhook.WebhookSourceRunner
import app.hononeko.miru.webhook.delivery.PinnedWebhookHttpPoster
import app.hononeko.miru.webhook.delivery.WebhookDispatcher
import app.hononeko.miru.webhook.toWebhookServerPayload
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
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.slf4j.bridge.SLF4JBridgeHandler
import kotlin.system.exitProcess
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

    runServer().onLeft {
        exitProcess(1)
    }
}

internal data class CoreServiceWiring(
    val adminProbeRateLimiter: AdminProbeRateLimiter,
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
            ).onLeft {
                databaseHandle.close()
            }.bind()
        try {
            runtime.metricsRuntime?.dedicatedServer?.let { dedicatedMetricsServer ->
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
        runBlocking {
            warnIfLegacyMusicDataPresent(
                libraryRepository = persistenceRuntime.libraryRepository,
                historyReadRepository = persistenceRuntime.historyReadRepository,
            )
        }
    }
}

/**
 * Composes all 6 domain runtime bundles in strict acyclic order with constructor-injected
 * leadership, SSE shutdown, and telemetry dependencies (zero `AtomicReference` back-pointers
 * and zero post-construction listener setters).
 */
@Suppress("LongMethod")
internal fun createServerRuntime(
    appConfig: AppConfig,
    appVersion: String,
    databaseHandle: DatabaseHandle,
    leaderLockFactory: (DatabaseConfig.Postgres, Long) -> LeaderLock = { pg, key ->
        PostgresAdvisoryLeaderLock.forConfig(pg, key)
    },
    metricsTelemetry: MiruMetricsTelemetry? = if (appConfig.metrics.enabled) MiruMetricsTelemetry() else null,
): Either<MiruError, ServerRuntime> =
    either {
        val leadershipState = MutableLeadershipState(initialLeader = !appConfig.leaderElection.enabled)
        val isLeader: () -> Boolean = { leadershipState.isLeader }
        val singleReplicaCacheActive: () -> Boolean = { !appConfig.leaderElection.enabled && isLeader() }
        val sseShutdownController = SseShutdownController()

        val statsCache =
            createAnalyticsStatsCache(
                appConfig = appConfig,
                isCacheActive = isLeader,
                metricsTelemetry = metricsTelemetry,
            )
        val persistenceRuntime =
            createPersistenceRuntime(
                databaseHandle = databaseHandle,
                statsCache = statsCache,
                isLeader = isLeader,
                singleReplicaCacheActive = singleReplicaCacheActive,
                reconcileOnLeaderTakeover = appConfig.leaderElection.enabled,
            )
        runStartupPersistenceChecks(appConfig, persistenceRuntime)

        val adminProbeRateLimiter = AdminProbeRateLimiter()
        val mediaServerHttpEngine = SharedMediaServerHttpEngine()
        val mediaInfra =
            createMediaServerInfrastructure(
                appConfig = appConfig,
                appVersion = appVersion,
                persistenceRuntime = persistenceRuntime,
                mediaServerHttpEngine = mediaServerHttpEngine,
                isCacheActive = isLeader,
            )
        val analyticsRuntime =
            createAnalyticsRuntime(
                appConfig = appConfig,
                persistenceRuntime = persistenceRuntime,
                statsCache = statsCache,
                adapterResolver = mediaInfra.mediaServerRegistry,
            )
        val integrationRuntime =
            createIntegrationRuntime(
                appConfig = appConfig,
                persistenceRuntime = persistenceRuntime,
                mediaServerHttpEngine = mediaServerHttpEngine,
                probeRateLimiter = adminProbeRateLimiter,
                statsCache = statsCache,
                sectionAccessChecker = mediaInfra.sectionAccessChecker,
                onCacheInvalidated = { statsCache.invalidateAll() },
            )
        val imageTranscoder =
            NativeImageTranscoder.tryLoad(
                configuredPath = appConfig.artworkCache.imageLibPath,
                metricsListener = metricsTelemetry?.imageTranscodeMetricsListener() ?: ImageTranscodeMetricsListener.NO_OP,
            )
        val artworkCache =
            TieredArtworkCache.fromConfig(
                appConfig = appConfig,
                metricsListener = metricsTelemetry?.artworkCacheMetricsListener(),
            )
        val artworkProxyService =
            createArtworkProxyService(
                adapterResolver = mediaInfra.mediaServerRegistry,
                userRepository = persistenceRuntime.userRepository,
                libraryRepository = persistenceRuntime.libraryRepository,
                sectionAccessChecker = mediaInfra.sectionAccessChecker,
                authAccountRepository = persistenceRuntime.accountRepository,
                imageTranscoder = imageTranscoder,
                tieredCache = artworkCache,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
            )
        val webhookBundle =
            createWebhookServices(
                targetRepository = persistenceRuntime.webhookTargetRepository,
                deliveryRepository = persistenceRuntime.webhookDeliveryRepository,
                mediaServerRegistry = mediaInfra.mediaServerRegistry,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                userRepository = persistenceRuntime.userRepository,
                playbackHistoryRepository = persistenceRuntime.historyReadRepository,
                appConfig = appConfig,
                appVersion = appVersion,
                authAccountRepository = persistenceRuntime.accountRepository,
                probeRateLimiter = adminProbeRateLimiter,
            )
        val userSyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("media-user-sync"))
        val authRuntime =
            createAuthRuntime(
                appConfig = appConfig,
                persistenceRuntime = persistenceRuntime,
                principalCacheActive = singleReplicaCacheActive,
                adapterResolver = mediaInfra.mediaServerRegistry,
                artworkProxyService = artworkProxyService,
                profileImportScope = userSyncScope,
                webhookEmitter = webhookBundle.rail,
                adminProbeRateLimiter = adminProbeRateLimiter,
            ).onLeft {
                userSyncScope.cancel()
                webhookBundle.scope.cancel()
                artworkProxyService.close()
                artworkCache.close()
                mediaInfra.jellyfinQuickConnectHttpClient.close()
                mediaServerHttpEngine.close()
                cleanupOnStartupFailure(bundles = listOf(analyticsRuntime, integrationRuntime, persistenceRuntime))
            }.bind()

        val coreRuntime =
            createCoreRuntime(
                appConfig = appConfig,
                appVersion = appVersion,
                persistenceRuntime = persistenceRuntime,
                authRuntime = authRuntime,
                analyticsRuntime = analyticsRuntime,
                isLeader = isLeader,
                mediaServerHttpEngine = mediaServerHttpEngine,
                seerrRequestSyncService = integrationRuntime.seerrRequestSyncService,
                mediaSeerrContextResolver = integrationRuntime.mediaSeerrContextResolver,
                extraScheduledJobs = integrationRuntime.scheduledJobs,
                prebuilt =
                    PrebuiltCoreComponents(
                        mediaInfrastructure = mediaInfra,
                        artworkCache = artworkCache,
                        artworkProxyService = artworkProxyService,
                        webhookBundle = webhookBundle,
                        userSyncScope = userSyncScope,
                        metricsTelemetry = metricsTelemetry,
                    ),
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
        val leaderElectionCoordinator =
            createLeaderElectionCoordinator(
                appConfig = appConfig,
                bundles = bundles,
                leadershipState = leadershipState,
                sseShutdownController = sseShutdownController,
                leaderLockFactory = leaderLockFactory,
            )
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
    miruModule(
        config = appConfig,
        serverOptions =
            HttpServerOptions(
                readinessChecks = readinessChecks,
                appVersion = appVersion,
                realtime = coreRuntime.mediaServerRegistry,
                sseKeepaliveInterval = DEFAULT_SSE_KEEPALIVE_INTERVAL,
                leadershipState = leadershipState,
                sseShutdownController = sseShutdownController,
            ),
        auth =
            AuthRouteDeps(
                authRuntime = authRuntime,
                authService = authRuntime.authService,
                oidcAuthService = authRuntime.oidcAuthService,
                authRateLimiter = authRuntime.authRateLimiter,
                adminProbeRateLimiter = authRuntime.adminProbeRateLimiter,
            ),
        media =
            MediaRouteDeps(
                artworkProxyService = coreRuntime.artworkProxyService,
                mediaDetailsService = coreRuntime.mediaDetailsService,
                libraryQueryService = coreRuntime.libraryQueryService,
                librarySyncTrigger = coreRuntime.syncServices.compositeLibrarySyncTrigger,
                libraryExclusionService = coreRuntime.libraryExclusionService,
                libraryBundleService = coreRuntime.libraryBundleService,
                mediaServerRegistry = coreRuntime.mediaServerRegistry,
                mediaServerStatusService = coreRuntime.mediaServerStatusService,
                mediaServerManagementService = coreRuntime.mediaServerManagementService,
                mediaServerOnboardingService = coreRuntime.mediaServerOnboardingService,
                plexOAuthService = coreRuntime.plexOAuthService,
                jellyfinQuickConnectService = coreRuntime.jellyfinQuickConnectService,
                syncServerUsers = { serverId -> coreRuntime.mediaServerRegistry.syncUsersOf(serverId) },
            ),
        streaming =
            StreamingRouteDeps(
                streamsAndUsersService = coreRuntime.streamsAndUsersService,
                streamControlService = coreRuntime.streamControlService,
                sessionEvents = coreRuntime.mediaServerRegistry.sessionEvents,
                analyticsServices = analyticsRuntime.services,
                tautulliCompatService = coreRuntime.tautulliCompatService,
            ),
        operations =
            OperationsRouteDeps(
                importRuntime = importRuntime.adminImportRuntime,
                webhookService = coreRuntime.webhookBundle.service,
                webhookEmitter = coreRuntime.webhookBundle.rail,
                metricsService = coreRuntime.metricsRuntime?.service,
                releaseCheckService = coreRuntime.releaseCheckService,
                scheduledJobService = coreRuntime.scheduledJobService,
                databaseBackupService = coreRuntime.databaseBackupService,
            ),
        integrations =
            IntegrationRouteDeps(
                integrationRuntime = integrationRuntime,
                seerrIntegrationService = integrationRuntime?.seerrIntegrationService,
                zombieRequestService = integrationRuntime?.zombieRequestService,
                requestFunnelService = integrationRuntime?.requestFunnelService,
                integrationProbeRateLimiter = integrationRuntime?.probeRateLimiter ?: authRuntime.adminProbeRateLimiter,
            ),
    )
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
    guardrailRuleRepositoryOverride: CachingGuardrailRuleRepository? = null,
    streamTerminationAuditRepositoryOverride: StreamTerminationAuditRepository? = null,
    webhookTargetRepositoryOverride: CachingWebhookTargetRepository? = null,
    webhookDeliveryRepositoryOverride: WebhookDeliveryRepository? = null,
    mediaServerHttpEngineOverride: SharedMediaServerHttpEngine? = null,
    seerrRequestSyncService: SeerrRequestSyncService? = null,
    mediaSeerrContextResolver: MediaSeerrContextResolver? = null,
    extraScheduledJobs: List<ScheduledJobDefinition> = emptyList(),
    adminProbeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    prebuilt: PrebuiltCoreComponents = PrebuiltCoreComponents(),
): CoreServiceWiring {
    val prebuiltInfra = prebuilt.mediaInfrastructure
    val mediaServerHttpEngine =
        prebuiltInfra?.mediaServerHttpEngine ?: mediaServerHttpEngineOverride ?: SharedMediaServerHttpEngine()
    val jellyfinQuickConnectHttpClient =
        prebuiltInfra?.jellyfinQuickConnectHttpClient
            ?: LazyCloseableHttpClient { createJellyfinHttpClient(engine = mediaServerHttpEngine.engine) }
    val jellyfinQuickConnectClient =
        prebuiltInfra?.jellyfinQuickConnectClient
            ?: JellyfinQuickConnectClient({ jellyfinQuickConnectHttpClient.client }, appVersion)
    val excludedSectionsProvider: suspend (String) -> Set<String> =
        prebuiltInfra?.excludedSectionsProvider ?: { sid ->
            libraryExclusionRepository.findByServer(sid).getOrNull().orEmpty()
        }
    val activeSessionRepository = activeSessionRepositoryOverride ?: ExposedActiveSessionRepository(databaseHandle)
    val mediaServerRegistry =
        prebuiltInfra?.mediaServerRegistry
            ?: createMediaServerRegistry(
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
        prebuiltInfra?.liveActiveSessionRepository
            ?: LiveActiveSessionRepository(
                delegate = activeSessionRepository,
                enginesProvider = { mediaServerRegistry.runtimes.map { it.sessionEngine } },
                mediaServerRepository = mediaServerRepository,
                useLiveEngines = isCacheActive,
                topologyVersionProvider = { mediaServerRegistry.topologyVersion() },
                featurePolicy = mediaServerRegistry.featurePolicy,
            )
    val sectionAccessChecker =
        prebuiltInfra?.sectionAccessChecker
            ?: MediaSectionAccessChecker(
                libraryRepository = libraryRepository,
                adapterResolver = mediaServerRegistry,
                isCacheActive = isCacheActive,
                userRepository = userRepository,
                ownsLiveTvRatingKey =
                    MediaSectionAccessChecker.createLiveTvOwnershipChecker(
                        liveActiveSessionRepository,
                        historyReadRepository,
                    ),
            )
    val mediaServerOnboardingService =
        MediaServerOnboardingService(
            mediaServerRegistry = mediaServerRegistry,
            mediaServerRepository = mediaServerRepository,
            encryptionKey = appConfig.security.encryptionKey,
            libraryExclusionRepository = libraryExclusionRepository,
            onExclusionsChanged = { sectionAccessChecker.invalidateCache() },
            probeRateLimiter = adminProbeRateLimiter,
        )
    val plexTvAllowedOrigins = setOfNotNull(ServerOrigin.fromHttpUrl(appConfig.mediaServers.plexTvBaseUrl))
    val plexOAuthHttpClient =
        LazyCloseableHttpClient {
            createPlexHttpClient(
                engine = mediaServerHttpEngine.engine,
                allowedOrigins = plexTvAllowedOrigins,
            )
        }
    val plexOAuthService =
        createPlexOAuthService(
            appConfig = appConfig,
            plexOAuthHttpClient = plexOAuthHttpClient,
            mediaServerHttpEngine = mediaServerHttpEngine,
            appVersion = appVersion,
            onboardingService = mediaServerOnboardingService,
            probeRateLimiter = adminProbeRateLimiter,
        )
    val jellyfinQuickConnectService =
        createJellyfinQuickConnectService(
            appConfig = appConfig,
            jellyfinQuickConnectClient = jellyfinQuickConnectClient,
            mediaServerRepository = mediaServerRepository,
            onboardingService = mediaServerOnboardingService,
            probeRateLimiter = adminProbeRateLimiter,
        )
    val artworkCache =
        prebuilt.artworkCache
            ?: TieredArtworkCache.fromConfig(
                appConfig = appConfig,
                metricsListener = prebuilt.metricsTelemetry?.artworkCacheMetricsListener(),
            )
    val artworkProxyService =
        prebuilt.artworkProxyService
            ?: createArtworkProxyService(
                adapterResolver = mediaServerRegistry,
                userRepository = userRepository,
                libraryRepository = libraryRepository,
                sectionAccessChecker = sectionAccessChecker,
                authAccountRepository = accountRepository,
                imageTranscoder =
                    NativeImageTranscoder.tryLoad(
                        configuredPath = appConfig.artworkCache.imageLibPath,
                        metricsListener = prebuilt.metricsTelemetry?.imageTranscodeMetricsListener() ?: ImageTranscodeMetricsListener.NO_OP,
                    ),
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
    val webhookTargetRepository =
        webhookTargetRepositoryOverride
            ?: CachingWebhookTargetRepository(
                delegate = ExposedWebhookTargetRepository(databaseHandle),
                isCacheActive = isCacheActive,
            )
    val webhookDeliveryRepository =
        webhookDeliveryRepositoryOverride ?: ExposedWebhookDeliveryRepository(databaseHandle)
    val webhookBundle =
        prebuilt.webhookBundle
            ?: createWebhookServices(
                targetRepository = webhookTargetRepository,
                deliveryRepository = webhookDeliveryRepository,
                mediaServerRegistry = mediaServerRegistry,
                mediaServerRepository = mediaServerRepository,
                userRepository = userRepository,
                playbackHistoryRepository = historyReadRepository,
                appConfig = appConfig,
                appVersion = appVersion,
                authAccountRepository = accountRepository,
                probeRateLimiter = adminProbeRateLimiter,
            )
    val guardrailRuleRepository =
        guardrailRuleRepositoryOverride
            ?: CachingGuardrailRuleRepository(
                delegate = ExposedGuardrailRuleRepository(databaseHandle),
                isCacheActive = isCacheActive,
            )
    val streamControlService =
        createStreamControlService(
            adapterResolver = mediaServerRegistry,
            activeSessionRepository = activeSessionRepository,
            userRepository = userRepository,
            guardrailRuleRepository = guardrailRuleRepository,
            auditRepository = streamTerminationAuditRepositoryOverride ?: ExposedStreamTerminationAuditRepository(databaseHandle),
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
            metricsListener = prebuilt.metricsTelemetry?.backupMetricsListener() ?: BackupMetricsListener.Noop,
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
            userSyncScopeOverride = prebuilt.userSyncScope,
            seerrRequestSyncService = seerrRequestSyncService,
            extraScheduledJobs = extraScheduledJobs,
        ) {
            emailLinker.relinkAll().onLeft { error ->
                logger.warn("Linking SSO accounts by email after the user sync failed: {}", error.message)
            }
        }
    return CoreServiceWiring(
        adminProbeRateLimiter = adminProbeRateLimiter,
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
    metricsListener: BackupMetricsListener = BackupMetricsListener.Noop,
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
        metricsListener = metricsListener,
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
    val enabledFeatures = appConfig.enabledFeatures()
    val featurePolicy = MediaFeaturePolicy(enabledFeatures)
    val providers =
        createBuiltInMediaServerProviders(
            sharedHttpEngine = mediaServerHttpEngine,
            plexTvBaseUrl = appConfig.mediaServers.plexTvBaseUrl,
            jellyfinRevokeApiKey = { baseUrl, apiKey, deviceId ->
                jellyfinQuickConnectClient.deleteApiKey(baseUrl, apiKey, apiKey, deviceId)
            },
            jellyfinDefaultDeviceId = "miru",
            enabledFeatures = enabledFeatures,
        )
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

internal data class WebhookServicesBundle(
    val scope: CoroutineScope,
    val targetRepository: CachingWebhookTargetRepository,
    val dispatcher: WebhookDispatcher,
    val rail: WebhookRail,
    val sourceRunner: WebhookSourceRunner,
    val service: WebhookService,
)

private fun createWebhookServices(
    targetRepository: CachingWebhookTargetRepository,
    deliveryRepository: WebhookDeliveryRepository,
    mediaServerRegistry: MediaServerRegistry,
    mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    playbackHistoryRepository: HistoryReadRepository,
    appConfig: AppConfig,
    appVersion: String,
    authAccountRepository: AuthAccountRepository?,
    probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
): WebhookServicesBundle {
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
            probeRateLimiter = probeRateLimiter,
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
    backupConfig: BackupConfig = BackupConfig(),
    onLibrarySynced: (suspend () -> Unit)? = null,
    onDeepLibrarySynced: (suspend () -> Unit)? = null,
    excludedSectionsProvider: suspend (String) -> Set<String> = { emptySet() },
    sessionCleanupScopeOverride: CoroutineScope? = null,
    sessionCleanupServiceOverride: SessionCleanupService? = null,
    userSyncScopeOverride: CoroutineScope? = null,
    seerrRequestSyncService: SeerrRequestSyncService? = null,
    extraScheduledJobs: List<ScheduledJobDefinition> = emptyList(),
    afterUserSync: suspend () -> Unit = {},
): SyncServices {
    val webhookEmitter: WebhookEmitter = webhookRail ?: WebhookEmitter.Noop
    val enablePeriodicLoops = scheduledJobRepository == null
    val libraryCollectorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("library-stats-collector"))
    val userSyncScope =
        userSyncScopeOverride
            ?: CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("media-user-sync"))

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
                        extraJobDefinitions = extraScheduledJobs,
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

internal fun createMetricsRuntime(
    appConfig: AppConfig,
    libraryRepository: LibraryRepository,
    mediaServerRepository: MediaServerRepository,
    mediaServerRegistry: MediaServerRegistry,
    librarySyncEvents: Flow<LibrarySyncSummary> = mediaServerRegistry.librarySyncEvents(),
    artworkCacheStatsProvider: ((ArtworkCacheTier) -> ArtworkCacheTierStats)? = null,
    statsCacheBytesProvider: (() -> Long)? = null,
    statsCacheEntriesProvider: (() -> Int)? = null,
    metricsTelemetry: MiruMetricsTelemetry? = null,
): MetricsRuntime? {
    if (!appConfig.metrics.enabled) return null
    val telemetry = metricsTelemetry ?: MiruMetricsTelemetry()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("miru-metrics"))
    val service =
        MiruMetricsService(
            registry = telemetry.registry,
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
            statsCacheBytesProvider = statsCacheBytesProvider,
            statsCacheEntriesProvider = statsCacheEntriesProvider,
            scope = scope,
            telemetry = telemetry,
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
            tracearrImportJobManager = operations.tracearrImportJobManager,
            serverHistoryImportJobManager = operations.serverHistoryImportJobManager,
            duplicateReconciliationJobManager = operations.duplicateReconciliationJobManager,
        )
    if (serverOptions.sseShutdownController != null) {
        installSseShutdownController(serverOptions.sseShutdownController)
    } else {
        ensureSseShutdownJob()
    }
    registerRealtimeLifecycleHooks(serverOptions.realtime)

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
    installRequestBodyLimit(jsonMaxBodyBytes = serverOptions.jsonMaxBodyBytes)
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
    realtime: app.hononeko.miru.adapter.RealtimeLifecycle?,
) {
    if (realtime == null) return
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

private fun Routing.registerOperationsAndIntegrationRoutes(
    config: AppConfig,
    auth: AuthRouteDeps,
    operations: OperationsRouteDeps,
    importRuntime: AdminImportRuntime,
    integrations: IntegrationRouteDeps,
    leadershipState: LeadershipState,
) {
    operations.webhookService?.let { webhookRoutes(webhookService = it, leadershipState = leadershipState) }
    if (importRuntime.hasAnyRoutes) {
        adminImportRoutes(
            tautulliImporterService = importRuntime.tautulliImporterService,
            watchedThresholdPercent = config.session.watchedThresholdPercent,
            maxUploadBytes = operations.tautulliMaxUploadBytes,
            tautulliImportJobManager = importRuntime.tautulliImportJobManager,
            tracearrImportJobManager = importRuntime.tracearrImportJobManager,
            serverHistoryImportJobManager = importRuntime.serverHistoryImportJobManager,
            duplicateReconciliationJobManager = importRuntime.duplicateReconciliationJobManager,
            importCoordinator = importRuntime.importOperationCoordinator,
            probeRateLimiter = auth.adminProbeRateLimiter,
            leadershipState = leadershipState,
            tempDir = operations.tautulliTempDir,
        )
    }
    systemCapabilitiesRoutes(enabledFeatures = config.enabledFeatures())
    operations.releaseCheckService?.let { systemUpdateRoutes(releaseCheckService = it) }
    operations.scheduledJobService?.let {
        scheduledJobRoutes(scheduledJobService = it, leadershipState = leadershipState)
    }
    operations.databaseBackupService?.let {
        backupRoutes(
            backupService = it,
            scheduledJobService = operations.scheduledJobService,
            leadershipState = leadershipState,
            probeRateLimiter = auth.adminProbeRateLimiter,
        )
    }
    if (integrations.integrationRuntime != null) {
        integrations.integrationRuntime.registerRoutes(this, leadershipState)
    } else {
        externalIntegrationRoutes(
            seerrIntegrationService = integrations.seerrIntegrationService,
            zombieRequestService = integrations.zombieRequestService,
            requestFunnelService = integrations.requestFunnelService,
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
