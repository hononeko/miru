package app.hononeko.miru.analytics.service

import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.UserRecord
import kotlinx.serialization.Serializable

data class HistoryPlayEntry(
    val record: PlaybackHistoryRecord,
    val user: UserRecord?,
    val server: MediaServerRecord? = null,
    val mediaAvailable: Boolean? = null,
    val grandparentRatingKey: String? = null,
)

data class HistoryListResult(
    val items: List<HistoryPlayEntry>,
    val page: Int,
    val pageSize: Int,
    val totalCount: Long? = null,
    val totalPages: Int? = null,
    val nextCursor: String? = null,
)

data class HistoryFilterOptionsResult(
    val players: List<String>,
    val platforms: List<String>,
)

data class HistoryDetailResult(
    val record: PlaybackHistoryRecord,
    val user: UserRecord?,
    val server: MediaServerRecord? = null,
    val mediaAvailable: Boolean? = null,
    val grandparentRatingKey: String? = null,
)

@Serializable
data class DailyMediaPlay(
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val grandparentTitle: String? = null,
    val playCount: Long,
    val watchDurationSec: Long,
    val users: List<String> = emptyList(),
    val mediaAvailable: Boolean? = null,
    val serverId: String? = null,
)

@Serializable
data class DailyUserPlay(
    val userId: String,
    val username: String,
    val displayName: String? = null,
    val deactivated: Boolean = false,
    val playCount: Long,
    val watchDurationSec: Long,
)

@Serializable
data class DailyPlayStat(
    val date: String,
    val endDate: String? = null,
    val playCount: Long,
    val watchDurationSec: Long,
    val media: List<DailyMediaPlay> = emptyList(),
    val users: List<DailyUserPlay> = emptyList(),
)

@Serializable
data class DailyMediaResult(
    val date: String,
    val timeZone: String = "UTC",
    val metric: String = "plays",
    val media: List<DailyMediaPlay> = emptyList(),
)

@Serializable
data class TopMediaStat(
    val ratingKey: String,
    val title: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val thumbUrl: String? = null,
    val mediaAvailable: Boolean? = null,
    val completedPlayCount: Long? = null,
    val uniqueViewers: Int? = null,
    val year: Int? = null,
    val serverId: String? = null,
)

@Serializable
data class TopTrackStat(
    val ratingKey: String,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val playCount: Long,
    val listenDurationSec: Long,
    val thumbUrl: String? = null,
    val mediaAvailable: Boolean? = null,
    val uniqueListeners: Int? = null,
    val serverId: String? = null,
)

@Serializable
data class DecisionBreakdown(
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
data class PlatformStat(
    val platform: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val percent: Double,
)

@Serializable
data class PlayerPlatformStat(
    val player: String,
    val platform: String? = null,
    val playCount: Long,
    val watchDurationSec: Long,
    val percent: Double,
)

@Serializable
data class LibraryBreakdown(
    val librarySectionKey: String? = null,
    val librarySectionTitle: String? = null,
    val playCount: Long,
    val watchDurationSec: Long,
    val percent: Double,
)

@Serializable
data class RewatchedMediaStat(
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val grandparentTitle: String? = null,
    val playCount: Long,
    val watchDurationSec: Long,
    val thumbUrl: String? = null,
    val mediaAvailable: Boolean? = null,
    val completedPlayCount: Long? = null,
    val rewatchCount: Long? = null,
    val uniqueRewatchers: Int? = null,
    val serverId: String? = null,
)

@Serializable
data class HeatmapCell(
    val date: String,
    val dayOfWeek: Int,
    val dayName: String,
    val hour: Int,
    val playCount: Long,
    val watchDurationSec: Long,
    val fromMs: Long? = null,
    val toMs: Long? = null,
)

@Serializable
data class HeatmapStats(
    val range: String,
    val fromMs: Long? = null,
    val timeZone: String = "UTC",
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val maxCellPlays: Long,
    val maxCellWatchDurationSec: Long,
    val peakDate: String? = null,
    val peakDayName: String? = null,
    val peakHour: Int? = null,
    val cells: List<HeatmapCell>,
)

@Serializable
data class ClientBreakdownItem(
    val name: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val percent: Double,
)

@Serializable
data class ClientStats(
    val range: String,
    val fromMs: Long? = null,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val transcodeOrRemuxPlays: Long,
    val players: List<ClientBreakdownItem>,
    val platforms: List<ClientBreakdownItem>,
    val videoCodecs: List<ClientBreakdownItem>,
    val audioCodecs: List<ClientBreakdownItem>,
    val transcodeReasons: List<ClientBreakdownItem>,
)

@Serializable
data class TranscodeCauseTakeaway(
    val text: String,
    val cause: String,
    val player: String? = null,
    val platform: String? = null,
)

@Serializable
data class TranscodeCauseDetail(
    val label: String,
    val playCount: Long,
    val watchDurationSec: Long,
)

@Serializable
data class TranscodeCauseItem(
    val cause: String,
    val label: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val percent: Double,
    val hwCount: Long,
    val swCount: Long,
    val topDetails: List<TranscodeCauseDetail> = emptyList(),
    val topPlayers: List<String> = emptyList(),
)

@Serializable
data class TranscodeClientCause(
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
data class TranscodeAffectedFormat(
    val kind: String,
    val format: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val percent: Double,
)

@Serializable
data class TranscodeCausesStats(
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
    val takeaways: List<TranscodeCauseTakeaway>,
    val causes: List<TranscodeCauseItem>,
    val clientCauses: List<TranscodeClientCause>,
    val affectedFormats: List<TranscodeAffectedFormat>,
)

@Serializable
data class WrappedMonthStat(
    val month: Int,
    val monthName: String,
    val playCount: Long,
    val watchDurationSec: Long,
)

@Serializable
data class WrappedStandoutPick(
    val ratingKey: String,
    val title: String,
    val year: Int? = null,
    val thumbUrl: String? = null,
    val mediaAvailable: Boolean? = null,
    val reasonCode: String,
    val watchDurationSec: Long,
    val arrivalDeltaHours: Double? = null,
    val pauseDurationSec: Long,
    val sessionCount: Int,
    val completionPercent: Double,
    val serverId: String? = null,
)

@Serializable
data class WrappedInstantWatch(
    val ratingKey: String,
    val title: String,
    val year: Int? = null,
    val thumbUrl: String? = null,
    val mediaAvailable: Boolean? = null,
    val arrivalDeltaSec: Long,
    val addedAtMs: Long,
    val startedAtMs: Long,
    val serverId: String? = null,
)

@Serializable
data class WrappedLongestUnbroken(
    val ratingKey: String,
    val title: String,
    val year: Int? = null,
    val thumbUrl: String? = null,
    val mediaAvailable: Boolean? = null,
    val durationSec: Long,
    val watchDurationSec: Long,
    val pauseDurationSec: Long,
    val completionPercent: Double,
    val serverId: String? = null,
)

@Serializable
data class WrappedMovieMarathon(
    val movieCount: Int,
    val windowStartMs: Long,
    val windowEndMs: Long,
    val totalWatchDurationSec: Long,
    val titles: List<String>,
)

@Serializable
data class WrappedFavoriteDecade(
    val decade: Int,
    val label: String,
    val movieCount: Int,
    val totalDatedMovies: Int,
    val oldestYear: Int,
    val newestYear: Int,
)

@Serializable
data class WrappedNightOwl(
    val ratingKey: String,
    val title: String,
    val year: Int? = null,
    val thumbUrl: String? = null,
    val mediaAvailable: Boolean? = null,
    val stoppedAtMs: Long,
    val localTime: String,
    val timeZone: String,
    val serverId: String? = null,
)

@Serializable
data class WrappedHighlights(
    val standoutPick: WrappedStandoutPick? = null,
    val instantWatch: WrappedInstantWatch? = null,
    val longestUnbroken: WrappedLongestUnbroken? = null,
    val movieMarathon: WrappedMovieMarathon? = null,
    val favoriteDecade: WrappedFavoriteDecade? = null,
    val nightOwl: WrappedNightOwl? = null,
)

@Serializable
data class WrappedPatternMediaRef(
    val serverId: String,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val year: Int? = null,
    val thumbUrl: String? = null,
    val thumbPath: String? = null,
    val mediaAvailable: Boolean? = null,
    val primaryTranscodeCause: String? = null,
)

@Serializable
data class WrappedPattern(
    val id: String,
    val kind: String,
    val family: String,
    val theme: String? = null,
    val eyebrow: String? = null,
    val surpriseScore: Double,
    val headline: String,
    val subtitle: String,
    val metricLabel: String,
    val mediaRef: WrappedPatternMediaRef? = null,
)

@Serializable
data class PersonalHighlights(
    val window: String,
    val windowKey: String? = null,
    val title: String,
    val theme: String? = null,
    val isYearInReviewSeason: Boolean,
    val yearInReviewYear: Int,
    val patterns: List<WrappedPattern>,
    val computedAtMs: Long,
)

@Serializable
data class WrappedStats(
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
    val topMovies: List<TopMediaStat>,
    val topShows: List<TopMediaStat>,
    val topTracks: List<TopTrackStat> = emptyList(),
    val mostRewatched: List<RewatchedMediaStat>,
    val topPlatforms: List<PlatformStat>,
    val topClients: List<ClientBreakdownItem>,
    val decisionBreakdown: DecisionBreakdown,
    val playsByMonth: List<WrappedMonthStat>,
    val topMoviesRankingMode: String? = null,
    val highlights: WrappedHighlights? = null,
    val patterns: List<WrappedPattern>? = null,
    val timeZone: String = "UTC",
)

@Serializable
data class OverviewStats(
    val range: String,
    val fromMs: Long? = null,
    val timeZone: String = "UTC",
    val granularity: String = "day",
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val activeUsers: Int,
    val playsPerDay: List<DailyPlayStat>,
    val topMovies: List<TopMediaStat>,
    val topShows: List<TopMediaStat>,
    val topChannels: List<TopMediaStat> = emptyList(),
    val decisionBreakdown: DecisionBreakdown,
)

@Serializable
data class UserStats(
    val userId: String,
    val accountId: String? = null,
    val username: String,
    val displayName: String? = null,
    val range: String,
    val fromMs: Long? = null,
    val timeZone: String = "UTC",
    val granularity: String = "day",
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val averageCompletionPercent: Double = 0.0,
    val completedPlays: Long = 0L,
    val longestBingeStreakDays: Int = 0,
    val maxDailyPlays: Int = 0,
    val playsPerDay: List<DailyPlayStat>,
    val topMovies: List<TopMediaStat>,
    val topShows: List<TopMediaStat>,
    val topChannels: List<TopMediaStat> = emptyList(),
    val mostRewatched: List<RewatchedMediaStat> = emptyList(),
    val decisionBreakdown: DecisionBreakdown,
    val topPlatforms: List<PlatformStat>,
    val topPlayerPlatforms: List<PlayerPlatformStat> = emptyList(),
    val libraryBreakdown: List<LibraryBreakdown>,
)

@Serializable
data class TopStatsItem(
    val rank: Int,
    val entityType: String,
    val ratingKey: String? = null,
    val title: String,
    val year: Int? = null,
    val serverId: String? = null,
    val librarySectionKey: String? = null,
    val thumbUrl: String? = null,
    val mediaAvailable: Boolean? = null,
    val userId: String? = null,
    val accountId: String? = null,
    val externalUserId: String? = null,
    val username: String? = null,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val playCount: Long,
    val watchDurationSec: Long,
    val uniqueViewers: Int? = null,
    val lastWatchedAtMs: Long,
)

@Serializable
data class TopStatsResult(
    val entity: String,
    val sortBy: String,
    val days: Int? = null,
    val fromMs: Long? = null,
    val toMs: Long? = null,
    val limit: Int,
    val offset: Int,
    val totalCount: Long,
    val hasMore: Boolean,
    val items: List<TopStatsItem>,
)
