package app.hononeko.miru

import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.PersonalHighlightsSnapshotRepository
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRepository
import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.analytics.service.AnalyticsServices
import app.hononeko.miru.analytics.service.HistoryQueryService
import app.hononeko.miru.analytics.service.PersonalHighlightsService
import app.hononeko.miru.analytics.service.StatsOverviewService
import app.hononeko.miru.analytics.service.WrappedPatternsService
import app.hononeko.miru.analytics.service.WrappedStatsService
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.resolveTautulliImportStagingDir
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.core.createPostImportInvalidator
import app.hononeko.miru.importer.tracearr.TracearrDataSourceFactory
import app.hononeko.miru.importer.tracearr.TracearrImportJobManager
import app.hononeko.miru.importer.tracearr.TracearrImporterService
import app.hononeko.miru.importer.tracearr.TracearrPublicApiClient
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.MediaUserIdentityCache
import app.hononeko.miru.service.TautulliCompatService
import app.hononeko.miru.webhook.WebhookEmitter
import org.slf4j.LoggerFactory

private val serviceFactoryLogger = LoggerFactory.getLogger("app.hononeko.miru.ServiceFactories")

/**
 * Unified runtime bundle of configured admin importers passed through application startup,
 * leader election, shutdown coordination, and HTTP route mounting.
 */
data class AdminImportRuntime(
    val tautulliImporterService: TautulliImporterService? = null,
    val tautulliImportJobManager: TautulliImportJobManager? = null,
    val tracearrImportJobManager: TracearrImportJobManager? = null,
) {
    val jobLifecycles: List<ImportJobLifecycle>
        get() = listOfNotNull(tautulliImportJobManager, tracearrImportJobManager)

    val hasAnyRoutes: Boolean
        get() = tautulliImporterService != null || tautulliImportJobManager != null || tracearrImportJobManager != null
}

/*
 * Factories of the services that name people across Miru's API, history and imports, kept apart from
 * Application.kt's startup wiring.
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
                wrappedPatternsService =
                    wrappedPatternsService ?: WrappedPatternsService(
                        analyticsQueryRepository = analyticsQueryRepository,
                        wrappedSnapshotRepository = wrappedSnapshotRepository,
                        authAccountRepository = accountRepository,
                        userPreferencesRepository = userPreferencesRepository,
                        libraryRepository = libraryRepository,
                        clock = clock,
                        watchedThresholdPercent = watchedThresholdPercent,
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
    )

@Suppress("LongParameterList")
internal fun createTautulliImporterService(
    mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    playbackHistoryRepository: PlaybackWriteRepository,
    appConfig: AppConfig,
    authAccountRepository: AuthAccountRepository,
    wrappedSnapshotRepository: WrappedSnapshotRepository? = null,
    personalHighlightsSnapshotRepository: PersonalHighlightsSnapshotRepository? = null,
    onHistoryOptimized: suspend () -> Unit = {},
    onAccountProfileChanged: (String) -> Unit,
): TautulliImporterService =
    TautulliImporterService(
        importPort =
            MiruCanonicalHistoryImportPort(
                mediaServerRepository = mediaServerRepository,
                userRepository = userRepository,
                playbackHistoryRepository = playbackHistoryRepository,
                authAccountRepository = authAccountRepository,
                onAccountProfileChanged = onAccountProfileChanged,
                onHistoryImported =
                    createPostImportInvalidator(
                        wrappedSnapshotRepository = wrappedSnapshotRepository,
                        personalHighlightsSnapshotRepository = personalHighlightsSnapshotRepository,
                        onHistoryOptimized = onHistoryOptimized,
                        logger = serviceFactoryLogger,
                    ),
            ),
        defaultWatchedThresholdPercent = appConfig.session.watchedThresholdPercent,
    )

@Suppress("LongParameterList")
internal fun createAdminImportRuntime(
    appConfig: AppConfig,
    databaseHandle: DatabaseHandle,
    mediaServerHttpEngine: SharedMediaServerHttpEngine,
    mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    playbackHistoryRepository: PlaybackWriteRepository,
    authAccountRepository: AuthAccountRepository,
    wrappedSnapshotRepository: WrappedSnapshotRepository,
    personalHighlightsSnapshotRepository: PersonalHighlightsSnapshotRepository,
    webhookEmitter: WebhookEmitter,
    onAccountProfileChanged: (String) -> Unit,
): AdminImportRuntime {
    val onHistoryOptimized: suspend () -> Unit = {
        databaseHandle.optimizeQueryPlanner().fold(
            ifLeft = { error ->
                serviceFactoryLogger.warn("Failed to optimize SQLite query planner after import: {}", error.message)
            },
            ifRight = {},
        )
    }
    val onHistoryImported =
        createPostImportInvalidator(
            wrappedSnapshotRepository = wrappedSnapshotRepository,
            personalHighlightsSnapshotRepository = personalHighlightsSnapshotRepository,
            onHistoryOptimized = onHistoryOptimized,
            logger = serviceFactoryLogger,
        )
    val importPort =
        MiruCanonicalHistoryImportPort(
            mediaServerRepository = mediaServerRepository,
            userRepository = userRepository,
            playbackHistoryRepository = playbackHistoryRepository,
            authAccountRepository = authAccountRepository,
            onAccountProfileChanged = onAccountProfileChanged,
            onHistoryImported = onHistoryImported,
        )
    val tautulliImporterService =
        TautulliImporterService(
            importPort = importPort,
            defaultWatchedThresholdPercent = appConfig.session.watchedThresholdPercent,
        )
    val tautulliImportJobManager =
        TautulliImportJobManager(
            tautulliImporterService = tautulliImporterService,
            stagingDir = resolveTautulliImportStagingDir(appConfig),
            maxUncompressedBytes = appConfig.tautulliImport.maxUploadBytes,
            watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
            webhookEmitter = webhookEmitter,
        )
    val tracearrImporterService =
        TracearrImporterService(
            dataSourceFactory =
                TracearrDataSourceFactory { rawBaseUrl, rawApiToken ->
                    TracearrPublicApiClient.create(
                        rawBaseUrl = rawBaseUrl,
                        rawApiToken = rawApiToken,
                        engine = mediaServerHttpEngine.engine,
                    )
                },
            importPort = importPort,
            defaultWatchedThresholdPercent = appConfig.session.watchedThresholdPercent,
        )
    val tracearrImportJobManager =
        TracearrImportJobManager(
            tracearrImporterService = tracearrImporterService,
            watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
            webhookEmitter = webhookEmitter,
        )
    return AdminImportRuntime(
        tautulliImporterService = tautulliImporterService,
        tautulliImportJobManager = tautulliImportJobManager,
        tracearrImportJobManager = tracearrImportJobManager,
    )
}
