package app.hononeko.miru.persistence.model

import java.time.LocalDate

const val DEFAULT_ROLLUP_REBUILD_CHUNK_ROWS = 5_000

/** Outcome of a chunked, crash-resumable rollup reconciliation run. */
data class RollupReconcileSummary(
    val rebuilt: Boolean,
    val resumed: Boolean = false,
    val chunksProcessed: Int = 0,
    val rowsProcessed: Long = 0L,
    val enrichmentUpdated: Boolean = false,
)

/** Plays that stopped within one UTC hour, numbered from the epoch (hour 0 starts at 1970-01-01T00:00Z). */
data class HourlyPlayBucket(
    val utcHour: Long,
    val playCount: Long,
    val watchDurationSec: Long,
)

/** Plays that stopped within one UTC hour for one raw media user id. */
data class HourlyUserPlayBucket(
    val utcHour: Long,
    val userId: String,
    val playCount: Long,
    val watchDurationSec: Long,
)

/**
 * Plays that share every column the client breakdowns read. [client] describes them all, except that its
 * [ClientStatsRow.watchedDurationSec] belongs to no single play: [watchDurationSec] is their total.
 */
data class ClientStatsGroup(
    val client: ClientStatsRow,
    val playCount: Long,
    val watchDurationSec: Long,
)

data class TranscodeCauseStatsRow(
    val streamDecision: String,
    val videoDecision: String? = null,
    val audioDecision: String? = null,
    val hwTranscode: Boolean = false,
    val mediaType: String? = null,
    val subtitleDecision: String? = null,
    val subtitleCodec: String? = null,
    val videoCodec: String? = null,
    val transcodeVideoCodec: String? = null,
    val videoResolution: String? = null,
    val transcodeVideoResolution: String? = null,
    val audioCodec: String? = null,
    val transcodeAudioCodec: String? = null,
    val audioChannels: Int? = null,
    val transcodeAudioChannels: Int? = null,
    val container: String? = null,
    val transcodeContainer: String? = null,
    val hdrToneMapped: Boolean = false,
    val serverTranscodeReasons: String? = null,
    val primaryTranscodeCause: String? = null,
    val transcodeCauses: String? = null,
    val playerProduct: String? = null,
    val playerName: String? = null,
    val playerPlatform: String? = null,
)

data class TranscodeCauseStatsGroup(
    val row: TranscodeCauseStatsRow,
    val playCount: Long,
    val watchDurationSec: Long,
)

/** Metric selector for SQL/rollup-backed top-media and rewatch ranking queries. */
enum class TopMediaSortMetric {
    PLAYS,
    DURATION,
}

/** Ranking strategy selector distinguishing Overview/User leaderboards from Year in Review (Wrapped). */
enum class TopMediaRankingStrategy {
    OVERVIEW,
    WRAPPED,
}

/** Ranking mode used to order Wrapped `topMovies` for the resolved scope. */
enum class TopMoviesRankingMode(
    val code: String,
) {
    VIEWERS("viewers"),
    WATCHES("watches"),
    LONGEST("longest"),
}

/** Aggregated playback counters for one `(streamDecision, hwTranscode)` pair across a stats window. */
data class DecisionRollupBucket(
    val streamDecision: String,
    val hwTranscode: Boolean,
    val playCount: Long,
    val watchDurationSec: Long,
    val completedPlays: Long,
    val completionPercentBp: Long,
)

/** Aggregated play count and watch time for one UTC day, optionally broken down by raw media user id. */
data class DailyUserRollupBucket(
    val utcDay: Long,
    val userId: String?,
    val playCount: Long,
    val watchDurationSec: Long,
)

/** Combined daily & decision rollup summary for Overview, User, and Wrapped stats. */
data class DailyPlaybackStatsRollup(
    val decisions: List<DecisionRollupBucket>,
    val dailyBuckets: List<DailyUserRollupBucket>,
    val completionExcludedPlays: Long = 0L,
) {
    companion object {
        val EMPTY = DailyPlaybackStatsRollup(emptyList(), emptyList(), 0L)
    }
}

/** Play count and watch duration pair for one dimension value (platform, client, or library section). */
data class DimensionCountDuration(
    val playCount: Long,
    val watchDurationSec: Long,
)

/** Aggregated platform, client, library, and `(player, platform)` breakdowns from daily dimension rollups. */
data class DailyDimensionStatsRollup(
    val platforms: Map<String, DimensionCountDuration>,
    val clients: Map<String, DimensionCountDuration>,
    val libraries: Map<Pair<String, String?>, DimensionCountDuration>,
    val playerPlatforms: Map<Pair<String, String?>, DimensionCountDuration> = emptyMap(),
) {
    companion object {
        val EMPTY = DailyDimensionStatsRollup(emptyMap(), emptyMap(), emptyMap(), emptyMap())
    }
}

/** Ranked movie or show entry with resolved representative metadata from its latest matching plays. */
data class TopMediaRollupCandidate(
    val ratingKey: String,
    val title: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val thumbPath: String?,
    val serverId: String? = null,
    val completedPlayCount: Long? = null,
    val uniqueViewers: Int? = null,
    val year: Int? = null,
)

/** Ranked top movies, top shows, top Live TV channels, and unique title counts for a stats window. */
data class TopMediaStatsRollup(
    val uniqueMoviesCount: Int,
    val uniqueShowsCount: Int,
    val topMovies: List<TopMediaRollupCandidate>,
    val topShows: List<TopMediaRollupCandidate>,
    val topMoviesRankingMode: TopMoviesRankingMode? = null,
    val uniqueChannelsCount: Int = 0,
    val topChannels: List<TopMediaRollupCandidate> = emptyList(),
) {
    companion object {
        val EMPTY = TopMediaStatsRollup(0, 0, emptyList(), emptyList())
    }
}

/** Ranked music track entry with resolved representative metadata from its latest matching plays. */
data class TopTrackRollupCandidate(
    val ratingKey: String,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val playCount: Long,
    val listenDurationSec: Long,
    val thumbPath: String?,
    val serverId: String? = null,
    val uniqueListeners: Int? = null,
)

/** Aggregated music listening totals and ranked top tracks for a stats window. */
data class TopMusicStatsRollup(
    val totalPlays: Long,
    val totalListenDurationSec: Long,
    val uniqueTracksCount: Int,
    val topTracks: List<TopTrackRollupCandidate>,
) {
    companion object {
        val EMPTY = TopMusicStatsRollup(0L, 0L, 0, emptyList())
    }
}

/** Ranked rewatched item (per-canonical-viewer `E >= 2`) with representative metadata from its latest matching plays. */
data class RewatchedMediaRollupCandidate(
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val grandparentTitle: String?,
    val playCount: Long,
    val watchDurationSec: Long,
    val thumbPath: String?,
    val serverId: String? = null,
    val completedPlayCount: Long? = null,
    val rewatchCount: Long? = null,
    val uniqueRewatchers: Int? = null,
)

/** Narrow projection of a play for short-range (`7d`/`30d`/`90d`) per-day media tooltips. */
data class DailyMediaPlayRow(
    val userId: String,
    val mediaType: String,
    val ratingKey: String,
    val title: String,
    val grandparentTitle: String?,
    val thumbPath: String?,
    val watchedDurationSec: Int,
    val stoppedAtMs: Long,
    val serverId: String? = null,
    val id: String = "",
)

/**
 * SQL-aggregated bucket of plays sharing `(timeBucket, serverId, userId, mediaDimId)` for short-range
 * (`7d`/`30d`/`90d`) per-day media tooltips, preserving exact `(maxStoppedAtMs, maxId)` tie-breaking.
 */
data class DailyMediaBucketRow(
    val userId: String,
    val mediaType: String,
    val ratingKey: String,
    val title: String,
    val grandparentTitle: String?,
    val thumbPath: String?,
    val playCount: Long,
    val watchDurationSec: Long,
    val maxStoppedAtMs: Long,
    val serverId: String? = null,
    val maxId: String = "",
)

/** Projection of a single personal movie play joined with optional library arrival metadata for Wrapped highlights. */
data class PersonalMoviePlayRow(
    val serverId: String,
    val ratingKey: String,
    val title: String,
    val year: Int?,
    val thumbPath: String?,
    val durationMs: Long,
    val watchedDurationSec: Int,
    val pausedDurationSec: Int,
    val completionPercent: Double,
    val isWatched: Boolean,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
    val addedAtMs: Long? = null,
    val cachedSectionKey: String? = null,
)

/** Bucket key `(serverId, sectionKey, utcAddedDay)` for checking bulk-imported movie days in `media_items_cache`. */
data class MovieImportDayBucket(
    val serverId: String,
    val sectionKey: String,
    val utcAddedDay: Long,
)

/** Full projection of a personal play across all media types for the Wrapped Patterns engine. */
data class PersonalPatternPlayRow(
    val serverId: String,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val parentTitle: String?,
    val grandparentTitle: String?,
    val parentIndex: Int?,
    val mediaIndex: Int?,
    val year: Int?,
    val thumbPath: String?,
    val durationMs: Long,
    val watchedDurationSec: Int,
    val pausedDurationSec: Int,
    val completionPercent: Double,
    val isWatched: Boolean,
    val bandwidthKbps: Int?,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
    val addedAtMs: Long? = null,
    val cachedSectionKey: String? = null,
    val fileSizeBytes: Long? = null,
    val grandparentRatingKey: String? = null,
    val videoResolution: String? = null,
    val playerPlatform: String? = null,
    val playerName: String? = null,
    val location: String? = null,
    val playerProduct: String? = null,
    val playId: String = "",
)

/** Lightweight prior-year play projection for multi-year pattern detectors (rituals, rewatches, slow burn, discovery). */
data class PriorMediaPlayRow(
    val mediaType: String,
    val title: String,
    val grandparentTitle: String?,
    val year: Int?,
    val parentIndex: Int?,
    val mediaIndex: Int?,
    val durationMs: Long,
    val watchedDurationSec: Int,
    val isWatched: Boolean,
    val stoppedAtMs: Long,
    val serverId: String? = null,
    val ratingKey: String? = null,
    val grandparentRatingKey: String? = null,
)

/** Per-title aggregated prior history (`stopped_at_ms < beforeMs`) for a movie or show watched in the target year. */
data class PriorTitlePatternSummary(
    val mediaType: String,
    val mediaKey: String,
    val latestCompletedAtMs: Long? = null,
    val completedDates: Set<LocalDate> = emptySet(),
    val episodeProgressYears: Set<Int> = emptySet(),
    val maxSeason: Int? = null,
    val maxEpisode: Int? = null,
)

/**
 * Bounded SQL-aggregated prior-history summary for multi-year Wrapped pattern detectors, avoiding
 * hydrating every lifetime `PriorMediaPlayRow` into JVM heap for power users.
 */
data class PriorHistoryPatternSummary(
    val hasAnyPriorPlays: Boolean = false,
    val completedMovieCount: Int = 0,
    val completedEpisodeCount: Int = 0,
    val totalWatchedDurationSec: Long = 0L,
    val watchedDurationSecByYear: Map<Int, Long> = emptyMap(),
    val titlesByKey: Map<String, PriorTitlePatternSummary> = emptyMap(),
    val priorGenresByTitle: Map<String, List<String>> = emptyMap(),
) {
    companion object {
        val EMPTY = PriorHistoryPatternSummary()
    }
}

enum class TopStatsEntity(
    val code: String,
) {
    MOVIES("movies"),
    SHOWS("shows"),
    ARTISTS("artists"),
    CHANNELS("channels"),
    USERS("users"),
}

enum class TopStatsSortBy(
    val code: String,
) {
    PLAYS("plays"),
    DURATION("duration"),
    UNIQUE_VIEWERS("uniqueViewers"),
}

data class TopStatsQuery(
    val entity: TopStatsEntity,
    val sortBy: TopStatsSortBy = TopStatsSortBy.PLAYS,
    val serverId: String? = null,
    val librarySectionKey: String? = null,
    val userIds: Set<String>? = null,
    val fromMs: Long? = null,
    val toMs: Long? = null,
    val limit: Int = 10,
    val offset: Int = 0,
    val includeUniqueViewers: Boolean = true,
)

data class TopStatRow(
    val key: String,
    val title: String,
    val ratingKey: String? = null,
    val year: Int? = null,
    val serverId: String? = null,
    val librarySectionKey: String? = null,
    val thumbPath: String? = null,
    val userId: String? = null,
    val playCount: Long,
    val watchDurationSec: Long,
    val uniqueViewers: Int? = null,
    val lastWatchedAtMs: Long,
)

data class TopStatsPageRecord(
    val items: List<TopStatRow>,
    val totalCount: Long,
) {
    companion object {
        val EMPTY = TopStatsPageRecord(emptyList(), 0L)
    }
}
