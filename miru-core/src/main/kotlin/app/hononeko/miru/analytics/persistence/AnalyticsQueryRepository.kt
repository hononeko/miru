@file:Suppress("TooManyFunctions")

package app.hononeko.miru.analytics.persistence

import app.hononeko.miru.analytics.rollup.BULK_IMPORT_MOVIE_DAY_THRESHOLD
import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ClientStatsGroup
import app.hononeko.miru.persistence.model.ClientStatsRow
import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyMediaBucketRow
import app.hononeko.miru.persistence.model.DailyMediaPlayRow
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
import app.hononeko.miru.persistence.model.HourlyPlayBucket
import app.hononeko.miru.persistence.model.HourlyUserPlayBucket
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.OverviewStatsRow
import app.hononeko.miru.persistence.model.PersonalMoviePlayRow
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PlaybackHistoryStatsRow
import app.hononeko.miru.persistence.model.PriorHistoryPatternSummary
import app.hononeko.miru.persistence.model.PriorMediaPlayRow
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaRankingStrategy
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopMediaStatsRollup
import app.hononeko.miru.persistence.model.TopMusicStatsRollup
import app.hononeko.miru.persistence.model.TopStatsPageRecord
import app.hononeko.miru.persistence.model.TopStatsQuery
import app.hononeko.miru.persistence.model.TranscodeCauseStatsGroup
import arrow.core.Either
import java.time.ZoneId

/**
 * Pure read-only analytics query port.
 *
 * All methods are intentionally abstract so production adapters must provide explicit SQL/rollup
 * implementations without silent in-memory full-scan fallbacks or no-op defaults. Test suites needing
 * an in-memory raw-row reference implementation should use `InMemoryAnalyticsQueryRepository` from
 * `:miru-core` `testFixtures`.
 */
interface AnalyticsQueryRepository {
    suspend fun listForStats(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryStatsRow>>

    suspend fun forEachStatsRow(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        onRow: (PlaybackHistoryStatsRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit>

    suspend fun forEachOverviewStatsRow(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        onRow: (OverviewStatsRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit>

    suspend fun forEachClientStatsRow(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        onRow: (ClientStatsRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit>

    suspend fun forEachHeatmapSample(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        onRow: (stoppedAtMs: Long, watchedDurationSec: Int) -> Unit,
    ): Either<MiruError.PersistenceError, Unit>

    /** Plays and watch time per UTC hour, for plays that stopped within the range, in no particular order. */
    suspend fun aggregatePlaysByUtcHour(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
    ): Either<MiruError.PersistenceError, List<HourlyPlayBucket>>

    /** Plays and watch time per UTC hour and raw media user id, in no particular order. */
    suspend fun aggregatePlaysByUtcHourAndUser(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
    ): Either<MiruError.PersistenceError, List<HourlyUserPlayBucket>>

    /** Lightweight unordered stream of `(stoppedAtMs, userId, watchedDurationSec)` for fractional-hour local-day bucketing. */
    suspend fun forEachLocalDayUserSample(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        onRow: (stoppedAtMs: Long, userId: String, watchedDurationSec: Int) -> Unit,
    ): Either<MiruError.PersistenceError, Unit>

    /** The plays [forEachClientStatsRow] streams, grouped where every column except the watch time is the same. */
    suspend fun forEachClientStatsGroup(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        onGroup: (ClientStatsGroup) -> Unit,
    ): Either<MiruError.PersistenceError, Unit>

    /** Plays grouped by all telemetry & cause columns needed for root-cause transcode analytics. */
    suspend fun forEachTranscodeCauseStatsGroup(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        excludeDirectPlay: Boolean = false,
        onGroup: (TranscodeCauseStatsGroup) -> Unit,
    ): Either<MiruError.PersistenceError, Unit>

    /** Daily play/duration totals (optionally per raw user id) and decision/completion totals across the window. */
    suspend fun aggregateDailyPlaybackStats(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        includePerDayUsers: Boolean = true,
        includeDailyBuckets: Boolean = true,
    ): Either<MiruError.PersistenceError, DailyPlaybackStatsRollup>

    /** Distinct raw media `user_id`s with at least one play in the stats window. */
    suspend fun listActiveUserIds(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
    ): Either<MiruError.PersistenceError, Set<String>>

    /** Platform, client, library, and `(player, platform)` breakdowns across the stats window. */
    suspend fun aggregateDailyDimensionStats(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        includeLibraries: Boolean = false,
        includeClients: Boolean = false,
        includePlayerPlatforms: Boolean = false,
    ): Either<MiruError.PersistenceError, DailyDimensionStatsRollup>

    /** Loads `media_user_id -> account_id` links for canonical viewer grouping. */
    suspend fun loadCanonicalViewerLinks(): Either<MiruError.PersistenceError, Map<String, String>>

    /** Top movies, top shows, and unique movie/show counts across the stats window. */
    suspend fun aggregateTopMediaStats(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        metric: TopMediaSortMetric = TopMediaSortMetric.PLAYS,
        limit: Int = 10,
        movieMetric: TopMediaSortMetric = metric,
        showMetric: TopMediaSortMetric = metric,
        rankingStrategy: TopMediaRankingStrategy = TopMediaRankingStrategy.OVERVIEW,
        watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    ): Either<MiruError.PersistenceError, TopMediaStatsRollup>

    /** Most rewatched items (per-canonical-viewer `E >= 2`) across the stats window. */
    suspend fun aggregateMostRewatched(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        metric: TopMediaSortMetric = TopMediaSortMetric.PLAYS,
        limit: Int = 10,
        watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    ): Either<MiruError.PersistenceError, List<RewatchedMediaRollupCandidate>>

    /** Aggregated music listening totals and ranked top tracks across the stats window. */
    suspend fun aggregateTopMusicStats(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        metric: TopMediaSortMetric = TopMediaSortMetric.PLAYS,
        limit: Int = 10,
    ): Either<MiruError.PersistenceError, TopMusicStatsRollup>

    /** Streams plays needed to compute short-range (`7d`/`30d`/`90d`) per-day top media breakdowns. */
    suspend fun forEachDailyMediaPlay(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        onRow: (DailyMediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit>

    /**
     * Streams plays pre-aggregated into `(timeBucket, serverId, userId, mediaDimId)` buckets of width
     * [bucketWidthMs] (`86_400_000L` for UTC daily or `3_600_000L` for whole-hour local timezones),
     * preserving exact `(maxStoppedAtMs, maxId)` tie-breaking.
     */
    suspend fun forEachDailyMediaBucket(
        bucketWidthMs: Long,
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        onBucket: (DailyMediaBucketRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit>

    /**
     * Aggregates plays within a single calendar-day window `[fromMs, toMs]` by `(serverId, userId, mediaDimId)`,
     * preserving exact `(maxStoppedAtMs, maxId)` tie-breaking without epoch-division bucketing so it works
     * identically for UTC, whole-hour, fractional-hour, and DST transition days.
     */
    suspend fun listDailyMediaBucketsForWindow(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long,
        toMs: Long,
    ): Either<MiruError.PersistenceError, List<DailyMediaBucketRow>>

    /** Personal movie plays for Wrapped highlights, left-joined with `media_items_cache` for arrival timestamps. */
    suspend fun listPersonalMoviePlaysForHighlights(
        serverId: String? = null,
        userIds: Set<String>,
        fromMs: Long,
        toMs: Long,
    ): Either<MiruError.PersistenceError, List<PersonalMoviePlayRow>>

    /** Returns `(serverId, sectionKey, utcAddedDay)` buckets with more than [threshold] cached movies added that day. */
    suspend fun findBulkImportedMovieDays(
        buckets: Set<MovieImportDayBucket>,
        threshold: Int = BULK_IMPORT_MOVIE_DAY_THRESHOLD,
    ): Either<MiruError.PersistenceError, Set<MovieImportDayBucket>>

    /** All personal plays across linked servers in `[fromMs, toMs]` for the Wrapped Patterns & Highlights engines. */
    suspend fun listPersonalPlaysForPatterns(
        userIds: Set<String>,
        fromMs: Long,
        toMs: Long,
        maxRows: Int? = null,
    ): Either<MiruError.PersistenceError, List<PersonalPatternPlayRow>>

    /** Lightweight prior-year plays (`stopped_at_ms < beforeMs`) for multi-year Wrapped pattern detectors. */
    suspend fun listPersonalPriorHistoryForPatterns(
        userIds: Set<String>,
        beforeMs: Long,
    ): Either<MiruError.PersistenceError, List<PriorMediaPlayRow>>

    /**
     * Bounded SQL-aggregated prior-history summary (`stopped_at_ms < beforeMs`) for Wrapped pattern detectors.
     * Returns `null` when unsupported by an in-memory test double so callers fall back to [listPersonalPriorHistoryForPatterns].
     */
    suspend fun summarizePersonalPriorHistoryForPatterns(
        userIds: Set<String>,
        beforeMs: Long,
        timeZone: ZoneId,
        candidateMovieKeys: Set<String> = emptySet(),
        candidateShowKeys: Set<String> = emptySet(),
        includePriorGenresFromCache: Boolean = true,
        beforePlayId: String? = null,
    ): Either<MiruError.PersistenceError, PriorHistoryPatternSummary?>

    /** Distinct `user_id` values with at least one play in `[fromMs, toMs]`. */
    suspend fun findActiveUserIdsInWindow(
        fromMs: Long,
        toMs: Long,
    ): Either<MiruError.PersistenceError, Set<String>>

    /**
     * Flexible paginated ranked statistics query across movies, shows, artists, channels, and users.
     */
    suspend fun queryTopStats(
        query: TopStatsQuery,
        anonymousServerIds: Set<String> = emptySet(),
    ): Either<MiruError.PersistenceError, TopStatsPageRecord>
}
