package app.hononeko.miru

import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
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
import app.hononeko.miru.analytics.service.WrappedPatternsService
import app.hononeko.miru.analytics.service.WrappedStatsService
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.core.ImportOperationCoordinator
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.core.createPostImportInvalidator
import app.hononeko.miru.importer.reconcile.DuplicateReconciliationJobManager
import app.hononeko.miru.importer.server.MediaServerHistoryImportJobManager
import app.hononeko.miru.importer.tracearr.TracearrImportJobManager
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.runtime.createImportRuntime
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
    val serverHistoryImportJobManager: MediaServerHistoryImportJobManager? = null,
    val duplicateReconciliationJobManager: DuplicateReconciliationJobManager? = null,
    val importOperationCoordinator: ImportOperationCoordinator = ImportOperationCoordinator(),
) {
    val jobLifecycles: List<ImportJobLifecycle>
        get() =
            listOfNotNull(
                tautulliImportJobManager,
                tracearrImportJobManager,
                serverHistoryImportJobManager,
                duplicateReconciliationJobManager,
            )

    val hasAnyRoutes: Boolean
        get() =
            tautulliImporterService != null ||
                tautulliImportJobManager != null ||
                tracearrImportJobManager != null ||
                serverHistoryImportJobManager != null ||
                duplicateReconciliationJobManager != null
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
    historyReadRepository: HistoryReadRepository? = null,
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
                historyReadRepository = historyReadRepository,
                featurePolicy = MediaFeaturePolicy(appConfig.enabledFeatures()),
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
    historyReadRepository: HistoryReadRepository? = null,
    onAccountProfileChanged: (String) -> Unit,
): AdminImportRuntime =
    createImportRuntime(
        appConfig = appConfig,
        databaseHandle = databaseHandle,
        mediaServerHttpEngine = mediaServerHttpEngine,
        mediaServerRepository = mediaServerRepository,
        userRepository = userRepository,
        playbackHistoryRepository = playbackHistoryRepository,
        authAccountRepository = authAccountRepository,
        wrappedSnapshotRepository = wrappedSnapshotRepository,
        personalHighlightsSnapshotRepository = personalHighlightsSnapshotRepository,
        webhookEmitter = webhookEmitter,
        onAccountProfileChanged = onAccountProfileChanged,
        historyReadRepository = historyReadRepository,
    ).adminImportRuntime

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
