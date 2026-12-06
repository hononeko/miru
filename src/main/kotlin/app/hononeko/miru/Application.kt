package app.hononeko.miru

import app.hononeko.miru.adapter.ManagedMediaServerRuntime
import app.hononeko.miru.adapter.MediaServerRegistry
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectClient
import app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectService
import app.hononeko.miru.adapter.jellyfin.JellyfinRuntimeManager
import app.hononeko.miru.adapter.jellyfin.createJellyfinHttpClient
import app.hononeko.miru.adapter.plex.PlexOAuthClient
import app.hononeko.miru.adapter.plex.PlexOAuthService
import app.hononeko.miru.adapter.plex.PlexRuntimeManager
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.artwork.ArtworkProxyService
import app.hononeko.miru.auth.AccountProfileAutoImporter
import app.hononeko.miru.auth.Argon2idPasswordHasher
import app.hononeko.miru.auth.AuthRateLimiter
import app.hononeko.miru.auth.AuthService
import app.hononeko.miru.auth.EmailMediaUserLinker
import app.hononeko.miru.auth.ProfileImportSources
import app.hononeko.miru.auth.SessionCleanupService
import app.hononeko.miru.auth.installMiruAuth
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
import app.hononeko.miru.importer.TautulliCli
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.library.LibraryStatsCollector
import app.hononeko.miru.library.LibrarySyncMode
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
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.repository.CachingWebhookTargetRepository
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedApiKeyRepository
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.repository.ExposedGuardrailRuleRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ExposedReleaseCheckStateRepository
import app.hononeko.miru.persistence.repository.ExposedScheduledJobRepository
import app.hononeko.miru.persistence.repository.ExposedStreamTerminationAuditRepository
import app.hononeko.miru.persistence.repository.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.persistence.repository.ExposedWebhookDeliveryRepository
import app.hononeko.miru.persistence.repository.ExposedWebhookTargetRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ScheduledJobRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.WebhookTargetRepository
import app.hononeko.miru.scheduler.ScheduledJobService
import app.hononeko.miru.scheduler.createBuiltInScheduledJobDefinitions
import app.hononeko.miru.scheduler.runDeepLibraryScanAcrossServers
import app.hononeko.miru.scheduler.runLibraryAccessSyncAcrossServers
import app.hononeko.miru.scheduler.runLibraryMetadataEnrichAcrossServers
import app.hononeko.miru.scheduler.runUserSyncAcrossServers
import app.hononeko.miru.service.LibraryQueryService
import app.hononeko.miru.service.LibrarySyncTrigger
import app.hononeko.miru.service.MediaDetailsService
import app.hononeko.miru.service.MediaSectionAccessChecker
import app.hononeko.miru.service.MediaServerManagementService
import app.hononeko.miru.service.MediaUserSyncService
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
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
        exitProcess(TautulliCli.run(args.drop(1)))
    }

    runServer()
}

internal data class CoreServiceWiring(
    val plexRuntimeManager: PlexRuntimeManager,
    val jellyfinRuntimeManager: JellyfinRuntimeManager,
    val mediaServerRegistry: MediaServerRegistry,
    val libraryRepository: LibraryRepository,
    val plexOAuthHttpClient: LazyCloseableHttpClient,
    val plexOAuthService: PlexOAuthService,
    val jellyfinQuickConnectHttpClient: LazyCloseableHttpClient,
    val jellyfinQuickConnectClient: JellyfinQuickConnectClient,
    val jellyfinQuickConnectService: JellyfinQuickConnectService,
    val artworkProxyService: ArtworkProxyService,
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
    val tautulliImportJobManager: TautulliImportJobManager,
    val oidcClient: OidcClient?,
    val leaderElectionCoordinator: LeaderElectionCoordinator?,
)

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
            tautulliImportJobManager = runtime.tautulliImportJobManager,
            runtime.wiring.plexOAuthHttpClient,
            runtime.wiring.jellyfinQuickConnectHttpClient,
            runtime.wiring.releaseCheckHttpClient,
            runtime.oidcClient,
            leaderElectionCoordinator = runtime.leaderElectionCoordinator,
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
    val transactionRunner = ExposedTransactionRunner(databaseHandle)
    val statsCache = createStatsResultCache(appConfig, isCacheActive = isLeader)
    val wrappedSnapshotRepository = ExposedWrappedSnapshotRepository(databaseHandle)
    val personalHighlightsSnapshotRepository = ExposedPersonalHighlightsSnapshotRepository(databaseHandle)
    val mediaServerRepository =
        CachingMediaServerRepository(
            delegate =
                ExposedMediaServerRepository(databaseHandle).invalidatingStats(
                    cache = statsCache,
                    onServerDeleted = {
                        wrappedSnapshotRepository.deleteAll()
                        personalHighlightsSnapshotRepository.deleteAll()
                    },
                ),
            isCacheActive = isLeader,
        )
    val userRepository = ExposedUserRepository(databaseHandle).invalidatingStats(statsCache)
    val playbackHistoryRepository = ExposedPlaybackHistoryRepository(databaseHandle).invalidatingStats(statsCache)
    val reconcileRollups: suspend (String) -> Unit = { phase ->
        playbackHistoryRepository.reconcileStatsRollupsIfNeeded().fold(
            ifLeft = { error ->
                logger.warn("Failed to reconcile playback stats rollups during {}: {}", phase, error.message)
            },
            ifRight = { rebuilt ->
                if (rebuilt) {
                    logger.info("Rebuilt playback stats rollups from playback_history during {}", phase)
                }
            },
        )
    }
    if (!appConfig.leaderElection.enabled) {
        runBlocking { reconcileRollups("startup") }
    }
    val accountRepository =
        ExposedAuthAccountRepository(databaseHandle).invalidatingStats(
            cache = statsCache,
            onAccountLinksChanged = { accountId ->
                val scopeKey = accountViewerScopeKey(accountId)
                wrappedSnapshotRepository.deleteByViewerScopeKey(scopeKey)
                personalHighlightsSnapshotRepository.deleteByViewerScopeKey(scopeKey)
            },
        )
    val sessionRepository = ExposedAuthSessionRepository(databaseHandle)
    val userPreferencesRepository = ExposedUserPreferencesRepository(databaseHandle)
    val libraryRepository = ExposedLibraryRepository(databaseHandle).invalidatingStats(statsCache)
    val wrappedPatternsService =
        WrappedPatternsService(
            analyticsQueryRepository = playbackHistoryRepository,
            wrappedSnapshotRepository = wrappedSnapshotRepository,
            authAccountRepository = accountRepository,
            userPreferencesRepository = userPreferencesRepository,
            libraryRepository = libraryRepository,
            watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
        )
    val personalHighlightsService =
        PersonalHighlightsService(
            analyticsQueryRepository = playbackHistoryRepository,
            snapshotRepository = personalHighlightsSnapshotRepository,
            authAccountRepository = accountRepository,
            userPreferencesRepository = userPreferencesRepository,
            libraryRepository = libraryRepository,
            watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
        )
    val emailLinker = EmailMediaUserLinker(accountRepository, userRepository, appConfig.auth)
    val authService =
        initAuthService(
            appConfig = appConfig,
            databaseHandle = databaseHandle,
            accountRepository = accountRepository,
            sessionRepository = sessionRepository,
            userRepository = userRepository,
            emailLinker = emailLinker,
            principalCacheActive = { !appConfig.leaderElection.enabled && isLeader() },
            transactionRunner = transactionRunner,
            userPreferencesRepository = userPreferencesRepository,
        )
    val wiring =
        createCoreServiceWiring(
            appConfig = appConfig,
            appVersion = appVersion,
            databaseHandle = databaseHandle,
            mediaServerRepository = mediaServerRepository,
            userRepository = userRepository,
            playbackHistoryRepository = playbackHistoryRepository,
            sessionRepository = sessionRepository,
            emailLinker = emailLinker,
            accountRepository = accountRepository,
            onExpiredSessionsCleaned = { nowMs -> authService.evictExpiredSessions(nowMs) },
            onAccountProfileChanged = authService::invalidateAccount,
            isCacheActive = isLeader,
            transactionRunner = transactionRunner,
            refreshWrappedPatterns = { wrappedPatternsService.refreshCurrentYearSnapshots() },
            refreshPersonalHighlights = { personalHighlightsService.refreshCurrentSnapshots() },
            statsCache = statsCache,
            libraryRepository = libraryRepository,
        )
    val (oidcClient, oidcAuthService) =
        initOidcServices(appConfig, authService, accountRepository, emailLinker, wiring.webhookBundle.rail)
    val tautulliImporterService =
        createTautulliImporterService(
            mediaServerRepository = mediaServerRepository,
            userRepository = userRepository,
            playbackHistoryRepository = playbackHistoryRepository,
            appConfig = appConfig,
            authAccountRepository = accountRepository,
            wrappedSnapshotRepository = wrappedSnapshotRepository,
            personalHighlightsSnapshotRepository = personalHighlightsSnapshotRepository,
        ) {
            authService.invalidateAccount(it)
        }
    val tautulliImportJobManager =
        TautulliImportJobManager(
            tautulliImporterService = tautulliImporterService,
            stagingDir = resolveTautulliImportStagingDir(appConfig),
            maxUncompressedBytes = appConfig.tautulliImport.maxUploadBytes,
            watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
            webhookEmitter = wiring.webhookBundle.rail,
        )
    val analyticsServices =
        createAnalyticsServices(
            playbackHistoryRepository = playbackHistoryRepository,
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
        )
    attachAccountProfileAutoImporter(authService, accountRepository, userRepository, mediaServerRepository, emailLinker, wiring)
    val mergedLibrarySyncEvents =
        (listOf(wiring.syncServices.libraryStatsCollector) + wiring.syncServices.additionalLibraryCollectors)
            .map { it.syncEvents }
            .merge()
    val metricsRuntime =
        createMetricsRuntime(
            appConfig = appConfig,
            plexRuntimeManager = wiring.plexRuntimeManager,
            libraryRepository = wiring.libraryRepository,
            mediaServerRepository = mediaServerRepository,
            libraryStatsCollector = wiring.syncServices.libraryStatsCollector,
            mediaServerRegistry = wiring.mediaServerRegistry,
            librarySyncEvents = mergedLibrarySyncEvents,
        )
    metricsRuntime?.service?.let { statsCache.listener = it.statsCacheListener() }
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
        )
    val leaderElectionCoordinator =
        createLeaderElectionCoordinator(
            appConfig = appConfig,
            wiring = wiring,
            tautulliImportJobManager = tautulliImportJobManager,
            invalidateAllCaches = invalidateAllCaches,
            applicationProvider = { applicationRef.get() },
            leaderLockFactory = leaderLockFactory,
            onBeforeLeaderReady = { reconcileRollups("leader takeover") },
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
            tautulliImporterService = tautulliImporterService,
            analyticsServices = analyticsServices,
            metricsRuntime = metricsRuntime,
            mediaServerManagementService = mediaServerManagementService,
            tautulliImportJobManager = tautulliImportJobManager,
            leadershipState = leaderElectionCoordinator ?: LeadershipState.ALWAYS_LEADER,
            leaderElectionCoordinator = leaderElectionCoordinator,
            onApplicationCreated = { applicationRef.set(it) },
        )
    return ServerRuntime(
        server = server,
        wiring = wiring,
        authService = authService,
        statsCache = statsCache,
        mediaServerRepository = mediaServerRepository,
        metricsRuntime = metricsRuntime,
        tautulliImportJobManager = tautulliImportJobManager,
        oidcClient = oidcClient,
        leaderElectionCoordinator = leaderElectionCoordinator,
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
    tautulliImporterService: TautulliImporterService,
    analyticsServices: AnalyticsServices,
    metricsRuntime: MetricsRuntime?,
    mediaServerManagementService: MediaServerManagementService,
    tautulliImportJobManager: TautulliImportJobManager? = null,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    leaderElectionCoordinator: LeaderElectionCoordinator? = null,
    onApplicationCreated: (Application) -> Unit = {},
): EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> {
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
            tautulliImportJobManager = tautulliImportJobManager,
            wiring.plexOAuthHttpClient,
            wiring.jellyfinQuickConnectHttpClient,
            wiring.releaseCheckHttpClient,
            oidcClient,
            leaderElectionCoordinator = leaderElectionCoordinator,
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
            tautulliImporterService = tautulliImporterService,
            tautulliImportJobManager = tautulliImportJobManager,
            tautulliCompatService = wiring.tautulliCompatService,
            plexOAuthService = wiring.plexOAuthService,
            jellyfinQuickConnectService = wiring.jellyfinQuickConnectService,
            metricsService = metricsRuntime?.service,
            mediaServerRegistry = wiring.mediaServerRegistry,
            mediaServerManagementService = mediaServerManagementService,
            syncServerUsers = { serverId -> wiring.syncServices.syncUsersOf(serverId) },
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
    playbackHistoryRepository: PlaybackHistoryRepository,
    sessionRepository: ExposedAuthSessionRepository,
    emailLinker: EmailMediaUserLinker,
    accountRepository: AuthAccountRepository? = null,
    onExpiredSessionsCleaned: (Long) -> Unit = {},
    onAccountProfileChanged: (String) -> Unit = {},
    isCacheActive: () -> Boolean = { true },
    transactionRunner: DatabaseTransactionRunner = ExposedTransactionRunner(databaseHandle),
    refreshWrappedPatterns: (suspend () -> Either<MiruError, String>)? = null,
    refreshPersonalHighlights: (suspend () -> Either<MiruError, String>)? = null,
    statsCache: StatsResultCache? = null,
    libraryRepository: LibraryRepository =
        ExposedLibraryRepository(databaseHandle).let { repo ->
            if (statsCache != null) repo.invalidatingStats(statsCache) else repo
        },
): CoreServiceWiring {
    val (plexRuntimeManager, jellyfinRuntimeManager, mediaServerRegistry) =
        createMediaServerRuntimes(
            appConfig,
            databaseHandle,
            mediaServerRepository,
            userRepository,
            playbackHistoryRepository,
            transactionRunner,
        )
    val sectionAccessChecker =
        MediaSectionAccessChecker(
            libraryRepository = libraryRepository,
            adapter = plexRuntimeManager.adapter,
            adapterForServer = { sid -> mediaServerRegistry.adapterForServer(sid) },
        )
    val plexOAuthHttpClient = LazyCloseableHttpClient { createPlexHttpClient() }
    val plexOAuthService =
        createPlexOAuthService(appConfig, plexOAuthHttpClient, appVersion, mediaServerRepository, plexRuntimeManager)
    val jellyfinQuickConnectHttpClient = LazyCloseableHttpClient { createJellyfinHttpClient() }
    val jellyfinQuickConnectClient = JellyfinQuickConnectClient({ jellyfinQuickConnectHttpClient.client }, appVersion)
    val jellyfinQuickConnectService =
        createJellyfinQuickConnectService(appConfig, jellyfinQuickConnectClient, mediaServerRepository, jellyfinRuntimeManager)
    val artworkProxyService =
        createArtworkProxyService(
            plexRuntimeManager = plexRuntimeManager,
            userRepository = userRepository,
            libraryRepository = libraryRepository,
            sectionAccessChecker = sectionAccessChecker,
            mediaServerRegistry = mediaServerRegistry,
            authAccountRepository = accountRepository,
        )
    val activeSessionRepository = ExposedActiveSessionRepository(databaseHandle)
    val liveActiveSessionRepository =
        LiveActiveSessionRepository(
            delegate = activeSessionRepository,
            engines = mediaServerRegistry.runtimes.map { it.sessionEngine },
            mediaServerRepository = mediaServerRepository,
            useLiveEngines = isCacheActive,
        )
    val streamsAndUsersService =
        createStreamsAndUsersService(
            liveActiveSessionRepository,
            userRepository,
            playbackHistoryRepository,
            mediaServerRepository,
            mediaServerRegistry,
            accountRepository,
            onAccountProfileChanged,
            libraryRepository,
            transactionRunner,
        )
    val webhookBundle =
        createWebhookServices(
            databaseHandle, mediaServerRegistry, mediaServerRepository, userRepository,
            playbackHistoryRepository, appConfig, appVersion, accountRepository, isCacheActive,
        )
    val streamControlService =
        createStreamControlService(
            plexRuntimeManager,
            activeSessionRepository,
            userRepository,
            databaseHandle,
            appConfig,
            mediaServerRegistry,
            accountRepository,
            webhookBundle.rail,
        )
    val libraryQueryService =
        LibraryQueryService(
            libraryRepository = libraryRepository,
            mediaServerRepository = mediaServerRepository,
            statsCache = statsCache,
        )
    val mediaDetailsService =
        createMediaDetailsService(
            plexRuntimeManager,
            playbackHistoryRepository,
            libraryRepository,
            sectionAccessChecker,
            mediaServerRegistry,
            mediaServerRepository,
            userRepository,
            accountRepository,
        )
    val tautulliCompatService =
        createTautulliCompatService(playbackHistoryRepository, userRepository, libraryRepository, plexRuntimeManager, accountRepository)
    val (releaseCheckHttpClient, releaseCheckService) =
        createReleaseCheckServices(appConfig, appVersion, ExposedReleaseCheckStateRepository(databaseHandle))
    val syncServices =
        createSyncServices(
            plexRuntimeManager = plexRuntimeManager,
            libraryRepository = libraryRepository,
            userRepository = userRepository,
            streamControlService = streamControlService,
            webhookSourceRunner = webhookBundle.sourceRunner,
            webhookRail = webhookBundle.rail,
            webhookDispatcher = webhookBundle.dispatcher,
            webhookScope = webhookBundle.scope,
            webhookTargetRepository = webhookBundle.targetRepository,
            sessionRepository = sessionRepository,
            mediaServerRegistry = mediaServerRegistry,
            additionalRuntimes = listOf(jellyfinRuntimeManager),
            onExpiredSessionsCleaned = onExpiredSessionsCleaned,
            scheduledJobRepository = ExposedScheduledJobRepository(databaseHandle),
            refreshWrappedPatterns = refreshWrappedPatterns,
            refreshPersonalHighlights = refreshPersonalHighlights,
            releaseCheckService = releaseCheckService,
            onLibrarySynced = { sectionAccessChecker.invalidateCache() },
        ) {
            emailLinker.relinkAll().onLeft { error ->
                logger.warn("Linking SSO accounts by email after the user sync failed: {}", error.message)
            }
        }
    return CoreServiceWiring(
        plexRuntimeManager = plexRuntimeManager,
        jellyfinRuntimeManager = jellyfinRuntimeManager,
        mediaServerRegistry = mediaServerRegistry,
        libraryRepository = libraryRepository,
        plexOAuthHttpClient = plexOAuthHttpClient,
        plexOAuthService = plexOAuthService,
        jellyfinQuickConnectHttpClient = jellyfinQuickConnectHttpClient,
        jellyfinQuickConnectClient = jellyfinQuickConnectClient,
        jellyfinQuickConnectService = jellyfinQuickConnectService,
        artworkProxyService = artworkProxyService,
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
        encryptionKey = appConfig.security.encryptionKey,
        jellyfinRevokeApiKey = { baseUrl, apiKey, deviceId ->
            wiring.jellyfinQuickConnectClient.deleteApiKey(baseUrl, apiKey, apiKey, deviceId)
        },
        jellyfinDefaultDeviceId = appConfig.jellyfin.clientIdentifier ?: "miru",
        onServerDisconnected = { metricsRuntime?.service?.onServerDisconnected() },
        onServerRemoved = { serverId ->
            metricsRuntime?.service?.onServerRemoved(serverId)
            wiring.webhookBundle.targetRepository.invalidateCache()
            authService.invalidateAll()
        },
    )

@Suppress("LongParameterList")
private fun createMediaServerRuntimes(
    appConfig: AppConfig,
    databaseHandle: DatabaseHandle,
    mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    playbackHistoryRepository: PlaybackHistoryRepository,
    transactionRunner: DatabaseTransactionRunner = ExposedTransactionRunner(databaseHandle),
): Triple<PlexRuntimeManager, JellyfinRuntimeManager, MediaServerRegistry> {
    val plexRuntimeManager =
        PlexRuntimeManager(
            plexConfig = appConfig.plex,
            databaseHandle = databaseHandle,
            sessionConfig = appConfig.session,
            mediaServerRepository = mediaServerRepository,
            encryptionKey = appConfig.security.encryptionKey,
            userRepository = userRepository,
            playbackHistoryRepository = playbackHistoryRepository,
            transactionRunner = transactionRunner,
        )
    val jellyfinRuntimeManager =
        JellyfinRuntimeManager(
            jellyfinConfig = appConfig.jellyfin,
            databaseHandle = databaseHandle,
            sessionConfig = appConfig.session,
            mediaServerRepository = mediaServerRepository,
            encryptionKey = appConfig.security.encryptionKey,
            userRepository = userRepository,
            playbackHistoryRepository = playbackHistoryRepository,
            transactionRunner = transactionRunner,
        )
    val mediaServerRegistry =
        MediaServerRegistry(
            runtimes = listOf(plexRuntimeManager, jellyfinRuntimeManager),
            mediaServerRepository = mediaServerRepository,
            jellyfinConfig = appConfig.jellyfin,
            userRepository = userRepository,
        )
    return Triple(plexRuntimeManager, jellyfinRuntimeManager, mediaServerRegistry)
}

@Suppress("LongParameterList")
private fun createMediaDetailsService(
    plexRuntimeManager: PlexRuntimeManager,
    playbackHistoryRepository: PlaybackHistoryRepository,
    libraryRepository: LibraryRepository,
    sectionAccessChecker: MediaSectionAccessChecker,
    mediaServerRegistry: MediaServerRegistry,
    mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    authAccountRepository: AuthAccountRepository?,
): MediaDetailsService =
    MediaDetailsService(
        mediaServerAdapter = plexRuntimeManager.adapter,
        playbackHistoryRepository = playbackHistoryRepository,
        libraryRepository = libraryRepository,
        sectionAccessChecker = sectionAccessChecker,
        adapterForServer = { sid -> mediaServerRegistry.adapterForServer(sid) },
        allServerAdaptersProvider = { mediaServerRegistry.activeServerAdapters() },
        mediaServerRepository = mediaServerRepository,
        userRepository = userRepository,
        authAccountRepository = authAccountRepository,
    )

private fun createPlexOAuthService(
    appConfig: AppConfig,
    plexOAuthHttpClient: LazyCloseableHttpClient,
    appVersion: String,
    mediaServerRepository: MediaServerRepository,
    plexRuntimeManager: PlexRuntimeManager,
): PlexOAuthService =
    PlexOAuthService(
        plexConfig = appConfig.plex,
        oauthClient = PlexOAuthClient({ plexOAuthHttpClient.client }, appConfig.plex.plexTvBaseUrl, appVersion),
        mediaServerRepository = mediaServerRepository,
        runtimeManager = plexRuntimeManager,
        encryptionKey = appConfig.security.encryptionKey,
    )

private fun createJellyfinQuickConnectService(
    appConfig: AppConfig,
    jellyfinQuickConnectClient: JellyfinQuickConnectClient,
    mediaServerRepository: MediaServerRepository,
    jellyfinRuntimeManager: JellyfinRuntimeManager,
): JellyfinQuickConnectService =
    JellyfinQuickConnectService(
        jellyfinConfig = appConfig.jellyfin,
        encryptionKey = appConfig.security.encryptionKey,
        quickConnectClient = jellyfinQuickConnectClient,
        mediaServerRepository = mediaServerRepository,
        runtimeManager = jellyfinRuntimeManager,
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
    playbackHistoryRepository: PlaybackHistoryRepository,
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
    plexRuntimeManager: PlexRuntimeManager,
    userRepository: UserRepository,
    libraryRepository: LibraryRepository,
    sectionAccessChecker: MediaSectionAccessChecker,
    mediaServerRegistry: MediaServerRegistry? = null,
    authAccountRepository: AuthAccountRepository? = null,
): ArtworkProxyService =
    ArtworkProxyService(
        adapter = plexRuntimeManager.adapter,
        userRepository = userRepository,
        plexBaseUrlProvider = { plexRuntimeManager.currentBaseUrl() },
        libraryRepository = libraryRepository,
        sectionAccessChecker = sectionAccessChecker,
        adapterForServer = mediaServerRegistry?.let { reg -> { sid -> reg.adapterForServer(sid) } },
        allServerAdaptersProvider = mediaServerRegistry?.let { reg -> { reg.activeServerAdapters() } },
        serverBaseUrlsProvider = mediaServerRegistry?.let { reg -> { reg.configuredBaseUrls() } },
        authAccountRepository = authAccountRepository,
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
): () -> Unit =
    {
        authService.invalidateAll()
        statsCache.invalidate()
        mediaServerRepository.invalidateCache()
        webhookTargetRepository.invalidateCache()
        liveActiveSessionRepository.invalidateCache()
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
): LeaderElectionCoordinator? {
    if (!appConfig.leaderElection.enabled) {
        return null
    }
    val pgConfig =
        requireNotNull(appConfig.database as? DatabaseConfig.Postgres) {
            "Leader election requires DB_ENGINE=postgres"
        }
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
                tautulliImportJobManager = tautulliImportJobManager,
            )
        },
        onLeadershipLost = {
            applicationProvider()?.cancelSseStreams()
            invalidateAllCaches()
            val tasks =
                buildLeaderShutdownTasks(
                    syncServices = wiring.syncServices,
                    realtimes = listOf(wiring.mediaServerRegistry),
                    tautulliImportJobManager = tautulliImportJobManager,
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
    playbackHistoryRepository: PlaybackHistoryRepository,
    mediaServerRepository: MediaServerRepository,
    mediaServerRegistry: MediaServerRegistry,
    authAccountRepository: AuthAccountRepository? = null,
    onAccountProfileChanged: (String) -> Unit = {},
    libraryRepository: LibraryRepository? = null,
    transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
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
    )

@Suppress("LongParameterList")
private fun createStreamControlService(
    plexRuntimeManager: PlexRuntimeManager,
    activeSessionRepository: ExposedActiveSessionRepository,
    userRepository: UserRepository,
    databaseHandle: DatabaseHandle,
    appConfig: AppConfig,
    mediaServerRegistry: MediaServerRegistry,
    authAccountRepository: AuthAccountRepository?,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
): StreamControlService =
    StreamControlService(
        adapter = plexRuntimeManager.adapter,
        activeSessionRepository = activeSessionRepository,
        userRepository = userRepository,
        guardrailRuleRepository = ExposedGuardrailRuleRepository(databaseHandle),
        auditRepository = ExposedStreamTerminationAuditRepository(databaseHandle),
        guardrailsConfig = appConfig.guardrails,
        adapterForServer = { sid -> mediaServerRegistry.adapterForServer(sid) },
        authAccountRepository = authAccountRepository,
        webhookEmitter = webhookEmitter,
    )

internal data class SyncServices(
    val libraryCollectorScope: CoroutineScope,
    val libraryStatsCollector: LibraryStatsCollector,
    val additionalLibraryCollectors: List<LibraryStatsCollector> = emptyList(),
    val userSyncScope: CoroutineScope,
    val mediaUserSyncService: MediaUserSyncService,
    val additionalUserSyncServices: List<MediaUserSyncService> = emptyList(),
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
    val compositeLibrarySyncTrigger: LibrarySyncTrigger = libraryStatsCollector,
) {
    /** Re-syncs the users of the media server [serverId] now, logging (not failing on) upstream errors. */
    suspend fun syncUsersOf(serverId: String) {
        for (userSync in listOf(mediaUserSyncService) + additionalUserSyncServices) {
            val served =
                userSync.syncIfServes(serverId).fold(
                    ifLeft = { error ->
                        logger.warn("On-demand user sync failed: {}", error.message)
                        false
                    },
                    ifRight = { it },
                )
            if (served) return
        }
    }
}

@Suppress("LongParameterList", "LongMethod")
internal fun createSyncServices(
    plexRuntimeManager: PlexRuntimeManager,
    libraryRepository: app.hononeko.miru.persistence.repository.LibraryRepository,
    userRepository: app.hononeko.miru.persistence.repository.UserRepository,
    streamControlService: StreamControlService? = null,
    webhookSourceRunner: WebhookSourceRunner? = null,
    webhookRail: WebhookRail? = null,
    webhookDispatcher: WebhookDispatcher? = null,
    webhookScope: CoroutineScope? = null,
    webhookTargetRepository: WebhookTargetRepository? = null,
    sessionRepository: AuthSessionRepository? = null,
    mediaServerRegistry: MediaServerRegistry? = null,
    additionalRuntimes: List<ManagedMediaServerRuntime> = emptyList(),
    onExpiredSessionsCleaned: (Long) -> Unit = {},
    scheduledJobRepository: ScheduledJobRepository? = null,
    refreshWrappedPatterns: (suspend () -> Either<MiruError, String>)? = null,
    refreshPersonalHighlights: (suspend () -> Either<MiruError, String>)? = null,
    releaseCheckService: ReleaseCheckService? = null,
    onLibrarySynced: (suspend () -> Unit)? = null,
    afterUserSync: suspend () -> Unit = {},
): SyncServices {
    val webhookEmitter: WebhookEmitter = webhookRail ?: WebhookEmitter.Noop
    val enablePeriodicLoops = scheduledJobRepository == null
    val libraryCollectorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("library-stats-collector"))
    val libraryStatsCollector =
        LibraryStatsCollector(
            adapter = plexRuntimeManager.adapter,
            serverIdProvider = plexRuntimeManager.serverIdProvider,
            libraryRepository = libraryRepository,
            scope = libraryCollectorScope,
            webhookEmitter = webhookEmitter,
            enablePeriodicLoop = enablePeriodicLoops,
            onLibrarySynced = onLibrarySynced,
        )
    val userSyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("media-user-sync"))
    val mediaUserSyncService =
        MediaUserSyncService(
            adapter = plexRuntimeManager.adapter,
            serverIdProvider = plexRuntimeManager.serverIdProvider,
            userRepository = userRepository,
            scope = userSyncScope,
            onUsersSynced = afterUserSync,
            webhookEmitter = webhookEmitter,
            enablePeriodicLoop = enablePeriodicLoops,
        )

    val extraCollectors = mutableListOf<Pair<ManagedMediaServerRuntime, LibraryStatsCollector>>()
    val extraUserSyncs = mutableListOf<Pair<ManagedMediaServerRuntime, MediaUserSyncService>>()
    for (runtime in additionalRuntimes) {
        val collector =
            LibraryStatsCollector(
                adapter = runtime.adapter,
                serverIdProvider = runtime.serverIdProvider,
                libraryRepository = libraryRepository,
                scope = libraryCollectorScope,
                webhookEmitter = webhookEmitter,
                enablePeriodicLoop = enablePeriodicLoops,
                onLibrarySynced = onLibrarySynced,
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
        runtime.setOnReloadLibrarySync {
            collector.syncInitial().onLeft { error ->
                logger.warn("Post-reload library sync ({}) failed: {}", runtime.serverType, error.message)
            }
            userSync.syncOnce().onLeft { error ->
                logger.warn("Post-reload user sync ({}) failed: {}", runtime.serverType, error.message)
            }
        }
        extraCollectors += runtime to collector
        extraUserSyncs += runtime to userSync
    }

    val guardrailScope =
        streamControlService?.let {
            CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("stream-guardrail-runner"))
        }
    val streamGuardrailRunner =
        if (streamControlService != null && guardrailScope != null) {
            if (mediaServerRegistry != null) {
                StreamGuardrailRunner(
                    sessionEvents = mediaServerRegistry.sessionEvents,
                    currentSessionsProvider = { mediaServerRegistry.currentSessions() },
                    streamControlService = streamControlService,
                    scope = guardrailScope,
                )
            } else {
                StreamGuardrailRunner(
                    sessionEngine = plexRuntimeManager.sessionEngine,
                    streamControlService = streamControlService,
                    scope = guardrailScope,
                )
            }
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
    plexRuntimeManager.setOnReloadLibrarySync {
        libraryStatsCollector.syncInitial().onLeft { error ->
            logger.warn("Post-reload library sync failed: {}", error.message)
        }
        mediaUserSyncService.syncOnce().onLeft { error ->
            logger.warn("Post-reload user sync failed: {}", error.message)
        }
    }

    val runtimeCollectorPairs: List<Pair<ManagedMediaServerRuntime, LibraryStatsCollector>> =
        listOf(plexRuntimeManager to libraryStatsCollector) + extraCollectors
    val runtimeUserSyncPairs: List<Pair<ManagedMediaServerRuntime, MediaUserSyncService>> =
        listOf(plexRuntimeManager to mediaUserSyncService) + extraUserSyncs
    mediaServerRegistry?.bindScheduledSyncActions(
        deepLibraryScanAll = { runDeepLibraryScanAcrossServers(runtimeCollectorPairs) },
        libraryAccessSyncAll = { runLibraryAccessSyncAcrossServers(runtimeCollectorPairs) },
        userSyncAll = { runUserSyncAcrossServers(runtimeUserSyncPairs) },
        libraryMetadataEnrichAll = { runLibraryMetadataEnrichAcrossServers(runtimeCollectorPairs) },
    )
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
    val compositeLibrarySyncTrigger =
        createCompositeLibrarySyncTrigger(runtimeCollectorPairs)

    return SyncServices(
        libraryCollectorScope = libraryCollectorScope,
        libraryStatsCollector = libraryStatsCollector,
        additionalLibraryCollectors = extraCollectors.map { it.second },
        userSyncScope = userSyncScope,
        mediaUserSyncService = mediaUserSyncService,
        additionalUserSyncServices = extraUserSyncs.map { it.second },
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
        compositeLibrarySyncTrigger = compositeLibrarySyncTrigger,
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
    plexRuntimeManager: PlexRuntimeManager,
    libraryRepository: app.hononeko.miru.persistence.repository.LibraryRepository,
    mediaServerRepository: app.hononeko.miru.persistence.repository.MediaServerRepository,
    libraryStatsCollector: LibraryStatsCollector,
    mediaServerRegistry: MediaServerRegistry? = null,
    librarySyncEvents: Flow<LibrarySyncSummary> = libraryStatsCollector.syncEvents,
): MetricsRuntime? {
    if (!appConfig.metrics.enabled) return null
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("miru-metrics"))
    val service =
        MiruMetricsService(
            sessionEvents = mediaServerRegistry?.sessionEvents ?: plexRuntimeManager.sessionEngine.sessionEvents,
            activeSessionsProvider = {
                mediaServerRegistry?.currentSessions() ?: plexRuntimeManager.sessionEngine.currentSessions()
            },
            librarySectionsProvider = { libraryRepository.findAllSections() },
            librarySyncEvents = librarySyncEvents,
            websocketConnected = plexRuntimeManager.websocketConnected,
            websocketReconnected = plexRuntimeManager.websocketReconnected,
            serverNameByIdProvider = { serverId ->
                mediaServerRepository.findById(serverId).getOrNull()?.name
            },
            activeWebsocketServerLabelProvider = {
                plexRuntimeManager.currentServerName() ?: mediaServerRegistry?.currentDefaultServerName()
            },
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

internal fun createCompositeLibrarySyncTrigger(
    collectors: List<Pair<ManagedMediaServerRuntime, LibraryStatsCollector>>,
): LibrarySyncTrigger =
    object : LibrarySyncTrigger {
        override suspend fun triggerSync(
            deep: Boolean,
            sectionKey: String?,
        ): arrow.core.Either<MiruError, LibrarySyncSummary> =
            triggerSync(deep = deep, sectionKey = sectionKey, serverId = null)

        override suspend fun triggerSync(
            deep: Boolean,
            sectionKey: String?,
            serverId: String?,
        ): arrow.core.Either<MiruError, LibrarySyncSummary> {
            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            if (normalizedServerId != null) {
                val match =
                    collectors.firstOrNull { (runtime, _) ->
                        runtime.isConfigured() &&
                            (runtime.cachedServerIdOrNull() == normalizedServerId ||
                                runtime.serverIdProvider().getOrNull() == normalizedServerId)
                    }
                        ?: return arrow.core.Either.Left(
                            MiruError.NotFound(resource = "Media server", id = normalizedServerId),
                        )
                return match.second.triggerSync(deep = deep, sectionKey = sectionKey)
            }

            val active = collectors.filter { (runtime, _) -> runtime.isConfigured() }
            if (active.isEmpty()) {
                return collectors.first().second.triggerSync(deep = deep, sectionKey = sectionKey)
            }
            val results = active.map { (_, collector) -> collector.triggerSync(deep = deep, sectionKey = sectionKey) }
            if (results.size == 1) return results.first()

            val successes = results.mapNotNull { it.getOrNull() }
            if (successes.isEmpty()) return results.first()
            return arrow.core.Either.Right(
                LibrarySyncSummary(
                    mode = if (deep) LibrarySyncMode.DEEP else LibrarySyncMode.FAST,
                    syncedSections = successes.sumOf { it.syncedSections },
                    failedSections = successes.sumOf { it.failedSections },
                    totalItemsSynced = successes.sumOf { it.totalItemsSynced },
                    snapshotsCreated = successes.sumOf { it.snapshotsCreated },
                    prunedItems = successes.sumOf { it.prunedItems },
                    syncedAtMs = successes.maxOf { it.syncedAtMs },
                ),
            )
        }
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
    userPreferencesRepository: ExposedUserPreferencesRepository = ExposedUserPreferencesRepository(databaseHandle),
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
    tautulliCompatService: TautulliCompatService? = null,
    plexOAuthService: PlexOAuthService? = null,
    jellyfinQuickConnectService: JellyfinQuickConnectService? = null,
    authRateLimiter: AuthRateLimiter = AuthRateLimiter(config.auth.rateLimit),
    metricsService: MiruMetricsService? = null,
    mediaServerRegistry: MediaServerRegistry? = null,
    mediaServerManagementService: MediaServerManagementService? = null,
    syncServerUsers: (suspend (serverId: String) -> Unit)? = null,
    tautulliMaxUploadBytes: Long = MAX_TAUTULLI_UPLOAD_BYTES,
    tautulliTempDir: Path? = null,
    jsonMaxBodyBytes: Long = DEFAULT_JSON_BODY_LIMIT_BYTES,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    releaseCheckService: ReleaseCheckService? = null,
    scheduledJobService: ScheduledJobService? = null,
) {
    val effectiveImportJobManager =
        tautulliImportJobManager
            ?: tautulliImporterService?.let { service ->
                TautulliImportJobManager(
                    tautulliImporterService = service,
                    stagingDir = resolveTautulliImportStagingDir(config),
                    maxUncompressedBytes = config.tautulliImport.maxUploadBytes,
                    watchedThresholdPercent = config.session.watchedThresholdPercent,
                )
            }
    if (tautulliImportJobManager == null && effectiveImportJobManager != null) {
        monitor.subscribe(ApplicationStopping) {
            runBlocking {
                effectiveImportJobManager.stop()
            }
        }
    }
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
                tautulliImporterService = tautulliImporterService,
                tautulliImportJobManager = effectiveImportJobManager,
                tautulliCompatService = tautulliCompatService,
                plexOAuthService = plexOAuthService,
                jellyfinQuickConnectService = jellyfinQuickConnectService,
                authRateLimiter = authRateLimiter,
                mediaServerRegistry = mediaServerRegistry,
                mediaServerManagementService = mediaServerManagementService,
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
    tautulliImporterService: TautulliImporterService?,
    tautulliImportJobManager: TautulliImportJobManager?,
    tautulliCompatService: TautulliCompatService?,
    plexOAuthService: PlexOAuthService?,
    jellyfinQuickConnectService: JellyfinQuickConnectService?,
    authRateLimiter: AuthRateLimiter,
    mediaServerRegistry: MediaServerRegistry?,
    mediaServerManagementService: MediaServerManagementService?,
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
    if (mediaServerRegistry != null) {
        serverRoutes(
            mediaServerRegistry = mediaServerRegistry,
            mediaServerManagementService = mediaServerManagementService,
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
    if (tautulliImporterService != null) {
        adminImportRoutes(
            tautulliImporterService = tautulliImporterService,
            watchedThresholdPercent = config.session.watchedThresholdPercent,
            maxUploadBytes = tautulliMaxUploadBytes,
            tautulliImportJobManager = tautulliImportJobManager,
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
