package app.hononeko.miru

import app.hononeko.miru.adapter.MediaServerRegistry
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
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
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
    libraryRepository: LibraryRepository,
    mediaServerRegistry: MediaServerRegistry,
    authAccountRepository: AuthAccountRepository?,
    activeSessionRepository: ActiveSessionRepository? = null,
    mediaServerRepository: MediaServerRepository? = null,
): TautulliCompatService =
    TautulliCompatService(
        playbackHistoryRepository = playbackHistoryRepository,
        userRepository = userRepository,
        libraryRepository = libraryRepository,
        serverIdProvider = {
            mediaServerRegistry.runtimeForServerType("plex")?.serverIdProvider?.invoke()
                ?: arrow.core.Either.Left(MiruError.UpstreamUnavailable("plex", "No Plex server configured"))
        },
        plexAdapter = { mediaServerRegistry.runtimeForServerType("plex")?.adapter?.currentDelegate() },
        authAccountRepository = authAccountRepository,
        activeSessionRepository = activeSessionRepository,
        liveTechnicalProvider = { mediaServerRegistry.currentLiveTechnical() },
        mediaServerRepository = mediaServerRepository,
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
        defaultWatchedThresholdPercent = appConfig.session.watchedThresholdPercent,
        authAccountRepository = authAccountRepository,
        onAccountProfileChanged = onAccountProfileChanged,
        onHistoryImported = {
            wrappedSnapshotRepository?.deleteAll()
            personalHighlightsSnapshotRepository?.deleteAll()
        },
    )
