package app.hononeko.miru

import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.runtime.ServerRuntimeFactory
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectClient
import app.hononeko.miru.adapter.jellyfin.createJellyfinHttpClient
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.PlexOAuthClient
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.artwork.ArtworkCacheMetricsListener
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.artwork.ArtworkCacheTierStats
import app.hononeko.miru.artwork.ArtworkProxyService
import app.hononeko.miru.artwork.ImageTranscoder
import app.hononeko.miru.artwork.NativeImageTranscoder
import app.hononeko.miru.artwork.NoOpImageTranscoder
import app.hononeko.miru.artwork.TieredArtworkCache
import app.hononeko.miru.auth.AccountProfileAutoImporter
import app.hononeko.miru.auth.Argon2idPasswordHasher
import app.hononeko.miru.auth.AuthRateLimiter
import app.hononeko.miru.auth.AuthService
import app.hononeko.miru.auth.EmailMediaUserLinker
import app.hononeko.miru.auth.ProfileImportSources
import app.hononeko.miru.auth.SessionCleanupService
import app.hononeko.miru.auth.installMiruAuth
import app.hononeko.miru.auth.mediaServerSecretDecryptor
import app.hononeko.miru.auth.verifyApiRouteAuthPolicies
import app.hononeko.miru.auth.oidc.OidcAuthService
import app.hononeko.miru.auth.oidc.OidcClient
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.resolveTautulliImportStagingDir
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
import app.hononeko.miru.http.createDedicatedMetricsServer
import app.hononeko.miru.http.findPayloadTooLargeCause
import app.hononeko.miru.http.healthRoutes
import app.hononeko.miru.analytics.cache.StatsCacheListener
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
import app.hononeko.miru.analytics.http.historyStatsRoutes
import app.hononeko.miru.analytics.persistence.ExposedAnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.ExposedPersonalHighlightsSnapshotRepository
import app.hononeko.miru.analytics.persistence.ExposedWrappedSnapshotRepository
import app.hononeko.miru.analytics.service.AnalyticsServices
import app.hononeko.miru.analytics.service.PersonalHighlightsService
import app.hononeko.miru.analytics.service.WrappedPatternsService
import app.hononeko.miru.analytics.service.accountViewerScopeKey
import arrow.core.Either
import app.hononeko.miru.http.installRequestBodyLimit
import app.hononeko.miru.http.installRequestLogging
import app.hononeko.miru.http.installSecurityHeaders
import app.hononeko.miru.http.jellyfinQuickConnectRoutes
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
import app.hononeko.miru.http.systemUpdateRoutes
import app.hononeko.miru.http.tautulliCompatRoutes
import app.hononeko.miru.http.webhookRoutes
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.tracearr.TracearrImportJobManager
import app.hononeko.miru.library.LibraryStatsCollector
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.metrics.MiruMetricsService
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.DatabaseReadinessCheck
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import app.hononeko.miru.persistence.repository.CachingAuthAccountLinksRepository
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.repository.CachingUserPreferencesRepository
import app.hononeko.miru.persistence.repository.CachingWebhookTargetRepository
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedApiKeyRepository
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.repository.ExposedGuardrailRuleRepository
import app.hononeko.miru.persistence.repository.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ExposedReleaseCheckStateRepository
import app.hononeko.miru.persistence.repository.ExposedScheduledJobRepository
import app.hononeko.miru.persistence.repository.ExposedStreamTerminationAuditRepository
import app.hononeko.miru.persistence.repository.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.persistence.repository.ExposedWebhookDeliveryRepository
import app.hononeko.miru.persistence.repository.ExposedWebhookTargetRepository
import app.hononeko.miru.persistence.repository.HistoryDimensionStore
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ScheduledJobRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.WebhookTargetRepository
import app.hononeko.miru.scheduler.ScheduledJobService
import app.hononeko.miru.scheduler.createBuiltInScheduledJobDefinitions
import app.hononeko.miru.scheduler.runStatsRollupMaintenance
import app.hononeko.miru.service.JellyfinQuickConnectService
import app.hononeko.miru.service.LibraryQueryService
import app.hononeko.miru.service.LibrarySyncTrigger
import app.hononeko.miru.service.MediaDetailsService
import app.hononeko.miru.service.MediaSectionAccessChecker
import app.hononeko.miru.service.MediaUserIdentityCache
import app.hononeko.miru.service.MediaServerManagementService
import app.hononeko.miru.service.MediaServerOnboardingService
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.service.MediaUserSyncService
import app.hononeko.miru.service.PlexOAuthService
import app.hononeko.miru.service.ReleaseCheckService
import app.hononeko.miru.service.createReleaseCheckHttpClient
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
import io.ktor.server.config.ApplicationConfig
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
private const val MILLIS_PER_SECOND = 1_000L

/** Default request body size limit enforced on JSON and general API endpoints (64 KiB). */
const val DEFAULT_JSON_BODY_LIMIT_BYTES: Long = 64L * 1024L

val MiruJson: Json =
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

fun main(args: Array<String>) {
    SLF4JBridgeHandler.removeHandlersForRootLogger()
    SLF4JBridgeHandler.install()

    if (args.firstOrNull() == "import") {
        exitProcess(ImportCli.run(args.drop(1)))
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
    val streamControlService: StreamControlService,
    val libraryQueryService: LibraryQueryService,
    val webhookBundle: WebhookServicesBundle,
    val mediaDetailsService: MediaDetailsService,
    val tautulliCompatService: TautulliCompatService,
    val releaseCheckHttpClient: LazyCloseableHttpClient,
    val releaseCheckService: ReleaseCheckService,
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
    val wiring: CoreServiceWiring,
    val authService: AuthService,
    val statsCache: StatsResultCache,
    val mediaServerRepository: CachingMediaServerRepository,
    val metricsRuntime: MetricsRuntime?,
    val importRuntime: AdminImportRuntime,
    val oidcClient: OidcClient?,
    val leaderElectionCoordinator: LeaderElectionCoordinator?,
    val authActivityScope: CoroutineScope? = null,
) {
    val tautulliImportJobManager: TautulliImportJobManager
        get() = requireNotNull(importRuntime.tautulliImportJobManager)

    val tracearrImportJobManager: TracearrImportJobManager
        get() = requireNotNull(importRuntime.tracearrImportJobManager)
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
            syncServices = runtime.wiring.syncServices,
            plexRuntimeManager = runtime.wiring.mediaServerRegistry,
            databaseHandle = databaseHandle,
            metricsRuntime = runtime.metricsRuntime,
            tautulliImportJobManager = null,
            runtime.wiring.plexOAuthHttpClient,
            runtime.wiring.jellyfinQuickConnectHttpClient,
            runtime.wiring.mediaServerHttpEngine,
            runtime.wiring.releaseCheckHttpClient,
            runtime.oidcClient,
            leaderElectionCoordinator = runtime.leaderElectionCoordinator,
            authActivityScope = runtime.authActivityScope,
            importJobManagers = runtime.importRuntime.jobLifecycles,
        )
        throw e
    }
}

@Suppress("LongMethod")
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
    val transactionRunner = ExposedTransactionRunner(databaseHandle)
    val statsCache = createStatsResultCache(appConfig, isCacheActive = isLeader)
    val identityCache = MediaUserIdentityCache(isCacheActive = singleReplicaCacheActive)
    val wrappedSnapshotRepository = ExposedWrappedSnapshotRepository(databaseHandle)
    val personalHighlightsSnapshotRepository = ExposedPersonalHighlightsSnapshotRepository(databaseHandle)
    val exposedLibraryRepository = ExposedLibraryRepository(databaseHandle, isCacheActive = isLeader)
    val cachingAccountLinksRepository =
        CachingAuthAccountLinksRepository(
            delegate = ExposedAuthAccountRepository(databaseHandle),
            isCacheActive = singleReplicaCacheActive,
        )
    val mediaServerRepository =
        CachingMediaServerRepository(
            delegate =
                ExposedMediaServerRepository(databaseHandle).invalidatingStats(
                    cache = statsCache,
                    onServerDeleted = {
                        wrappedSnapshotRepository.deleteAll()
                        personalHighlightsSnapshotRepository.deleteAll()
                        exposedLibraryRepository.invalidateDeepSyncCache()
                        cachingAccountLinksRepository.invalidateCache()
                    },
                    onMutated = { identityCache.invalidate() },
                ),
            isCacheActive = isLeader,
        )
    val userRepository =
        ExposedUserRepository(databaseHandle).invalidatingStats(
            cache = statsCache,
            onMutated = { identityCache.invalidate() },
        )
    val dimensionStore = HistoryDimensionStore()
    val playbackWriteRepository = ExposedPlaybackWriteRepository(databaseHandle, dimensionStore).invalidatingStats(statsCache)
    val historyReadRepository = ExposedHistoryReadRepository(databaseHandle, dimensionStore)
    val analyticsQueryRepository = ExposedAnalyticsQueryRepository(databaseHandle.readDatabase, dimensionStore)
    val reconcileRollups: suspend (String) -> Unit = { phase ->
        playbackWriteRepository.reconcileStatsRollupsChunked().fold(
            ifLeft = { error ->
                logger.warn("Failed to reconcile playback stats rollups during {}: {}", phase, error.message)
            },
            ifRight = { summary ->
                if (summary.rebuilt) {
                    logger.info(
                        "Rebuilt playback stats rollups from playback_history during {} (rows={}, chunks={}, resumed={})",
                        phase,
                        summary.rowsProcessed,
                        summary.chunksProcessed,
                        summary.resumed,
                    )
                }
            },
        )
        databaseHandle.optimizeQueryPlanner().fold(
            ifLeft = { error ->
                logger.warn("Failed to optimize SQLite query planner during {}: {}", phase, error.message)
            },
            ifRight = {},
        )
    }
    if (!appConfig.leaderElection.enabled) {
        runBlocking { reconcileRollups("startup") }
    }
    val accountRepository =
        cachingAccountLinksRepository.invalidatingStats(
            cache = statsCache,
            onAccountLinksChanged = { accountId ->
                val scopeKey = accountViewerScopeKey(accountId)
                wrappedSnapshotRepository.deleteByViewerScopeKey(scopeKey)
                personalHighlightsSnapshotRepository.deleteByViewerScopeKey(scopeKey)
            },
            onMutated = { identityCache.invalidate() },
        )
    val sessionRepository = ExposedAuthSessionRepository(databaseHandle)
    val cachingUserPreferencesRepository =
        CachingUserPreferencesRepository(
            delegate = ExposedUserPreferencesRepository(databaseHandle),
            isCacheActive = singleReplicaCacheActive,
        )
    val userPreferencesRepository = cachingUserPreferencesRepository
    val libraryRepository = exposedLibraryRepository.invalidatingStats(statsCache)
    val wrappedPatternsService =
        WrappedPatternsService(
            analyticsQueryRepository = analyticsQueryRepository,
            wrappedSnapshotRepository = wrappedSnapshotRepository,
            authAccountRepository = accountRepository,
            userPreferencesRepository = userPreferencesRepository,
            libraryRepository = libraryRepository,
            watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
        )
    val personalHighlightsService =
        PersonalHighlightsService(
            analyticsQueryRepository = analyticsQueryRepository,
            snapshotRepository = personalHighlightsSnapshotRepository,
            authAccountRepository = accountRepository,
            userPreferencesRepository = userPreferencesRepository,
            libraryRepository = libraryRepository,
            watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
        )
    val emailLinker = EmailMediaUserLinker(accountRepository, userRepository, appConfig.auth)
    val authActivityScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("auth-activity-touch"))
    val authService =
        initAuthService(
            appConfig = appConfig,
            databaseHandle = databaseHandle,
            accountRepository = accountRepository,
            sessionRepository = sessionRepository,
            userRepository = userRepository,
            emailLinker = emailLinker,
            principalCacheActive = singleReplicaCacheActive,
            transactionRunner = transactionRunner,
            userPreferencesRepository = userPreferencesRepository,
            activityTouchScope = authActivityScope,
        )
    val wiring =
        createCoreServiceWiring(
            appConfig = appConfig,
            appVersion = appVersion,
            databaseHandle = databaseHandle,
            mediaServerRepository = mediaServerRepository,
            userRepository = userRepository,
            playbackWriteRepository = playbackWriteRepository,
            historyReadRepository = historyReadRepository,
            sessionRepository = sessionRepository,
            emailLinker = emailLinker,
            accountRepository = accountRepository,
            onExpiredSessionsCleaned = { nowMs -> authService.evictExpiredSessions(nowMs) },
            onAccountProfileChanged = { accountId ->
                authService.invalidateAccount(accountId)
                identityCache.invalidate()
            },
            isCacheActive = isLeader,
            transactionRunner = transactionRunner,
            refreshWrappedPatterns = { wrappedPatternsService.refreshCurrentYearSnapshots() },
            refreshPersonalHighlights = { personalHighlightsService.refreshCurrentSnapshots() },
            onDeepLibrarySynced = {
                personalHighlightsSnapshotRepository.deleteAll().onLeft { error ->
                    logger.warn("Failed to invalidate personal highlights snapshots after deep library sync: {}", error.message)
                }
                wrappedSnapshotRepository.deleteAll().onLeft { error ->
                    logger.warn("Failed to invalidate wrapped snapshots after deep library sync: {}", error.message)
                }
            },
            statsCache = statsCache,
            libraryRepository = libraryRepository,
            identityCache = identityCache,
        )
    val (oidcClient, oidcAuthService) =
        initOidcServices(appConfig, authService, accountRepository, emailLinker, wiring.webhookBundle.rail)
    val importRuntime =
        createAdminImportRuntime(
            appConfig = appConfig,
            databaseHandle = databaseHandle,
            mediaServerHttpEngine = wiring.mediaServerHttpEngine,
            mediaServerRepository = mediaServerRepository,
            userRepository = userRepository,
            playbackHistoryRepository = playbackWriteRepository,
            authAccountRepository = accountRepository,
            wrappedSnapshotRepository = wrappedSnapshotRepository,
            personalHighlightsSnapshotRepository = personalHighlightsSnapshotRepository,
            webhookEmitter = wiring.webhookBundle.rail,
            onAccountProfileChanged = { authService.invalidateAccount(it) },
        )
    val analyticsServices =
        createAnalyticsServices(
            historyReadRepository = historyReadRepository,
            analyticsQueryRepository = analyticsQueryRepository,
            userRepository = userRepository,
            mediaServerRepository = mediaServerRepository,
            accountRepository = accountRepository,
            statsCache = statsCache,
            libraryRepository = wiring.libraryRepository,
            transactionRunner = transactionRunner,
            watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
            userPreferencesRepository = userPreferencesRepository,
            wrappedSnapshotRepository = wrappedSnapshotRepository,
            wrappedPatternsService = wrappedPatternsService,
            personalHighlightsSnapshotRepository = personalHighlightsSnapshotRepository,
            personalHighlightsService = personalHighlightsService,
            identityCache = identityCache,
        )
    attachAccountProfileAutoImporter(authService, accountRepository, userRepository, mediaServerRepository, emailLinker, wiring)
    val metricsRuntime =
        createMetricsRuntime(
            appConfig = appConfig,
            libraryRepository = wiring.libraryRepository,
            mediaServerRepository = mediaServerRepository,
            mediaServerRegistry = wiring.mediaServerRegistry,
            librarySyncEvents = wiring.mediaServerRegistry.librarySyncEvents(),
            artworkCacheStatsProvider = wiring.artworkCache::statsFor,
        )
    metricsRuntime?.service?.let { metrics ->
        statsCache.listener = metrics.statsCacheListener()
        wiring.artworkCache.metricsListener = ArtworkCacheMetricsListener(metrics::recordArtworkCacheLookup)
    }
    val mediaServerManagementService =
        createMediaServerManagementService(
            appConfig = appConfig,
            wiring = wiring,
            mediaServerRepository = mediaServerRepository,
            metricsRuntime = metricsRuntime,
            authService = authService,
        )
    val applicationRef = AtomicReference<Application?>(null)
    val invalidateAllCaches =
        createCacheInvalidator(
            authService = authService,
            statsCache = statsCache,
            mediaServerRepository = mediaServerRepository,
            webhookTargetRepository = wiring.webhookBundle.targetRepository,
            liveActiveSessionRepository = wiring.liveActiveSessionRepository,
            extraInvalidators =
                listOf(
                    { identityCache.invalidate() },
                    { exposedLibraryRepository.invalidateDeepSyncCache() },
                    { cachingAccountLinksRepository.invalidateCache() },
                    { cachingUserPreferencesRepository.invalidateCache() },
                    { wiring.sectionAccessChecker.invalidateCache() },
                ),
        )
    val leaderElectionCoordinator =
        createLeaderElectionCoordinator(
            appConfig = appConfig,
            wiring = wiring,
            tautulliImportJobManager = null,
            invalidateAllCaches = invalidateAllCaches,
            applicationProvider = { applicationRef.get() },
            leaderLockFactory = leaderLockFactory,
            onBeforeLeaderReady = { reconcileRollups("leader takeover") },
            importJobManagers = importRuntime.jobLifecycles,
        )
    if (leaderElectionCoordinator != null) {
        leadershipRef.set(leaderElectionCoordinator)
    }

    val server =
        buildMainServer(
            appConfig = appConfig,
            appVersion = appVersion,
            databaseHandle = databaseHandle,
            wiring = wiring,
            authService = authService,
            oidcClient = oidcClient,
            oidcAuthService = oidcAuthService,
            tautulliImporterService = importRuntime.tautulliImporterService,
            analyticsServices = analyticsServices,
            metricsRuntime = metricsRuntime,
            mediaServerManagementService = mediaServerManagementService,
            importRuntime = importRuntime,
            leadershipState = leaderElectionCoordinator ?: LeadershipState.ALWAYS_LEADER,
            leaderElectionCoordinator = leaderElectionCoordinator,
            authActivityScope = authActivityScope,
            onApplicationCreated = { applicationRef.set(it) },
        )
    return ServerRuntime(
        server = server,
        wiring = wiring,
        authService = authService,
        statsCache = statsCache,
        mediaServerRepository = mediaServerRepository,
        metricsRuntime = metricsRuntime,
        importRuntime = importRuntime,
        oidcClient = oidcClient,
        leaderElectionCoordinator = leaderElectionCoordinator,
        authActivityScope = authActivityScope,
    )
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
            syncServerUsers = { serverId -> wiring.mediaServerRegistry.syncUsersOf(serverId) },
            leadershipState = leadershipState,
            webhookEmitter = wiring.webhookBundle.rail,
            releaseCheckService = wiring.releaseCheckService,
            scheduledJobService = wiring.syncServices.scheduledJobService,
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
    identityCache: MediaUserIdentityCache? = null,
): CoreServiceWiring {
    val mediaServerHttpEngine = SharedMediaServerHttpEngine()
    val jellyfinQuickConnectHttpClient =
        LazyCloseableHttpClient { createJellyfinHttpClient(engine = mediaServerHttpEngine.engine) }
    val jellyfinQuickConnectClient = JellyfinQuickConnectClient({ jellyfinQuickConnectHttpClient.client }, appVersion)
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
        )
    val mediaServerStatusService =
        MediaServerStatusService(
            mediaServerRegistry = mediaServerRegistry,
            mediaServerRepository = mediaServerRepository,
            userRepository = userRepository,
            encryptionKey = appConfig.security.encryptionKey,
            tautulliCompatEnabled = appConfig.tautulliCompat.enabled,
        )
    val mediaServerOnboardingService =
        MediaServerOnboardingService(
            mediaServerRegistry = mediaServerRegistry,
            mediaServerRepository = mediaServerRepository,
            encryptionKey = appConfig.security.encryptionKey,
        )
    val sectionAccessChecker =
        MediaSectionAccessChecker(
            libraryRepository = libraryRepository,
            adapterResolver = mediaServerRegistry,
            isCacheActive = isCacheActive,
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
        )
    val activeSessionRepository = ExposedActiveSessionRepository(databaseHandle)
    val liveActiveSessionRepository =
        LiveActiveSessionRepository(
            delegate = activeSessionRepository,
            enginesProvider = { mediaServerRegistry.runtimes.map { it.sessionEngine } },
            mediaServerRepository = mediaServerRepository,
            useLiveEngines = isCacheActive,
            topologyVersionProvider = { mediaServerRegistry.topologyVersion() },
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
    val streamControlService =
        createStreamControlService(
            adapterResolver = mediaServerRegistry,
            activeSessionRepository = activeSessionRepository,
            userRepository = userRepository,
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
        createReleaseCheckServices(appConfig, appVersion, ExposedReleaseCheckStateRepository(databaseHandle))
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
            scheduledJobRepository = ExposedScheduledJobRepository(databaseHandle),
            refreshWrappedPatterns = refreshWrappedPatterns,
            refreshPersonalHighlights = refreshPersonalHighlights,
            runRollupMaintenance = {
                runStatsRollupMaintenance(
                    playbackHistoryRepository = playbackWriteRepository,
                    optimizeQueryPlanner = databaseHandle::optimizeQueryPlanner,
                )
            },
            releaseCheckService = releaseCheckService,
            onLibrarySynced = { sectionAccessChecker.invalidateCache() },
            onDeepLibrarySynced = onDeepLibrarySynced,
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
        streamControlService = streamControlService,
        libraryQueryService = libraryQueryService,
        webhookBundle = webhookBundle,
        mediaDetailsService = mediaDetailsService,
        tautulliCompatService = tautulliCompatService,
        releaseCheckHttpClient = releaseCheckHttpClient,
        releaseCheckService = releaseCheckService,
        syncServices = syncServices,
    )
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
    val providers =
        mapOf(
            plexProvider.serverType to plexProvider,
            jellyfinProvider.serverType to jellyfinProvider,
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
            )
        }
    return MediaServerRegistry(
        mediaServerRepository = mediaServerRepository,
        providers = providers,
        mediaServersConfig = appConfig.mediaServers,
        runtimeFactory = runtimeFactory,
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
): MediaDetailsService =
    MediaDetailsService(
        adapterResolver = adapterResolver,
        playbackHistoryRepository = playbackHistoryRepository,
        libraryRepository = libraryRepository,
        sectionAccessChecker = sectionAccessChecker,
        mediaServerRepository = mediaServerRepository,
        userRepository = userRepository,
        authAccountRepository = authAccountRepository,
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
            deviceSeenChecker = { uid, machineId -> playbackHistoryRepository.hasUserSeenDevice(uid, machineId).getOrNull() },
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
): ArtworkProxyService =
    ArtworkProxyService(
        adapterResolver = adapterResolver,
        userRepository = userRepository,
        libraryRepository = libraryRepository,
        sectionAccessChecker = sectionAccessChecker,
        authAccountRepository = authAccountRepository,
        imageTranscoder = imageTranscoder,
        tieredCache = tieredCache,
    )

private fun MiruMetricsService.statsCacheListener(): StatsCacheListener =
    StatsCacheListener { endpoint, hit -> recordStatsCacheLookup(endpoint.label, hit) }

private fun createStatsResultCache(
    appConfig: AppConfig,
    isCacheActive: () -> Boolean = { true },
): StatsResultCache =
    StatsResultCache(
        maxBytes = StatsResultCache.megabytes(appConfig.statsCache.maxMegabytes),
        ttlMs = appConfig.statsCache.ttlSeconds * MILLIS_PER_SECOND,
        isCacheActive = isCacheActive,
    )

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
    )

@Suppress("LongParameterList")
private fun createStreamControlService(
    adapterResolver: ServerAdapterResolver,
    activeSessionRepository: ExposedActiveSessionRepository,
    userRepository: UserRepository,
    databaseHandle: DatabaseHandle,
    appConfig: AppConfig,
    authAccountRepository: AuthAccountRepository?,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
): StreamControlService =
    StreamControlService(
        adapterResolver = adapterResolver,
        activeSessionRepository = activeSessionRepository,
        userRepository = userRepository,
        guardrailRuleRepository = ExposedGuardrailRuleRepository(databaseHandle),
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
    onLibrarySynced: (suspend () -> Unit)? = null,
    onDeepLibrarySynced: (suspend () -> Unit)? = null,
    afterUserSync: suspend () -> Unit = {},
): SyncServices {
    val webhookEmitter: WebhookEmitter = webhookRail ?: WebhookEmitter.Noop
    val enablePeriodicLoops = scheduledJobRepository == null
    val libraryCollectorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("library-stats-collector"))
    val userSyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("media-user-sync"))

    mediaServerRegistry.setSyncWorkerAttacher { runtime ->
        val collector =
            LibraryStatsCollector(
                adapter = runtime.adapter,
                serverIdProvider = runtime.serverIdProvider,
                libraryRepository = libraryRepository,
                scope = libraryCollectorScope,
                webhookEmitter = webhookEmitter,
                enablePeriodicLoop = enablePeriodicLoops,
                onLibrarySynced = onLibrarySynced,
                onDeepSyncCompleted = onDeepLibrarySynced,
            )
        val userSync =
            MediaUserSyncService(
                adapter = runtime.adapter,
                serverIdProvider = runtime.serverIdProvider,
                userRepository = userRepository,
                scope = userSyncScope,
                onUsersSynced = afterUserSync,
                webhookEmitter = webhookEmitter,
                enablePeriodicLoop = enablePeriodicLoops,
            )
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
        sessionRepository?.let {
            CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("auth-session-cleanup"))
        }
    val sessionCleanupService =
        if (sessionRepository != null && sessionCleanupScope != null) {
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
                        libraryRepository = libraryRepository,
                        webhookTargetRepository = webhookTargetRepository,
                        webhookEmitter = webhookEmitter,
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
            librarySectionsProvider = { libraryRepository.findAllSections() },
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
    val hoconConfig = ApplicationConfig("application.conf")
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

/** Gives accounts SSO links by email the profile of their user on the first-connected server. */
private fun attachAccountProfileAutoImporter(
    authService: AuthService,
    accountRepository: AuthAccountRepository,
    userRepository: UserRepository,
    mediaServerRepository: MediaServerRepository,
    emailLinker: EmailMediaUserLinker,
    wiring: CoreServiceWiring,
) {
    AccountProfileAutoImporter(
        authService = authService,
        accountRepository = accountRepository,
        userRepository = userRepository,
        mediaServerRepository = mediaServerRepository,
        profileImport = ProfileImportSources(artworkProxyService = wiring.artworkProxyService),
        scope = wiring.syncServices.userSyncScope,
    ).attachTo(emailLinker)
}

@Suppress("LongParameterList")
private fun initAuthService(
    appConfig: AppConfig,
    databaseHandle: DatabaseHandle,
    accountRepository: AuthAccountRepository,
    sessionRepository: ExposedAuthSessionRepository,
    userRepository: UserRepository,
    emailLinker: EmailMediaUserLinker,
    principalCacheActive: () -> Boolean = { true },
    transactionRunner: DatabaseTransactionRunner = ExposedTransactionRunner(databaseHandle),
    userPreferencesRepository: UserPreferencesRepository = ExposedUserPreferencesRepository(databaseHandle),
    activityTouchScope: CoroutineScope? = null,
): AuthService {
    val authService =
        AuthService(
            accountRepository = accountRepository,
            sessionRepository = sessionRepository,
            apiKeyRepository = ExposedApiKeyRepository(databaseHandle),
            userRepository = userRepository,
            passwordHasher = Argon2idPasswordHasher(),
            authConfig = appConfig.auth,
            preferencesRepository = userPreferencesRepository,
            emailLinker = emailLinker,
            principalCacheActive = principalCacheActive,
            transactionRunner = transactionRunner,
            activityTouchScope = activityTouchScope,
        )
    runBlocking {
        authService.bootstrapAdminIfConfigured()
    }.onLeft { error ->
        logger.error("Initial admin bootstrap failed: {}", error.message)
        databaseHandle.close()
        exitProcess(1)
    }
    return authService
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

@Suppress("LongParameterList")
fun Application.miruModule(
    config: AppConfig,
    readinessChecks: List<NamedReadinessCheck> = emptyList(),
    appVersion: String = resolveAppVersion(),
    realtime: RealtimeLifecycle? = null,
    authService: AuthService? = null,
    oidcAuthService: OidcAuthService? = null,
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
    syncServerUsers: (suspend (serverId: String) -> Unit)? = null,
    tautulliMaxUploadBytes: Long = MAX_TAUTULLI_UPLOAD_BYTES,
    tautulliTempDir: Path? = null,
    jsonMaxBodyBytes: Long = DEFAULT_JSON_BODY_LIMIT_BYTES,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    releaseCheckService: ReleaseCheckService? = null,
    scheduledJobService: ScheduledJobService? = null,
) {
    val resolvedTautulliImporterService = importRuntime?.tautulliImporterService ?: tautulliImporterService
    val providedTautulliJobManager = importRuntime?.tautulliImportJobManager ?: tautulliImportJobManager
    val resolvedTracearrJobManager = importRuntime?.tracearrImportJobManager ?: tracearrImportJobManager
    val effectiveTautulliJobManager =
        providedTautulliJobManager
            ?: resolvedTautulliImporterService?.let { service ->
                TautulliImportJobManager(
                    tautulliImporterService = service,
                    stagingDir = resolveTautulliImportStagingDir(config),
                    maxUncompressedBytes = config.tautulliImport.maxUploadBytes,
                    watchedThresholdPercent = config.session.watchedThresholdPercent,
                )
            }
    if (providedTautulliJobManager == null && effectiveTautulliJobManager != null) {
        monitor.subscribe(ApplicationStopping) {
            runBlocking {
                effectiveTautulliJobManager.stop()
            }
        }
    }
    val effectiveImportRuntime =
        AdminImportRuntime(
            tautulliImporterService = resolvedTautulliImporterService,
            tautulliImportJobManager = effectiveTautulliJobManager,
            tracearrImportJobManager = resolvedTracearrJobManager,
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
    installRequestBodyLimit(jsonMaxBodyBytes = jsonMaxBodyBytes, tautulliMaxUploadBytes = tautulliMaxUploadBytes)
    installDefaultStatusPages(jsonMaxBodyBytes = jsonMaxBodyBytes, tautulliMaxUploadBytes = tautulliMaxUploadBytes)

    val readinessService = ReadinessService(readinessChecks)
    if (authService != null) {
        installMiruAuth(authService = authService, authConfig = config.auth)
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
                syncServerUsers = syncServerUsers,
                tautulliMaxUploadBytes = tautulliMaxUploadBytes,
                tautulliTempDir = tautulliTempDir,
                leadershipState = leadershipState,
                webhookEmitter = webhookEmitter,
                releaseCheckService = releaseCheckService,
                scheduledJobService = scheduledJobService,
            )
        }
        if (metricsService != null && config.metrics.enabled && config.metrics.port == config.server.port) {
            metricsRoutes(metricsService)
        }
        staticWebRoutes(config.server.staticWebDir)
    }
    verifyApiRouteAuthPolicies(this)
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
    syncServerUsers: (suspend (serverId: String) -> Unit)?,
    tautulliMaxUploadBytes: Long,
    tautulliTempDir: Path?,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    releaseCheckService: ReleaseCheckService? = null,
    scheduledJobService: ScheduledJobService? = null,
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
        webhookRoutes(webhookService = webhookService)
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
    if (importRuntime.hasAnyRoutes) {
        adminImportRoutes(
            tautulliImporterService = importRuntime.tautulliImporterService,
            watchedThresholdPercent = config.session.watchedThresholdPercent,
            maxUploadBytes = tautulliMaxUploadBytes,
            tautulliImportJobManager = importRuntime.tautulliImportJobManager,
            tracearrImportJobManager = importRuntime.tracearrImportJobManager,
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
    if (releaseCheckService != null) {
        systemUpdateRoutes(releaseCheckService = releaseCheckService)
    }
    if (scheduledJobService != null) {
        scheduledJobRoutes(
            scheduledJobService = scheduledJobService,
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
        )
        condition {
            request.path() != "/api/v1/streams/events" &&
                !response.headers.contains(HttpHeaders.ContentEncoding)
        }
    }
}

private fun Application.installConfiguredCors(allowedOrigins: List<String>) {
    if (allowedOrigins.isEmpty()) return
    install(CORS) {
        allowedOrigins.forEach { origin ->
            val sanitized = origin.removePrefix("https://").removePrefix("http://")
            val schemes =
                when {
                    origin.startsWith("https://") -> listOf("https")
                    origin.startsWith("http://") -> listOf("http")
                    else -> listOf("http", "https")
                }
            allowHost(sanitized, schemes = schemes)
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
        envVersion = System.getenv("MIRU_VERSION"),
        manifestVersion = object {}::class.java.`package`?.implementationVersion,
    )

internal fun resolveAppVersion(
    envVersion: String?,
    manifestVersion: String?,
): String =
    envVersion?.trim()?.takeIf { it.isNotEmpty() }
        ?: manifestVersion?.trim()?.takeIf { it.isNotEmpty() }
        ?: "dev"
