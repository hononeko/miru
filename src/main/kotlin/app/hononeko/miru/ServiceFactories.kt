package app.hononeko.miru

import app.hononeko.miru.adapter.plex.PlexRuntimeManager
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
import app.hononeko.miru.service.HistoryAndStatsService
import app.hononeko.miru.service.StatsResultCache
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
        authAccountRepository = authAccountRepository,
    )

@Suppress("LongParameterList")
internal fun createHistoryAndStatsService(
    playbackHistoryRepository: PlaybackHistoryRepository,
    userRepository: UserRepository,
    mediaServerRepository: MediaServerRepository,
    accountRepository: AuthAccountRepository,
    statsCache: StatsResultCache,
    libraryRepository: LibraryRepository? = null,
    transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    watchedThresholdPercent: Int = app.hononeko.miru.persistence.repository.DEFAULT_WATCHED_THRESHOLD_PERCENT,
    userPreferencesRepository: UserPreferencesRepository? = null,
): HistoryAndStatsService =
    HistoryAndStatsService(
        playbackHistoryRepository = playbackHistoryRepository,
        userRepository = userRepository,
        mediaServerRepository = mediaServerRepository,
        authAccountRepository = accountRepository,
        statsCache = statsCache,
        libraryRepository = libraryRepository,
        transactionRunner = transactionRunner,
        watchedThresholdPercent = watchedThresholdPercent,
        userPreferencesRepository = userPreferencesRepository,
    )

internal fun createTautulliImporterService(
    mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    playbackHistoryRepository: PlaybackHistoryRepository,
    appConfig: AppConfig,
    authAccountRepository: AuthAccountRepository,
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
    )
