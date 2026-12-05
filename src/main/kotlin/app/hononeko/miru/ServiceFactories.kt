package app.hononeko.miru

import app.hononeko.miru.adapter.plex.PlexMediaServerAdapter
import app.hononeko.miru.adapter.plex.PlexRuntimeManager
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
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.TautulliCompatService

/*
 * Factories of the services that name people across Miru's API, history and imports, kept apart from
 * Application.kt's startup wiring.
 */

internal fun createTautulliCompatService(
    playbackHistoryRepository: PlaybackHistoryRepository,
    userRepository: UserRepository,
    libraryRepository: ExposedLibraryRepository,
    plexRuntimeManager: PlexRuntimeManager,
    authAccountRepository: AuthAccountRepository?,
): TautulliCompatService =
    TautulliCompatService(
        playbackHistoryRepository = playbackHistoryRepository,
        userRepository = userRepository,
        libraryRepository = libraryRepository,
        serverIdProvider = plexRuntimeManager.serverIdProvider,
        plexAdapter = { plexRuntimeManager.adapter.currentDelegate() as? PlexMediaServerAdapter },
        authAccountRepository = authAccountRepository,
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
    clock: () -> Long = System::currentTimeMillis,
): AnalyticsServices =
    AnalyticsServices(
        history =
            HistoryQueryService(
                playbackHistoryRepository = playbackHistoryRepository,
                userRepository = userRepository,
                mediaServerRepository = mediaServerRepository,
                authAccountRepository = accountRepository,
                libraryRepository = libraryRepository,
                transactionRunner = transactionRunner,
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
internal fun createTautulliImporterService(
    mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    playbackHistoryRepository: PlaybackHistoryRepository,
    appConfig: AppConfig,
    authAccountRepository: AuthAccountRepository,
    wrappedSnapshotRepository: WrappedSnapshotRepository? = null,
    personalHighlightsSnapshotRepository: PersonalHighlightsSnapshotRepository? = null,
    onAccountProfileChanged: (String) -> Unit,
): TautulliImporterService =
    TautulliImporterService(
        mediaServerRepository = mediaServerRepository,
        userRepository = userRepository,
        playbackHistoryRepository = playbackHistoryRepository,
        fallbackBaseUrl = appConfig.plex.baseUrl,
        defaultWatchedThresholdPercent = appConfig.session.watchedThresholdPercent,
        authAccountRepository = authAccountRepository,
        onAccountProfileChanged = onAccountProfileChanged,
        onHistoryImported = {
            wrappedSnapshotRepository?.deleteAll()
            personalHighlightsSnapshotRepository?.deleteAll()
        },
    )
