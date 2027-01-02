package app.hononeko.miru

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.http.HardenedHttpClientFactory
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.jellyfin.JellyfinSelfLinkVerificationProvider
import app.hononeko.miru.adapter.plex.PlexOAuthClient
import app.hononeko.miru.adapter.plex.PlexSelfLinkVerificationProvider
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.silo.SiloSelfLinkVerificationProvider
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.PersonalHighlightsSnapshotRepository
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRepository
import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.analytics.service.AnalyticsServices
import app.hononeko.miru.analytics.service.HistoryQueryService
import app.hononeko.miru.analytics.service.PersonalHighlightsService
import app.hononeko.miru.analytics.service.StatsOverviewService
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.analytics.service.WrappedPatternsService
import app.hononeko.miru.analytics.service.WrappedStatsService
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.artwork.ArtworkCacheTierStats
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.service.SessionCleanupService
import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.backup.S3BackupClient
import app.hononeko.miru.backup.UnsupportedDatabaseBackupSnapshotPort
import app.hononeko.miru.backup.client.JdkHttpS3BackupClient
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.BackupConfig
import app.hononeko.miru.config.BackupDirResolution
import app.hononeko.miru.config.resolveBackupDir
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.createDedicatedMetricsServer
import app.hononeko.miru.library.collector.LibraryStatsCollector
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.metrics.MiruMetricsService
import app.hononeko.miru.metrics.MiruMetricsTelemetry
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.SqliteDatabaseBackupSnapshotPort
import app.hononeko.miru.persistence.exposed.ExposedBackupS3ConfigRepository
import app.hononeko.miru.persistence.exposed.ExposedBackupSettingsRepository
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.ScheduledJobRunRecord
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import app.hononeko.miru.persistence.repository.BackupS3ConfigRepository
import app.hononeko.miru.persistence.repository.BackupSettingsRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ScheduledJobRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.WebhookTargetRepository
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.scheduler.engine.ScheduledJobService
import app.hononeko.miru.scheduler.builtin.createBuiltInScheduledJobDefinitions
import app.hononeko.miru.service.DatabaseBackupService
import app.hononeko.miru.library.LibrarySyncTrigger
import app.hononeko.miru.service.MediaServerOnboardingService
import app.hononeko.miru.identity.MediaUserIdentityCache
import app.hononeko.miru.adapter.runtime.MediaUserSyncService
import app.hononeko.miru.service.PlexOAuthService
import app.hononeko.miru.service.ReleaseCheckService
import app.hononeko.miru.service.SelfServiceMediaLinkService
import app.hononeko.miru.service.StreamControlService
import app.hononeko.miru.service.StreamGuardrailRunner
import app.hononeko.miru.service.TautulliCompatService
import app.hononeko.miru.service.VersionTelemetryService
import app.hononeko.miru.session.LiveActiveSessionRepository
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.engine.WebhookRail
import app.hononeko.miru.webhook.engine.WebhookSourceRunner
import app.hononeko.miru.webhook.delivery.WebhookDispatcher
import arrow.core.Either
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.netty.NettyApplicationEngine
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import org.slf4j.LoggerFactory

private val serviceFactoryLogger = LoggerFactory.getLogger("app.hononeko.miru.ServiceFactories")

/*
 * Shared service and runtime-component factories used by Miru's composition root and focused
 * integration tests, kept apart from Application.kt's startup wiring.
 */

internal fun createTautulliCompatService(
    playbackHistoryRepository: HistoryReadRepository,
    userRepository: UserRepository,
    libraryRepository: LibraryRepository,
    mediaServerRepository: MediaServerRepository,
    mediaServerRegistry: MediaServerRegistry,
    authAccountRepository: AuthAccountRepository?,
    activeSessionRepository: ActiveSessionRepository? = null,
): TautulliCompatService =
    TautulliCompatService(
        playbackHistoryRepository = playbackHistoryRepository,
        userRepository = userRepository,
        libraryRepository = libraryRepository,
        mediaServerRepository = mediaServerRepository,
        adapterResolver = mediaServerRegistry,
        authAccountRepository = authAccountRepository,
        activeSessionRepository = activeSessionRepository,
        liveTechnicalProvider = { mediaServerRegistry.currentLiveTechnical() },
        featurePolicy = mediaServerRegistry.featurePolicy,
    )

@Suppress("LongParameterList")
internal fun createAnalyticsServices(
    historyReadRepository: HistoryReadRepository,
    analyticsQueryRepository: AnalyticsQueryRepository,
    userRepository: UserRepository,
    mediaServerRepository: MediaServerRepository? = null,
    accountRepository: AuthAccountRepository? = null,
    statsCache: StatsResultCache? = null,
    libraryRepository: LibraryRepository? = null,
    transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    userPreferencesRepository: UserPreferencesRepository? = null,
    wrappedSnapshotRepository: WrappedSnapshotRepository? = null,
    wrappedPatternsService: WrappedPatternsService? = null,
    personalHighlightsSnapshotRepository: PersonalHighlightsSnapshotRepository? = null,
    personalHighlightsService: PersonalHighlightsService? = null,
    identityCache: MediaUserIdentityCache? = null,
    clock: () -> Long = System::currentTimeMillis,
    readBulkhead: AnalyticsReadBulkhead? = statsCache?.readBulkhead,
    analyticsTelemetry: AnalyticsQueryTelemetry? = statsCache?.analyticsTelemetry,
    adapterResolverProvider: () -> ServerAdapterResolver? = { null },
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
): AnalyticsServices =
    AnalyticsServices(
        history =
            HistoryQueryService(
                historyReadRepository = historyReadRepository,
                analyticsQueryRepository = analyticsQueryRepository,
                userRepository = userRepository,
                mediaServerRepository = mediaServerRepository,
                authAccountRepository = accountRepository,
                libraryRepository = libraryRepository,
                transactionRunner = transactionRunner,
                identityCache = identityCache,
                analyticsTelemetry = analyticsTelemetry,
                adapterResolverProvider = adapterResolverProvider,
            ),
        statsOverview =
            StatsOverviewService(
                analyticsQueryRepository = analyticsQueryRepository,
                userRepository = userRepository,
                clock = clock,
                authAccountRepository = accountRepository,
                statsCache = statsCache,
                libraryRepository = libraryRepository,
                watchedThresholdPercent = watchedThresholdPercent,
                userPreferencesRepository = userPreferencesRepository,
                transactionRunner = transactionRunner,
                readBulkhead = readBulkhead,
                analyticsTelemetry = analyticsTelemetry,
                mediaServerRepository = mediaServerRepository,
                featurePolicy = featurePolicy,
                capabilitiesForServer = { sid ->
                    adapterResolverProvider()?.capabilitiesForServer(sid) ?: MediaServerCapabilities.FULL
                },
            ),
        wrapped =
            WrappedStatsService(
                analyticsQueryRepository = analyticsQueryRepository,
                userRepository = userRepository,
                clock = clock,
                authAccountRepository = accountRepository,
                statsCache = statsCache,
                libraryRepository = libraryRepository,
                watchedThresholdPercent = watchedThresholdPercent,
                userPreferencesRepository = userPreferencesRepository,
                wrappedSnapshotRepository = wrappedSnapshotRepository,
                readBulkhead = readBulkhead,
                analyticsTelemetry = analyticsTelemetry,
                mediaServerRepository = mediaServerRepository,
                featurePolicy = featurePolicy,
                wrappedPatternsService =
                    wrappedPatternsService ?: WrappedPatternsService(
                        analyticsQueryRepository = analyticsQueryRepository,
                        wrappedSnapshotRepository = wrappedSnapshotRepository,
                        authAccountRepository = accountRepository,
                        userPreferencesRepository = userPreferencesRepository,
                        libraryRepository = libraryRepository,
                        clock = clock,
                        watchedThresholdPercent = watchedThresholdPercent,
                        readBulkhead = readBulkhead,
                    ),
            ),
        personalHighlights =
            personalHighlightsService ?: PersonalHighlightsService(
                analyticsQueryRepository = analyticsQueryRepository,
                snapshotRepository = personalHighlightsSnapshotRepository,
                authAccountRepository = accountRepository,
                userPreferencesRepository = userPreferencesRepository,
                libraryRepository = libraryRepository,
                clock = clock,
                watchedThresholdPercent = watchedThresholdPercent,
                readBulkhead = readBulkhead,
                analyticsTelemetry = analyticsTelemetry,
            ),
    )

@Suppress("LongParameterList")
internal fun createAnalyticsServices(
    playbackHistoryRepository: PlaybackHistoryRepository,
    userRepository: UserRepository,
    mediaServerRepository: MediaServerRepository? = null,
    accountRepository: AuthAccountRepository? = null,
    statsCache: StatsResultCache? = null,
    libraryRepository: LibraryRepository? = null,
    transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    userPreferencesRepository: UserPreferencesRepository? = null,
    analyticsQueryRepository: AnalyticsQueryRepository = playbackHistoryRepository,
    wrappedSnapshotRepository: WrappedSnapshotRepository? = null,
    wrappedPatternsService: WrappedPatternsService? = null,
    personalHighlightsSnapshotRepository: PersonalHighlightsSnapshotRepository? = null,
    personalHighlightsService: PersonalHighlightsService? = null,
    identityCache: MediaUserIdentityCache? = null,
    clock: () -> Long = System::currentTimeMillis,
    adapterResolverProvider: () -> ServerAdapterResolver? = { null },
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
): AnalyticsServices =
    createAnalyticsServices(
        historyReadRepository = playbackHistoryRepository,
        analyticsQueryRepository = analyticsQueryRepository,
        userRepository = userRepository,
        mediaServerRepository = mediaServerRepository,
        accountRepository = accountRepository,
        statsCache = statsCache,
        libraryRepository = libraryRepository,
        transactionRunner = transactionRunner,
        watchedThresholdPercent = watchedThresholdPercent,
        userPreferencesRepository = userPreferencesRepository,
        wrappedSnapshotRepository = wrappedSnapshotRepository,
        wrappedPatternsService = wrappedPatternsService,
        personalHighlightsSnapshotRepository = personalHighlightsSnapshotRepository,
        personalHighlightsService = personalHighlightsService,
        identityCache = identityCache,
        clock = clock,
        adapterResolverProvider = adapterResolverProvider,
        featurePolicy = featurePolicy,
    )

internal data class LegacyMusicDataPresence(
    val artistLibrarySectionCount: Int,
    val hasTrackHistory: Boolean,
) {
    val hasLegacyMusicData: Boolean
        get() = artistLibrarySectionCount > 0 || hasTrackHistory
}

internal suspend fun warnIfLegacyMusicDataPresent(
    libraryRepository: LibraryRepository,
    historyReadRepository: HistoryReadRepository,
    log: org.slf4j.Logger = serviceFactoryLogger,
): LegacyMusicDataPresence {
    val artistSectionCount =
        libraryRepository
            .findAllSections()
            .fold(
                ifLeft = { err ->
                    log.debug("Skipped startup music library detection check: {}", err.message)
                    0
                },
                ifRight = { sections ->
                    sections.count { it.sectionType.equals("artist", ignoreCase = true) }
                },
            )
    val hasTrackHistory =
        historyReadRepository
            .query(
                HistoryFilter(
                    mediaTypes = setOf("track"),
                    limit = 1,
                    includeTotal = false,
                ),
            ).fold(
                ifLeft = { err ->
                    log.debug("Skipped startup music history detection check: {}", err.message)
                    false
                },
                ifRight = { page -> page.items.isNotEmpty() },
            )
    val presence =
        LegacyMusicDataPresence(
            artistLibrarySectionCount = artistSectionCount,
            hasTrackHistory = hasTrackHistory,
        )
    if (presence.hasLegacyMusicData) {
        log.warn(
            "Music tracking is disabled (ENABLE_MUSIC=false), but existing music data was detected in the database " +
                "(artistLibrarySections={}, hasTrackHistory={}). Existing music libraries and playback history are " +
                "preserved; set ENABLE_MUSIC=true to resume music tracking across Plex, Jellyfin, Silo, and dedicated music servers.",
            presence.artistLibrarySectionCount,
            presence.hasTrackHistory,
        )
    }
    return presence
}

internal fun createPlexOAuthClient(
    appConfig: AppConfig,
    plexOAuthHttpClient: LazyCloseableHttpClient,
    mediaServerHttpEngine: SharedMediaServerHttpEngine,
    appVersion: String,
): PlexOAuthClient =
    PlexOAuthClient(
        httpClientProvider = { plexOAuthHttpClient.client },
        plexTvBaseUrl = appConfig.mediaServers.plexTvBaseUrl,
        appVersion = appVersion,
        identityHttpClientFactory = { targetBaseUrl ->
            createPlexHttpClient(
                engine = mediaServerHttpEngine.engine,
                allowedOrigins = setOfNotNull(ServerOrigin.fromHttpUrl(targetBaseUrl)),
            )
        },
    )

internal fun createPlexOAuthService(
    appConfig: AppConfig,
    plexOAuthHttpClient: LazyCloseableHttpClient,
    mediaServerHttpEngine: SharedMediaServerHttpEngine,
    appVersion: String,
    onboardingService: MediaServerOnboardingService,
    probeRateLimiter: AdminProbeRateLimiter,
    oauthClient: PlexOAuthClient =
        createPlexOAuthClient(
            appConfig = appConfig,
            plexOAuthHttpClient = plexOAuthHttpClient,
            mediaServerHttpEngine = mediaServerHttpEngine,
            appVersion = appVersion,
        ),
): PlexOAuthService =
    PlexOAuthService(
        oauthClient = oauthClient,
        onboarding = onboardingService,
        probeRateLimiter = probeRateLimiter,
    )

internal fun createSelfServiceMediaLinkService(
    appConfig: AppConfig,
    persistenceRuntime: app.hononeko.miru.runtime.PersistenceRuntime,
    authRuntime: app.hononeko.miru.runtime.AuthRuntime,
    analyticsRuntime: app.hononeko.miru.runtime.AnalyticsRuntime,
    mediaInfrastructure: app.hononeko.miru.runtime.MediaServerInfrastructure,
    plexOAuthClient: PlexOAuthClient,
): SelfServiceMediaLinkService {
    val mediaServerRegistry = mediaInfrastructure.mediaServerRegistry
    return SelfServiceMediaLinkService(
        mediaServerRepository = persistenceRuntime.mediaServerRepository,
        mediaServerRegistry = mediaServerRegistry,
        userRepository = persistenceRuntime.userRepository,
        accountRepository = persistenceRuntime.accountRepository,
        providers =
            listOf(
                JellyfinSelfLinkVerificationProvider(mediaInfrastructure.jellyfinQuickConnectClient),
                PlexSelfLinkVerificationProvider(
                    oauthClient = plexOAuthClient,
                    sessionSecret = appConfig.auth.sessionSecret,
                    plexTvBaseUrl = appConfig.mediaServers.plexTvBaseUrl,
                ),
                SiloSelfLinkVerificationProvider(mediaInfrastructure.siloDeviceLoginClient),
            ),
        syncServerUsers = { serverId -> mediaServerRegistry.syncUsersOf(serverId) },
        onAccountLinksChanged = { accountId ->
            authRuntime.authService.invalidateAccount(accountId)
            persistenceRuntime.identityCache.invalidate()
            analyticsRuntime.invalidateCaches()
        },
        onInitialLinks = { accountId ->
            authRuntime.profileAutoImporter?.onInitialLinks(accountId)
        },
    )
}

@Suppress("LongParameterList")
internal fun createMediaServerManagementService(
    appConfig: AppConfig,
    mediaInfrastructure: app.hononeko.miru.runtime.MediaServerInfrastructure,
    mediaServerStatusService: app.hononeko.miru.service.MediaServerStatusService,
    webhookBundle: app.hononeko.miru.runtime.WebhookServicesBundle,
    mediaServerRepository: MediaServerRepository,
    mediaRequestRepository: app.hononeko.miru.persistence.repository.MediaRequestRepository,
    inboundWebhookService: app.hononeko.miru.service.InboundWebhookService,
    serverInboundWebhookService: app.hononeko.miru.service.ServerInboundWebhookService,
    serverCompanionPluginService: app.hononeko.miru.service.ServerCompanionPluginService,
    metricsRuntime: MetricsRuntime?,
    authRuntime: app.hononeko.miru.runtime.AuthRuntime,
    selfLinkCapabilityChecker: suspend (MediaServerRecord) -> String? = { null },
    onSelfLinkingDisabled: suspend (String) -> Unit = {},
): app.hononeko.miru.service.MediaServerManagementService =
    app.hononeko.miru.service.MediaServerManagementService(
        mediaServerRegistry = mediaInfrastructure.mediaServerRegistry,
        mediaServerRepository = mediaServerRepository,
        mediaServerStatusService = mediaServerStatusService,
        encryptionKey = appConfig.security.encryptionKey,
        onBeforeServerDisconnected = { serverType, serverId ->
            serverInboundWebhookService.cleanupAutoConfiguredWebhooksForDisconnect(serverType, serverId)
            serverCompanionPluginService.cleanupCompanionPairingForDisconnect(serverType, serverId)
        },
        onServerDisconnected = { serverId ->
            onSelfLinkingDisabled(serverId)
            webhookBundle.sourceRunner.onServerDisconnected(serverId)
            metricsRuntime?.service?.onServerDisconnected(serverId)
        },
        onServerRemoved = { serverId ->
            onSelfLinkingDisabled(serverId)
            webhookBundle.sourceRunner.onServerDisconnected(serverId)
            metricsRuntime?.service?.onServerRemoved(serverId)
            webhookBundle.targetRepository.invalidateCache()
            mediaInfrastructure.sectionAccessChecker.invalidateCache()
            authRuntime.authService.invalidateAll()
        },
        onServerRemovedWithType = { serverType, serverId ->
            inboundWebhookService
                .deleteEndpointsBySource(serverType, serverId)
                .onLeft { err ->
                    serviceFactoryLogger.warn(
                        "Failed cleaning up inbound webhook endpoints for removed server {}:{}: {}",
                        serverType,
                        serverId,
                        err.message,
                    )
                }
        },
        onExternalUrlCleared = { serverId ->
            mediaRequestRepository
                .clearViewerExternalUrlByServerId(serverId, System.currentTimeMillis())
                .onLeft { err ->
                    serviceFactoryLogger.warn(
                        "Failed to reset viewer external URL opt-in for server {}: {}",
                        serverId,
                        err.message,
                    )
                }
        },
        selfLinkCapabilityChecker = selfLinkCapabilityChecker,
        onSelfLinkingDisabled = onSelfLinkingDisabled,
    )

internal fun createStreamsAndUsersService(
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
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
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
        onDiscardIgnoredUserSessions = { serverId, userId ->
            val runtime = mediaServerRegistry.runtimeForServerId(serverId)
            if (runtime != null) {
                runtime.discardIgnoredUserSessions(serverId, setOf(userId))
            } else {
                activeSessionRepository.deleteByServerAndUsers(serverId, setOf(userId)).also {
                    (activeSessionRepository as? LiveActiveSessionRepository)?.invalidateCache()
                }
            }
        },
        onClearSuppressedIgnoredSessions = { serverId ->
            mediaServerRegistry.clearSuppressedIgnoredSessions(serverId)
        },
        featurePolicy = featurePolicy,
    )

internal fun createS3BackupClient(
    policy: OutboundIpPolicy = OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK,
): JdkHttpS3BackupClient =
    JdkHttpS3BackupClient(
        okHttpClient =
            HardenedHttpClientFactory.createOkHttpClient(
                policy = policy,
                targetLabel = "S3 endpoint",
                fieldName = "endpoint",
                provider = "s3",
                connectTimeoutMs = 15_000L,
            ),
        ownsHttpClient = true,
    )

internal fun createDatabaseBackupService(
    appConfig: AppConfig,
    appVersion: String,
    databaseHandle: DatabaseHandle,
    settingsRepository: BackupSettingsRepository? = ExposedBackupSettingsRepository(databaseHandle),
    s3ConfigRepository: BackupS3ConfigRepository? = ExposedBackupS3ConfigRepository(databaseHandle),
    s3Client: S3BackupClient? = createS3BackupClient(),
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
    onExpiredSessionsCleaned: ((Long) -> Unit)? = null,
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
    extraScheduledJobs: List<ScheduledJobDefinition> = emptyList(),
    onAutomatedJobFailed: (suspend (ScheduledJobDefinition, ScheduledJobRunRecord) -> Unit)? = null,
    afterUserSync: suspend () -> Unit = {},
): SyncServices {
    require(sessionCleanupServiceOverride == null || onExpiredSessionsCleaned == null) {
        "onExpiredSessionsCleaned is unused when sessionCleanupServiceOverride is provided"
    }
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
                    onExpiredCleaned = onExpiredSessionsCleaned ?: {},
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
                        extraJobDefinitions = extraScheduledJobs,
                    ),
                scope = scheduledJobScope,
                onAutomatedJobFailed = onAutomatedJobFailed,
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
