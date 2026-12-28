package app.hononeko.miru.analytics.http

import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.persistence.model.classify
import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.http.buildThumbUrl
import app.hononeko.miru.http.normalizedDisplayName
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.UserRecord
import kotlinx.serialization.Serializable

@Serializable
data class HistoryItemDto(
    val id: String,
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val userId: String,
    val username: String? = null,
    /** The person's name: the one set in Miru, else their name from the media server (e.g. a Plex friend's first name). */
    val displayName: String? = null,
    /** True when the user no longer has access to the server; their page is hidden, so the UI shows no link. */
    val userDeactivated: Boolean = false,
    /** True when the play belongs to an anonymous proxy/client profile (`client:*`) without individual user identity. */
    val userAnonymous: Boolean = false,
    val ratingKey: String,
    val grandparentRatingKey: String? = null,
    val mediaType: String,
    val title: String,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val parentIndex: Int? = null,
    val mediaIndex: Int? = null,
    val year: Int? = null,
    val thumbUrl: String? = null,
    val librarySectionKey: String? = null,
    val durationMs: Long,
    val viewOffsetMs: Long,
    val watchedDurationSec: Int,
    val pausedDurationSec: Int,
    val completionPercent: Double,
    val isWatched: Boolean,
    val streamDecision: String,
    val videoDecision: String? = null,
    val audioDecision: String? = null,
    val hwTranscode: Boolean,
    val videoResolution: String? = null,
    val playerName: String? = null,
    val playerPlatform: String? = null,
    val playerProduct: String? = null,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
    /** Whether the media item is currently present in the synced server library (`null` when unknown). */
    val mediaAvailable: Boolean? = null,
    /** Primary canonical transcode root-cause code for non-Direct-Play sessions (`null` for Direct Play). */
    val primaryTranscodeCause: String? = null,
)

@Serializable
data class HistoryListResponse(
    val items: List<HistoryItemDto>,
    val page: Int,
    val pageSize: Int,
    val totalCount: Long? = null,
    val totalPages: Int? = null,
    /** Opaque keyset cursor for fetching the next page when `sortBy=stopped_at` and more rows exist. */
    val nextCursor: String? = null,
)

@Serializable
data class HistoryFilterOptionsResponse(
    val players: List<String>,
    val platforms: List<String>,
)

@Serializable
data class HistoryMediaDto(
    val ratingKey: String,
    val grandparentRatingKey: String? = null,
    val mediaType: String,
    val title: String,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val parentIndex: Int? = null,
    val mediaIndex: Int? = null,
    val year: Int? = null,
    val thumbUrl: String? = null,
    val librarySectionKey: String? = null,
    val durationMs: Long,
    /** Whether the media item is currently present in the synced server library (`null` when unknown). */
    val mediaAvailable: Boolean? = null,
    /** Primary canonical transcode root-cause code for non-Direct-Play sessions (`null` for Direct Play). */
    val primaryTranscodeCause: String? = null,
)

@Serializable
data class HistoryStreamTechDto(
    val streamDecision: String,
    val videoDecision: String? = null,
    val audioDecision: String? = null,
    val hwTranscode: Boolean,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val videoResolution: String? = null,
    val bandwidthKbps: Int? = null,
    val transcodeVideoCodec: String? = null,
    val transcodeAudioCodec: String? = null,
    val container: String? = null,
    val transcodeContainer: String? = null,
    val subtitleDecision: String? = null,
    val subtitleCodec: String? = null,
    val transcodeVideoResolution: String? = null,
    val audioChannels: Int? = null,
    val transcodeAudioChannels: Int? = null,
    val hdrToneMapped: Boolean = false,
    val transcodeReasons: List<String> = emptyList(),
    val primaryTranscodeCause: String? = null,
    val transcodeCauses: List<String> = emptyList(),
)

@Serializable
data class HistoryPlayerDto(
    val playerName: String? = null,
    val playerPlatform: String? = null,
    val playerProduct: String? = null,
    val playerMachineId: String? = null,
    val ipAddress: String? = null,
    val location: String? = null,
)

@Serializable
data class HistoryDetailResponse(
    val id: String,
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val userId: String,
    val username: String? = null,
    /** The person's name: the one set in Miru, else their name from the media server (e.g. a Plex friend's first name). */
    val displayName: String? = null,
    /** True when the user no longer has access to the server; their page is hidden, so the UI shows no link. */
    val userDeactivated: Boolean = false,
    /** True when the play belongs to an anonymous proxy/client profile (`client:*`) without individual user identity. */
    val userAnonymous: Boolean = false,
    val externalImportKey: String? = null,
    val media: HistoryMediaDto,
    val viewOffsetMs: Long,
    val watchedDurationSec: Int,
    val pausedDurationSec: Int,
    val completionPercent: Double,
    val isWatched: Boolean,
    val streamTech: HistoryStreamTechDto,
    val player: HistoryPlayerDto,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
)

@Serializable
data class DailyMediaPlayDto(
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val grandparentTitle: String? = null,
    val playCount: Long,
    val watchDurationSec: Long,
    val users: List<String> = emptyList(),
    /** Whether the media item is currently present in the synced server library (`null` when unknown). */
    val mediaAvailable: Boolean? = null,
    val serverId: String? = null,
)

@Serializable
data class DailyUserPlayDto(
    val userId: String,
    val username: String,
    val displayName: String? = null,
    /** True when the user no longer has access to the server. */
    val deactivated: Boolean = false,
    val playCount: Long,
    val watchDurationSec: Long,
)

@Serializable
data class DailyPlayStatDto(
    val date: String,
    /** Inclusive ISO-8601 end date of this bucket when granularity is `week` or `month`; omitted for `day`. */
    val endDate: String? = null,
    val playCount: Long,
    val watchDurationSec: Long,
    val media: List<DailyMediaPlayDto> = emptyList(),
    val users: List<DailyUserPlayDto> = emptyList(),
)

@Serializable
data class DailyMediaResponse(
    /** Calendar date in `YYYY-MM-DD` format in [timeZone]. */
    val date: String,
    /** Effective IANA time zone used to bound this calendar day (e.g. `Europe/Berlin`, `UTC`). */
    val timeZone: String = "UTC",
    /** Ranking metric applied to `media` (`plays` or `duration`). */
    val metric: String = "plays",
    /** Top 10 titles played on this calendar day. */
    val media: List<DailyMediaPlayDto> = emptyList(),
)

@Serializable
data class TopMediaStatDto(
    val ratingKey: String,
    val title: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val thumbUrl: String? = null,
    /** Whether the media item is currently present in the synced server library (`null` when unknown). */
    val mediaAvailable: Boolean? = null,
    /** Effective completed watches (`E`) accounting for watched status and watch ratio. */
    val completedPlayCount: Long? = null,
    /** Distinct canonical viewers who completed the item (admin server-wide Wrapped only; omitted for scoped users). */
    val uniqueViewers: Int? = null,
    /** Release year of the media item when available. */
    val year: Int? = null,
    val serverId: String? = null,
)

@Serializable
data class TopTrackStatDto(
    val ratingKey: String,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val playCount: Long,
    val listenDurationSec: Long,
    val thumbUrl: String? = null,
    /** Whether the media item is currently present in the synced server library (`null` when unknown). */
    val mediaAvailable: Boolean? = null,
    /** Distinct canonical listeners (admin server-wide Wrapped only; omitted for scoped users). */
    val uniqueListeners: Int? = null,
    val serverId: String? = null,
)

@Serializable
data class DecisionBreakdownDto(
    val directPlay: Long,
    val directStream: Long,
    val transcode: Long,
    val hwTranscode: Long,
    val total: Long,
    val directPlayPercent: Double,
    val directStreamPercent: Double,
    val transcodePercent: Double,
    val hwTranscodePercent: Double,
    val audioTranscode: Long = 0L,
    val audioTranscodePercent: Double = 0.0,
)

@Serializable
data class PlatformStatDto(
    val platform: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val percent: Double,
)

@Serializable
data class PlayerPlatformStatDto(
    val player: String,
    val platform: String? = null,
    val playCount: Long,
    val watchDurationSec: Long,
    val percent: Double,
)

@Serializable
data class LibraryBreakdownDto(
    val librarySectionKey: String? = null,
    val librarySectionTitle: String? = null,
    val playCount: Long,
    val watchDurationSec: Long,
    val percent: Double,
)

@Serializable
data class RewatchedMediaStatDto(
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val grandparentTitle: String? = null,
    val playCount: Long,
    val watchDurationSec: Long,
    val thumbUrl: String? = null,
    /** Whether the media item is currently present in the synced server library (`null` when unknown). */
    val mediaAvailable: Boolean? = null,
    /** Total effective completed watches (`SUM(E_u)`) across rewatching viewers (`E_u >= 2`). */
    val completedPlayCount: Long? = null,
    /** Total repeat completions (`SUM(E_u - 1)`) across rewatching viewers (`E_u >= 2`). */
    val rewatchCount: Long? = null,
    /** Distinct canonical viewers who completed the item at least twice (admin server-wide only; omitted for scoped users). */
    val uniqueRewatchers: Int? = null,
    val serverId: String? = null,
)

@Serializable
data class HeatmapCellDto(
    /** Calendar date in the response's `timeZone`, ISO-8601. */
    val date: String,
    val dayOfWeek: Int,
    val dayName: String,
    val hour: Int,
    val playCount: Long,
    val watchDurationSec: Long,
    /** Inclusive UTC epoch ms start of this local hour slot (`null` for DST spring-forward skipped hours). */
    val fromMs: Long? = null,
    /** Inclusive UTC epoch ms end of this local hour slot (`null` for DST spring-forward skipped hours). */
    val toMs: Long? = null,
)

@Serializable
data class HeatmapStatsResponse(
    val range: String,
    val fromMs: Long? = null,
    /** Effective IANA time zone used to bucket days and hours (e.g. `Europe/Berlin`, `UTC`). */
    val timeZone: String = "UTC",
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val maxCellPlays: Long,
    val maxCellWatchDurationSec: Long,
    val peakDate: String? = null,
    val peakDayName: String? = null,
    val peakHour: Int? = null,
    /** Every hour of every day in the range, oldest day first. */
    val cells: List<HeatmapCellDto>,
)

@Serializable
data class ClientBreakdownItemDto(
    val name: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val percent: Double,
)

@Serializable
data class ClientStatsResponse(
    val range: String,
    val fromMs: Long? = null,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val transcodeOrRemuxPlays: Long,
    val players: List<ClientBreakdownItemDto>,
    val platforms: List<ClientBreakdownItemDto>,
    val videoCodecs: List<ClientBreakdownItemDto>,
    val audioCodecs: List<ClientBreakdownItemDto>,
    val transcodeReasons: List<ClientBreakdownItemDto>,
)

@Serializable
data class TranscodeCauseTakeawayDto(
    val text: String,
    val cause: String,
    val player: String? = null,
    val platform: String? = null,
)

@Serializable
data class TranscodeCauseDetailDto(
    val label: String,
    val playCount: Long,
    val watchDurationSec: Long,
)

@Serializable
data class TranscodeCauseItemDto(
    val cause: String,
    val label: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val percent: Double,
    val hwCount: Long,
    val swCount: Long,
    val topDetails: List<TranscodeCauseDetailDto> = emptyList(),
    val topPlayers: List<String> = emptyList(),
)

@Serializable
data class TranscodeClientCauseDto(
    val player: String,
    val platform: String? = null,
    val cause: String,
    val causeLabel: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val percent: Double,
    val topDetail: String? = null,
)

@Serializable
data class TranscodeAffectedFormatDto(
    val kind: String,
    val format: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val percent: Double,
)

@Serializable
data class TranscodeCausesStatsResponse(
    val range: String,
    val fromMs: Long? = null,
    val scope: String,
    val totalPlays: Long,
    val analyzedPlays: Long,
    val analyzedWatchDurationSec: Long,
    val videoTranscodePlays: Long,
    val hwTranscodePlays: Long,
    val swTranscodePlays: Long,
    val lightweightConversionPlays: Long,
    val takeaways: List<TranscodeCauseTakeawayDto>,
    val causes: List<TranscodeCauseItemDto>,
    val clientCauses: List<TranscodeClientCauseDto>,
    val affectedFormats: List<TranscodeAffectedFormatDto>,
)

@Serializable
data class WrappedMonthStatDto(
    val month: Int,
    val monthName: String,
    val playCount: Long,
    val watchDurationSec: Long,
)

@Serializable
data class WrappedStandoutPickDto(
    val ratingKey: String,
    val title: String,
    val year: Int? = null,
    val thumbUrl: String? = null,
    /** Whether the media item is currently present in the synced server library (`null` when unknown). */
    val mediaAvailable: Boolean? = null,
    /** Primary behavioral separator: `"instant_watch"`, `"scene_replay"`, or `"unbroken_watch"`. */
    val reasonCode: String,
    val watchDurationSec: Long,
    /** Hours between library addition and playback start when a valid bulk-guarded arrival delta exists. */
    val arrivalDeltaHours: Double? = null,
    val pauseDurationSec: Long,
    val sessionCount: Int,
    val completionPercent: Double,
    val serverId: String? = null,
)

@Serializable
data class WrappedInstantWatchDto(
    val ratingKey: String,
    val title: String,
    val year: Int? = null,
    val thumbUrl: String? = null,
    /** Whether the media item is currently present in the synced server library (`null` when unknown). */
    val mediaAvailable: Boolean? = null,
    val arrivalDeltaSec: Long,
    val addedAtMs: Long,
    val startedAtMs: Long,
    val serverId: String? = null,
)

@Serializable
data class WrappedLongestUnbrokenDto(
    val ratingKey: String,
    val title: String,
    val year: Int? = null,
    val thumbUrl: String? = null,
    /** Whether the media item is currently present in the synced server library (`null` when unknown). */
    val mediaAvailable: Boolean? = null,
    val durationSec: Long,
    val watchDurationSec: Long,
    val pauseDurationSec: Long,
    val completionPercent: Double,
    val serverId: String? = null,
)

@Serializable
data class WrappedMovieMarathonDto(
    val movieCount: Int,
    val windowStartMs: Long,
    val windowEndMs: Long,
    val totalWatchDurationSec: Long,
    val titles: List<String>,
)

@Serializable
data class WrappedFavoriteDecadeDto(
    val decade: Int,
    val label: String,
    val movieCount: Int,
    val totalDatedMovies: Int,
    val oldestYear: Int,
    val newestYear: Int,
)

@Serializable
data class WrappedNightOwlDto(
    val ratingKey: String,
    val title: String,
    val year: Int? = null,
    val thumbUrl: String? = null,
    /** Whether the media item is currently present in the synced server library (`null` when unknown). */
    val mediaAvailable: Boolean? = null,
    val stoppedAtMs: Long,
    /** Local finish time formatted as `HH:mm` in [timeZone]. */
    val localTime: String,
    val timeZone: String,
    val serverId: String? = null,
)

@Serializable
data class WrappedHighlightsDto(
    val standoutPick: WrappedStandoutPickDto? = null,
    val instantWatch: WrappedInstantWatchDto? = null,
    val longestUnbroken: WrappedLongestUnbrokenDto? = null,
    val movieMarathon: WrappedMovieMarathonDto? = null,
    val favoriteDecade: WrappedFavoriteDecadeDto? = null,
    val nightOwl: WrappedNightOwlDto? = null,
)

@Serializable
data class WrappedPatternMediaRefDto(
    val serverId: String,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val year: Int? = null,
    val thumbUrl: String? = null,
    val thumbPath: String? = null,
    /** Whether the media item is currently present in the synced server library (`null` when unknown). */
    val mediaAvailable: Boolean? = null,
    /** Primary canonical transcode root-cause code for non-Direct-Play sessions (`null` for Direct Play). */
    val primaryTranscodeCause: String? = null,
)

@Serializable
data class WrappedPatternDto(
    val id: String,
    val kind: String,
    val family: String,
    val theme: String? = null,
    val eyebrow: String? = null,
    val surpriseScore: Double,
    val headline: String,
    val subtitle: String,
    val metricLabel: String,
    val mediaRef: WrappedPatternMediaRefDto? = null,
)

@Serializable
data class PersonalHighlightsResponse(
    val window: String,
    val windowKey: String? = null,
    val title: String,
    val theme: String? = null,
    val isYearInReviewSeason: Boolean,
    val yearInReviewYear: Int,
    val patterns: List<WrappedPatternDto>,
    val computedAtMs: Long,
)

@Serializable
data class WrappedStatsResponse(
    val year: Int,
    val userId: String? = null,
    val accountId: String? = null,
    val username: String? = null,
    val displayName: String? = null,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val completedPlays: Long,
    val averageCompletionPercent: Double,
    val longestBingeStreakDays: Int,
    val activeDaysCount: Int,
    val uniqueMoviesCount: Int,
    val uniqueShowsCount: Int,
    val uniqueTracksCount: Int = 0,
    val totalMusicPlays: Long = 0L,
    val totalListenDurationSec: Long = 0L,
    val peakMonth: String? = null,
    val peakDayOfWeek: String? = null,
    val topMovies: List<TopMediaStatDto>,
    val topShows: List<TopMediaStatDto>,
    val topTracks: List<TopTrackStatDto> = emptyList(),
    val mostRewatched: List<RewatchedMediaStatDto>,
    val topPlatforms: List<PlatformStatDto>,
    val topClients: List<ClientBreakdownItemDto>,
    val decisionBreakdown: DecisionBreakdownDto,
    val playsByMonth: List<WrappedMonthStatDto>,
    /** Ranking mode used to order `topMovies`: `"viewers"`, `"watches"`, or `"longest"`. */
    val topMoviesRankingMode: String? = null,
    /** Personal Year in Review highlights and confidence-gated Standout Pick (omitted on server-wide Wrapped). */
    val highlights: WrappedHighlightsDto? = null,
    /** Surprise-scored Personal Wrapped patterns (all-servers Personal Wrapped only; omitted when server-filtered or server-wide). */
    val patterns: List<WrappedPatternDto>? = null,
    /** Effective IANA time zone used for year boundaries and calendar breakdowns (e.g. `America/New_York`, `UTC`). */
    val timeZone: String = "UTC",
)

@Serializable
data class OverviewStatsResponse(
    val range: String,
    val fromMs: Long? = null,
    /** Effective IANA time zone used to bucket `playsPerDay` (e.g. `Europe/Berlin`, `UTC`). */
    val timeZone: String = "UTC",
    /** Resolved time-series bucket granularity for `playsPerDay` (`day`, `week`, or `month`). */
    val granularity: String = "day",
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val activeUsers: Int,
    val playsPerDay: List<DailyPlayStatDto>,
    val topMovies: List<TopMediaStatDto>,
    val topShows: List<TopMediaStatDto>,
    val topChannels: List<TopMediaStatDto> = emptyList(),
    val decisionBreakdown: DecisionBreakdownDto,
)

@Serializable
data class UserStatsResponse(
    val userId: String,
    val accountId: String? = null,
    val username: String,
    val displayName: String? = null,
    val range: String,
    val fromMs: Long? = null,
    /** Effective IANA time zone used to bucket `playsPerDay` and streaks (e.g. `Europe/Berlin`, `UTC`). */
    val timeZone: String = "UTC",
    /** Resolved time-series bucket granularity for `playsPerDay` (`day`, `week`, or `month`). */
    val granularity: String = "day",
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val averageCompletionPercent: Double = 0.0,
    val completedPlays: Long = 0L,
    val longestBingeStreakDays: Int = 0,
    val maxDailyPlays: Int = 0,
    val playsPerDay: List<DailyPlayStatDto>,
    val topMovies: List<TopMediaStatDto>,
    val topShows: List<TopMediaStatDto>,
    val topChannels: List<TopMediaStatDto> = emptyList(),
    val mostRewatched: List<RewatchedMediaStatDto> = emptyList(),
    val decisionBreakdown: DecisionBreakdownDto,
    val topPlatforms: List<PlatformStatDto>,
    val topPlayerPlatforms: List<PlayerPlatformStatDto> = emptyList(),
    val libraryBreakdown: List<LibraryBreakdownDto>,
)

fun PlaybackHistoryRecord.toHistoryItemDto(
    user: UserRecord?,
    server: MediaServerRecord? = null,
    mediaAvailable: Boolean? = null,
    grandparentRatingKey: String? = null,
): HistoryItemDto =
    HistoryItemDto(
        id = id,
        serverId = serverId,
        serverName = server?.name?.normalizedDisplayName(),
        serverType = server?.serverType?.lowercase(),
        userId = userId,
        username = user?.username,
        displayName = user?.shownName,
        userDeactivated = user?.isDeactivated == true,
        userAnonymous = user != null && ViewerIdentity.isAnonymousStorageId(user.externalUserId),
        ratingKey = media.ratingKey,
        grandparentRatingKey = grandparentRatingKey,
        mediaType = media.mediaType,
        title = media.title,
        parentTitle = media.parentTitle,
        grandparentTitle = media.grandparentTitle,
        parentIndex = media.parentIndex,
        mediaIndex = media.mediaIndex,
        year = media.year,
        thumbUrl = buildThumbUrl(media.ratingKey, media.thumbPath, serverId),
        librarySectionKey = media.librarySectionKey,
        durationMs = media.durationMs,
        viewOffsetMs = viewOffsetMs,
        watchedDurationSec = watchedDurationSec,
        pausedDurationSec = pausedDurationSec,
        completionPercent = completionPercent,
        isWatched = isWatched,
        streamDecision = streamTech.streamDecision,
        videoDecision = streamTech.videoDecision,
        audioDecision = streamTech.audioDecision,
        hwTranscode = streamTech.hwTranscode,
        videoResolution = streamTech.videoResolution,
        playerName = player.playerName,
        playerPlatform =
            PlayerPlatformNormalizer.resolvePlatform(
                platform = player.playerPlatform,
                product = player.playerProduct,
                title = player.playerName,
            ),
        playerProduct = player.playerProduct,
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
        mediaAvailable = mediaAvailable,
        primaryTranscodeCause =
            primaryTranscodeCause
                ?: TranscodeCauseClassifier.classify(streamTech, media.mediaType).primaryCode,
    )

fun PlaybackHistoryRecord.toHistoryDetailResponse(
    user: UserRecord?,
    server: MediaServerRecord? = null,
    mediaAvailable: Boolean? = null,
    grandparentRatingKey: String? = null,
): HistoryDetailResponse =
    HistoryDetailResponse(
        id = id,
        serverId = serverId,
        serverName = server?.name?.normalizedDisplayName(),
        serverType = server?.serverType?.lowercase(),
        userId = userId,
        username = user?.username,
        displayName = user?.shownName,
        userDeactivated = user?.isDeactivated == true,
        userAnonymous = user != null && ViewerIdentity.isAnonymousStorageId(user.externalUserId),
        externalImportKey = externalImportKey,
        media =
            HistoryMediaDto(
                ratingKey = media.ratingKey,
                grandparentRatingKey = grandparentRatingKey,
                mediaType = media.mediaType,
                title = media.title,
                parentTitle = media.parentTitle,
                grandparentTitle = media.grandparentTitle,
                parentIndex = media.parentIndex,
                mediaIndex = media.mediaIndex,
                year = media.year,
                thumbUrl = buildThumbUrl(media.ratingKey, media.thumbPath, serverId),
                librarySectionKey = media.librarySectionKey,
                durationMs = media.durationMs,
                mediaAvailable = mediaAvailable,
            ),
        viewOffsetMs = viewOffsetMs,
        watchedDurationSec = watchedDurationSec,
        pausedDurationSec = pausedDurationSec,
        completionPercent = completionPercent,
        isWatched = isWatched,
        streamTech =
            run {
                val persistedCauses = TranscodeCauseClassifier.parsePersistedCauses(transcodeCauses)
                val fallbackClassification =
                    if (primaryTranscodeCause == null && persistedCauses.isEmpty()) {
                        TranscodeCauseClassifier.classify(streamTech, media.mediaType)
                    } else {
                        null
                    }
                val effectivePrimary = primaryTranscodeCause ?: fallbackClassification?.primaryCode
                val effectiveCauses =
                    if (persistedCauses.isNotEmpty()) {
                        persistedCauses.map { it.code }
                    } else {
                        fallbackClassification?.causes?.map { it.code }.orEmpty()
                    }
                HistoryStreamTechDto(
                    streamDecision = streamTech.streamDecision,
                    videoDecision = streamTech.videoDecision,
                    audioDecision = streamTech.audioDecision,
                    hwTranscode = streamTech.hwTranscode,
                    videoCodec = streamTech.videoCodec,
                    audioCodec = streamTech.audioCodec,
                    videoResolution = streamTech.videoResolution,
                    bandwidthKbps = streamTech.bandwidthKbps,
                    transcodeVideoCodec = streamTech.transcodeVideoCodec,
                    transcodeAudioCodec = streamTech.transcodeAudioCodec,
                    container = streamTech.container,
                    transcodeContainer = streamTech.transcodeContainer,
                    subtitleDecision = streamTech.subtitleDecision,
                    subtitleCodec = streamTech.subtitleCodec,
                    transcodeVideoResolution = streamTech.transcodeVideoResolution,
                    audioChannels = streamTech.audioChannels,
                    transcodeAudioChannels = streamTech.transcodeAudioChannels,
                    hdrToneMapped = streamTech.hdrToneMapped,
                    transcodeReasons = TranscodeCauseClassifier.parseServerTranscodeReasons(streamTech.serverTranscodeReasons),
                    primaryTranscodeCause = effectivePrimary,
                    transcodeCauses = effectiveCauses,
                )
            },
        player =
            HistoryPlayerDto(
                playerName = player.playerName,
                playerPlatform =
                    PlayerPlatformNormalizer.resolvePlatform(
                        platform = player.playerPlatform,
                        product = player.playerProduct,
                        title = player.playerName,
                    ),
                playerProduct = player.playerProduct,
                playerMachineId = player.playerMachineId,
                ipAddress = player.ipAddress,
                location = player.location,
            ),
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
    )
