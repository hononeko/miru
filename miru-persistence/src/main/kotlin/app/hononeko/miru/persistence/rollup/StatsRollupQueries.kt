@file:Suppress("TooManyFunctions")

package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.analytics.rollup.BULK_IMPORT_MOVIE_DAY_THRESHOLD
import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.analytics.rollup.rewatchedCandidateComparator
import app.hononeko.miru.analytics.rollup.topCandidateComparator
import app.hononeko.miru.analytics.rollup.topTrackCandidateComparator
import app.hononeko.miru.analytics.rollup.EFFECTIVE_COMPLETIONS_OFFSET_BP
import app.hononeko.miru.analytics.rollup.MILLIS_PER_UTC_DAY
import app.hononeko.miru.analytics.rollup.MONTHS_PER_YEAR
import app.hononeko.miru.analytics.rollup.effectiveCompletions
import app.hononeko.miru.analytics.rollup.effectiveCompletionsDivisor
import app.hononeko.miru.analytics.rollup.hybridSublinearWeight
import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.analytics.rollup.rollupUtcHour
import app.hononeko.miru.analytics.rollup.watchRatioToBp
import app.hononeko.miru.domain.EffectiveStreamDecision
import app.hononeko.miru.domain.MOVIE_KEY_YEAR_SEPARATOR
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.classifyStreamDecision
import app.hononeko.miru.domain.foldTitleForGraph
import app.hononeko.miru.domain.normalizeClientKey
import app.hononeko.miru.domain.normalizeLiveTvChannelKey
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.domain.normalizePlatformKey
import app.hononeko.miru.domain.normalizePlayerPlatformKey
import app.hononeko.miru.domain.normalizeShowKey
import app.hononeko.miru.domain.normalizeShowTitle
import app.hononeko.miru.domain.normalizeTrackKey
import app.hononeko.miru.domain.parseMovieKey
import app.hononeko.miru.domain.parsePlayerPlatformKey
import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.DecisionRollupBucket
import app.hononeko.miru.persistence.model.DimensionCountDuration
import app.hononeko.miru.persistence.model.HourlyPlayBucket
import app.hononeko.miru.persistence.model.HourlyUserPlayBucket
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.PersonalMoviePlayRow
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaRankingStrategy
import app.hononeko.miru.persistence.model.TopMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopMediaStatsRollup
import app.hononeko.miru.persistence.model.TopMoviesRankingMode
import app.hononeko.miru.persistence.model.TopMusicStatsRollup
import app.hononeko.miru.persistence.model.TopTrackRollupCandidate
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.sql.PreparedStatement

private const val SECONDS_PER_HOUR = 3_600.0
private const val REWATCH_RATING_KEY_CHUNK_SIZE = 500
private const val MEDIA_DIM_LOOKUP_CHUNK_SIZE = 500
private const val RECENT_META_SCAN_LIMIT = 2_500
private const val RECENT_META_FETCH_SIZE = 250
private const val PERSONAL_VIEWER_KEY = "__personal__"

data class StatsQueryScope(
    val serverId: String?,
    val userIds: Set<String>?,
    val fromMs: Long?,
    val toMs: Long?,
)

private data class SqlFilterClause(
    val whereSql: String,
    val params: List<Any>,
)

private data class RankedMediaKey(
    val key: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val completedPlays: Long = 0L,
    val watchRatioBp: Long = 0L,
    val effectiveCompletions: Long = 0L,
    val uniqueViewers: Int? = null,
    val hybridScore: Double = 0.0,
)

private data class RankedRewatchKey(
    val key: String,
    val isMovie: Boolean,
    val playCount: Long,
    val watchDurationSec: Long,
    val completedPlayCount: Long,
    val rewatchCount: Long,
    val uniqueRewatchers: Int?,
)

internal data class StreamTechDimAggregate(
    val deviceDimId: Int,
    val streamProfileDimId: Int,
    val playCount: Long,
    val watchDurationSec: Long,
)

data class LatestPlayMeta(
    val serverId: String,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val grandparentTitle: String?,
    val thumbServerId: String?,
    val thumbRatingKey: String?,
    val thumbPath: String?,
    val year: Int? = null,
)

private fun isPostgresConnection(jdbc: Connection): Boolean =
    jdbc.metaData.databaseProductName.equals("PostgreSQL", ignoreCase = true)

private fun bigintCast(jdbc: Connection): String = if (isPostgresConnection(jdbc)) "::bigint" else ""

private fun watchedTrueSql(jdbc: Connection): String = if (isPostgresConnection(jdbc)) "TRUE" else "1"

private const val DIM_ID_MASK = 0xFFFF_FFFFL
private const val DIM_ID_SHIFT = 32

private fun packDimPair(
    deviceDimId: Int,
    streamProfileDimId: Int,
): Long = (deviceDimId.toLong() shl DIM_ID_SHIFT) or (streamProfileDimId.toLong() and DIM_ID_MASK)

/**
 * Aggregates `(device_dim_id, stream_profile_dim_id)` play counts and watch seconds across [scope]
 * using `monthly_stream_tech_rollups` for full UTC months and `playback_history` only for partial
 * boundary months.
 */
internal fun queryMonthlyStreamTechRollup(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
): List<StreamTechDimAggregate> {
    val split = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    if (split.isEmpty) return emptyList()

    val jdbc = tx.connection.connection as Connection
    val cast = bigintCast(jdbc)

    if (split.isFullMonthsOnly) {
        val filter = buildMonthlyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth)
        val sql =
            "SELECT device_dim_id, stream_profile_dim_id, SUM(play_count)$cast, SUM(watch_duration_sec)$cast " +
                "FROM monthly_stream_tech_rollups ${filter.whereSql} " +
                "GROUP BY device_dim_id, stream_profile_dim_id"
        val results = ArrayList<StreamTechDimAggregate>()
        jdbc.prepareStatement(sql).use { stmt ->
            bindParams(stmt, filter.params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    results +=
                        StreamTechDimAggregate(
                            deviceDimId = rs.getInt(1),
                            streamProfileDimId = rs.getInt(2),
                            playCount = rs.getLong(3),
                            watchDurationSec = rs.getLong(4),
                        )
                }
            }
        }
        return results
    }

    val totals = HashMap<Long, LongArray>()
    if (split.hasFullMonths) {
        val filter = buildMonthlyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth)
        val sql =
            "SELECT device_dim_id, stream_profile_dim_id, SUM(play_count)$cast, SUM(watch_duration_sec)$cast " +
                "FROM monthly_stream_tech_rollups ${filter.whereSql} " +
                "GROUP BY device_dim_id, stream_profile_dim_id"
        jdbc.prepareStatement(sql).use { stmt ->
            bindParams(stmt, filter.params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val key = packDimPair(rs.getInt(1), rs.getInt(2))
                    val arr = totals.getOrPut(key) { LongArray(2) }
                    arr[0] += rs.getLong(3)
                    arr[1] += rs.getLong(4)
                }
            }
        }
    }

    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        val filter = buildHistorySqlFilter(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs))
        val sql =
            "SELECT device_dim_id, stream_profile_dim_id, COUNT(*)$cast, COALESCE(SUM(watched_duration_sec)$cast, 0) " +
                "FROM playback_history ${filter.whereSql} " +
                "GROUP BY device_dim_id, stream_profile_dim_id"
        jdbc.prepareStatement(sql).use { stmt ->
            bindParams(stmt, filter.params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val key = packDimPair(rs.getInt(1), rs.getInt(2))
                    val arr = totals.getOrPut(key) { LongArray(2) }
                    arr[0] += rs.getLong(3)
                    arr[1] += rs.getLong(4)
                }
            }
        }
    }

    return totals.entries.map { (packed, vals) ->
        StreamTechDimAggregate(
            deviceDimId = (packed ushr DIM_ID_SHIFT).toInt(),
            streamProfileDimId = (packed and DIM_ID_MASK).toInt(),
            playCount = vals[0],
            watchDurationSec = vals[1],
        )
    }
}

/**
 * Aggregates play counts and watch seconds per UTC hour across [scope] using
 * `server_hourly_playback_rollups` (when unscoped by user) or `hourly_playback_rollups`,
 * falling back to `playback_history` only for partial boundary hours.
 */
internal fun queryHourlyPlaybackRollup(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
): List<HourlyPlayBucket> {
    val split = splitRangeByUtcHour(scope.fromMs, scope.toMs)
    if (split.isEmpty) return emptyList()

    val jdbc = tx.connection.connection as Connection
    val cast = bigintCast(jdbc)
    val table = if (scope.userIds == null) HourlyRollupTable.SERVER else HourlyRollupTable.USER

    if (split.isFullHoursOnly) {
        val results = ArrayList<HourlyPlayBucket>()
        forEachFullHourlyPlaybackSql(jdbc, cast, table, scope, split) { utcHour, plays, watchSec ->
            results += HourlyPlayBucket(utcHour, playCount = plays, watchDurationSec = watchSec)
        }
        return results
    }

    val totals = HashMap<Long, LongArray>()
    if (split.hasFullHours) {
        forEachFullHourlyPlaybackSql(jdbc, cast, table, scope, split) { utcHour, plays, watchSec ->
            addDimensionCounts(totals, utcHour, plays, watchSec)
        }
    }
    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialHourlyPlaybackSql(jdbc, cast, scope, partial, totals)
    }

    return totals.entries.map { (utcHour, vals) ->
        HourlyPlayBucket(utcHour = utcHour, playCount = vals[0], watchDurationSec = vals[1])
    }
}

private enum class HourlyRollupTable(
    val tableName: String,
) {
    SERVER("server_hourly_playback_rollups"),
    USER("hourly_playback_rollups"),
}

@Suppress("LongParameterList")
private inline fun forEachFullHourlyPlaybackSql(
    jdbc: Connection,
    cast: String,
    table: HourlyRollupTable,
    scope: StatsQueryScope,
    split: HourlyRangeSplit,
    onRow: (utcHour: Long, plays: Long, watchSec: Long) -> Unit,
) {
    val filter = buildHourlyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromHour, split.fullToHour)
    val canSkipGroupBy = scope.userIds == null && scope.serverId != null
    val sql =
        if (canSkipGroupBy) {
            "SELECT utc_hour, play_count, watch_duration_sec FROM ${table.tableName} ${filter.whereSql}"
        } else {
            "SELECT utc_hour, SUM(play_count)$cast, SUM(watch_duration_sec)$cast " +
                "FROM ${table.tableName} ${filter.whereSql} GROUP BY utc_hour"
        }
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                onRow(rs.getLong(1), rs.getLong(2), rs.getLong(3))
            }
        }
    }
}

private fun foldPartialHourlyPlaybackSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    partial: TimeRange,
    totals: MutableMap<Long, LongArray>,
) {
    val targetHour = rollupUtcHour(partial.fromMs)
    val filter = buildHistorySqlFilter(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs))
    val sql =
        "SELECT COUNT(*)$cast, COALESCE(SUM(watched_duration_sec)$cast, 0) FROM playback_history ${filter.whereSql}"
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            if (rs.next()) {
                val plays = rs.getLong(1)
                if (plays > 0L) {
                    addDimensionCounts(totals, targetHour, plays, rs.getLong(2))
                }
            }
        }
    }
}

/**
 * Aggregates play counts and watch seconds per `(utc_hour, user_id)` across [scope] using
 * `hourly_playback_rollups` for full UTC hours and `playback_history` only for partial boundary hours.
 */
internal fun queryHourlyUserPlaybackRollup(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
): List<HourlyUserPlayBucket> {
    val split = splitRangeByUtcHour(scope.fromMs, scope.toMs)
    if (split.isEmpty) return emptyList()

    val jdbc = tx.connection.connection as Connection
    val cast = bigintCast(jdbc)

    if (split.isFullHoursOnly) {
        val filter = buildHourlyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromHour, split.fullToHour)
        val sql =
            if (scope.serverId != null) {
                "SELECT utc_hour, user_id, play_count, watch_duration_sec FROM hourly_playback_rollups ${filter.whereSql}"
            } else {
                "SELECT utc_hour, user_id, SUM(play_count)$cast, SUM(watch_duration_sec)$cast " +
                    "FROM hourly_playback_rollups ${filter.whereSql} GROUP BY utc_hour, user_id"
            }
        val results = ArrayList<HourlyUserPlayBucket>()
        jdbc.prepareStatement(sql).use { stmt ->
            bindParams(stmt, filter.params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    results +=
                        HourlyUserPlayBucket(
                            utcHour = rs.getLong(1),
                            userId = rs.getString(2),
                            playCount = rs.getLong(3),
                            watchDurationSec = rs.getLong(4),
                        )
                }
            }
        }
        return results
    }

    val totals = HashMap<Pair<Long, String>, LongArray>()
    if (split.hasFullHours) {
        val filter = buildHourlyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromHour, split.fullToHour)
        val sql =
            if (scope.serverId != null) {
                "SELECT utc_hour, user_id, play_count, watch_duration_sec FROM hourly_playback_rollups ${filter.whereSql}"
            } else {
                "SELECT utc_hour, user_id, SUM(play_count)$cast, SUM(watch_duration_sec)$cast " +
                    "FROM hourly_playback_rollups ${filter.whereSql} GROUP BY utc_hour, user_id"
            }
        jdbc.prepareStatement(sql).use { stmt ->
            bindParams(stmt, filter.params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    addDimensionCounts(totals, rs.getLong(1) to rs.getString(2), rs.getLong(3), rs.getLong(4))
                }
            }
        }
    }

    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        val targetHour = rollupUtcHour(partial.fromMs)
        val filter = buildHistorySqlFilter(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs))
        val sql =
            "SELECT user_id, COUNT(*)$cast, COALESCE(SUM(watched_duration_sec)$cast, 0) " +
                "FROM playback_history ${filter.whereSql} GROUP BY user_id"
        jdbc.prepareStatement(sql).use { stmt ->
            bindParams(stmt, filter.params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    addDimensionCounts(totals, targetHour to rs.getString(1), rs.getLong(2), rs.getLong(3))
                }
            }
        }
    }

    return totals.entries.map { (key, vals) ->
        HourlyUserPlayBucket(
            utcHour = key.first,
            userId = key.second,
            playCount = vals[0],
            watchDurationSec = vals[1],
        )
    }
}

internal fun queryDailyPlaybackRollup(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    includePerDayUsers: Boolean,
    includeDailyBuckets: Boolean = true,
): DailyPlaybackStatsRollup {
    val daySplit = splitRangeByUtcDay(scope.fromMs, scope.toMs)
    if (daySplit.isEmpty) return DailyPlaybackStatsRollup.EMPTY

    val monthSplit = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    val jdbc = tx.connection.connection as Connection
    val cast = bigintCast(jdbc)

    val (decisions, partialExcludedPlays) = queryDecisionsRollup(jdbc, cast, scope, monthSplit)
    val fullMonthExcludedPlays =
        if (monthSplit.isFullMonthsOnly || monthSplit.hasFullMonths) {
            queryFullMonthCompletionExcludedPlays(jdbc, cast, scope, monthSplit)
        } else {
            0L
        }
    val dailyBuckets =
        if (includeDailyBuckets) {
            queryDailyBucketsRollup(jdbc, cast, scope, daySplit, includePerDayUsers)
        } else {
            emptyList()
        }

    return DailyPlaybackStatsRollup(
        decisions = decisions,
        dailyBuckets = dailyBuckets,
        completionExcludedPlays = fullMonthExcludedPlays + partialExcludedPlays,
    )
}

/**
 * Returns distinct raw `user_id`s with at least one play matching [scope], using `monthly_decision_rollups`
 * for whole UTC months and `playback_history` only for boundary partial months.
 */
internal fun queryActiveUserIdsRollup(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
): Set<String> {
    val monthSplit = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    if (monthSplit.isEmpty) return emptySet()

    val jdbc = tx.connection.connection as Connection
    val activeUserIds = HashSet<String>()
    if (monthSplit.isFullMonthsOnly || monthSplit.hasFullMonths) {
        val filter = buildMonthlyRollupSqlFilter(scope.serverId, scope.userIds, monthSplit.fullFromMonth, monthSplit.fullToMonth)
        val sql = "SELECT DISTINCT user_id FROM monthly_decision_rollups ${filter.whereSql}"
        jdbc.prepareStatement(sql).use { stmt ->
            bindParams(stmt, filter.params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    activeUserIds += rs.getString(1)
                }
            }
        }
    }
    for (partial in listOfNotNull(monthSplit.partialStart, monthSplit.partialEnd)) {
        val filter = buildHistorySqlFilter(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs))
        val sql = "SELECT DISTINCT user_id FROM playback_history ${filter.whereSql}"
        jdbc.prepareStatement(sql).use { stmt ->
            bindParams(stmt, filter.params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    activeUserIds += rs.getString(1)
                }
            }
        }
    }
    return activeUserIds
}

private fun queryFullMonthCompletionExcludedPlays(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
): Long {
    val filter = buildMonthlyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth)
    val whereSql =
        if (filter.whereSql.isBlank()) {
            "WHERE dimension_type = '$ROLLUP_DIM_COMPLETION_EXCLUDED'"
        } else {
            "${filter.whereSql} AND dimension_type = '$ROLLUP_DIM_COMPLETION_EXCLUDED'"
        }
    val sql = "SELECT COALESCE(SUM(play_count)$cast, 0) FROM monthly_dimension_rollups $whereSql"
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            return if (rs.next()) rs.getLong(1) else 0L
        }
    }
}

private fun queryDecisionsRollup(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
): Pair<List<DecisionRollupBucket>, Long> {
    if (split.isFullMonthsOnly) {
        val filter = buildMonthlyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth)
        val sql =
            "SELECT stream_decision, hw_transcode, SUM(play_count)$cast, SUM(watch_duration_sec)$cast, " +
                "SUM(completed_plays)$cast, SUM(completion_percent_bp)$cast " +
                "FROM monthly_decision_rollups ${filter.whereSql} GROUP BY stream_decision, hw_transcode"
        val results = ArrayList<DecisionRollupBucket>(8)
        jdbc.prepareStatement(sql).use { stmt ->
            bindParams(stmt, filter.params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    results +=
                        DecisionRollupBucket(
                            streamDecision = rs.getString(1),
                            hwTranscode = rs.getBoolean(2),
                            playCount = rs.getLong(3),
                            watchDurationSec = rs.getLong(4),
                            completedPlays = rs.getLong(5),
                            completionPercentBp = rs.getLong(6),
                        )
                }
            }
        }
        return results to 0L
    }

    val decisions = HashMap<Pair<String, Boolean>, LongArray>()
    if (split.hasFullMonths) {
        val filter = buildMonthlyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth)
        val sql =
            "SELECT stream_decision, hw_transcode, SUM(play_count)$cast, SUM(watch_duration_sec)$cast, " +
                "SUM(completed_plays)$cast, SUM(completion_percent_bp)$cast " +
                "FROM monthly_decision_rollups ${filter.whereSql} GROUP BY stream_decision, hw_transcode"
        jdbc.prepareStatement(sql).use { stmt ->
            bindParams(stmt, filter.params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    addDecisionCounts(
                        target = decisions,
                        decision = rs.getString(1),
                        hwTranscode = rs.getBoolean(2),
                        plays = rs.getLong(3),
                        watchSec = rs.getLong(4),
                        completed = rs.getLong(5),
                        bp = rs.getLong(6),
                    )
                }
            }
        }
    }

    var partialExcludedPlays = 0L
    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        partialExcludedPlays += foldPartialDecisionsSql(jdbc, scope, partial, decisions)
    }

    return decisions.entries.map { (key, vals) ->
        DecisionRollupBucket(
            streamDecision = key.first,
            hwTranscode = key.second,
            playCount = vals[0],
            watchDurationSec = vals[1],
            completedPlays = vals[2],
            completionPercentBp = vals[3],
        )
    } to partialExcludedPlays
}

private fun foldPartialDecisionsSql(
    jdbc: Connection,
    scope: StatsQueryScope,
    partial: TimeRange,
    decisions: MutableMap<Pair<String, Boolean>, LongArray>,
): Long {
    val filter = buildHistorySqlFilter(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), prefix = SqlColumnPrefix.P)
    val sql =
        "SELECT s.stream_decision, s.video_decision, s.audio_decision, s.hw_transcode, s.media_type, " +
            "p.watched_duration_sec, p.is_watched, p.completion_percent " +
            "FROM playback_history p " +
            "JOIN history_stream_profile_dim s ON s.id = p.stream_profile_dim_id " +
            filter.whereSql
    var excludedPlays = 0L
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val mediaType = rs.getString(5)
                if (!MediaPlaybackSemantics.supportsCompletionPercent(mediaType)) {
                    excludedPlays++
                }
                val effective =
                    classifyStreamDecision(
                        streamDecision = rs.getString(1),
                        videoDecision = rs.getString(2),
                        audioDecision = rs.getString(3),
                        hwTranscode = rs.getBoolean(4),
                        mediaType = mediaType,
                    )
                val watchSec = rs.getInt(6).toLong()
                val completed = if (rs.getBoolean(7)) 1L else 0L
                val bp = effectiveCompletionPercentBp(mediaType, rs.getDouble(8))
                addDecisionCounts(
                    target = decisions,
                    decision = effective.rollupKey,
                    hwTranscode = effective == EffectiveStreamDecision.HW_TRANSCODE,
                    plays = 1L,
                    watchSec = watchSec,
                    completed = completed,
                    bp = bp,
                )
            }
        }
    }
    return excludedPlays
}

private fun queryDailyBucketsRollup(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: DailyRangeSplit,
    includePerDayUsers: Boolean,
): List<DailyUserRollupBucket> {
    if (split.isFullDaysOnly) {
        val results = ArrayList<DailyUserRollupBucket>(if (includePerDayUsers) 1_024 else 384)
        forEachFullDailyBucketSql(jdbc, cast, scope, split, includePerDayUsers) { utcDay, userId, plays, watchSec ->
            results += DailyUserRollupBucket(utcDay, userId, plays, watchSec)
        }
        return results
    }

    val daily = HashMap<Pair<Long, String?>, LongArray>()
    if (split.hasFullDays) {
        forEachFullDailyBucketSql(jdbc, cast, scope, split, includePerDayUsers) { utcDay, userId, plays, watchSec ->
            addDailyCounts(daily, utcDay, userId, plays, watchSec)
        }
    }

    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialDailyBucketsSql(jdbc, scope, partial, includePerDayUsers, daily)
    }

    return daily.entries.map { (key, vals) ->
        DailyUserRollupBucket(
            utcDay = key.first,
            userId = key.second,
            playCount = vals[0],
            watchDurationSec = vals[1],
        )
    }
}

@Suppress("LongParameterList")
private inline fun forEachFullDailyBucketSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: DailyRangeSplit,
    includePerDayUsers: Boolean,
    onRow: (utcDay: Long, userId: String?, plays: Long, watchSec: Long) -> Unit,
) {
    val filter = buildDailyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromDay, split.fullToDay)
    val sql =
        if (includePerDayUsers) {
            "SELECT utc_day, user_id, play_count, watch_duration_sec FROM daily_playback_rollups ${filter.whereSql}"
        } else {
            "SELECT utc_day, SUM(play_count)$cast, SUM(watch_duration_sec)$cast " +
                "FROM daily_playback_rollups ${filter.whereSql} GROUP BY utc_day"
        }
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                if (includePerDayUsers) {
                    onRow(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4))
                } else {
                    onRow(rs.getLong(1), null, rs.getLong(2), rs.getLong(3))
                }
            }
        }
    }
}

private fun foldPartialDailyBucketsSql(
    jdbc: Connection,
    scope: StatsQueryScope,
    partial: TimeRange,
    includePerDayUsers: Boolean,
    daily: MutableMap<Pair<Long, String?>, LongArray>,
) {
    val filter = buildHistorySqlFilter(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs))
    val sql =
        if (includePerDayUsers) {
            "SELECT stopped_at_ms, user_id, watched_duration_sec FROM playback_history ${filter.whereSql}"
        } else {
            "SELECT stopped_at_ms, watched_duration_sec FROM playback_history ${filter.whereSql}"
        }
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val utcDay = rollupUtcDay(rs.getLong(1))
                if (includePerDayUsers) {
                    addDailyCounts(daily, utcDay, rs.getString(2), 1L, rs.getInt(3).toLong())
                } else {
                    addDailyCounts(daily, utcDay, null, 1L, rs.getInt(2).toLong())
                }
            }
        }
    }
}

internal fun queryDailyDimensionRollup(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    includeLibraries: Boolean,
    includeClients: Boolean,
    includePlayerPlatforms: Boolean = false,
): DailyDimensionStatsRollup {
    val split = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    if (split.isEmpty) return DailyDimensionStatsRollup.EMPTY

    val jdbc = tx.connection.connection as Connection
    val cast = bigintCast(jdbc)
    val platforms = HashMap<String, LongArray>()
    val clients = HashMap<String, LongArray>()
    val libraries = HashMap<Pair<String, String?>, LongArray>()
    val playerPlatforms = HashMap<Pair<String, String?>, LongArray>()

    if (split.hasFullMonths) {
        val requestedTypes =
            buildList(4) {
                add(ROLLUP_DIM_PLATFORM)
                if (includeClients) add(ROLLUP_DIM_CLIENT)
                if (includeLibraries) add(ROLLUP_DIM_LIBRARY)
                if (includePlayerPlatforms) add(ROLLUP_DIM_PLAYER_PLATFORM)
            }
        queryMonthlyDimensionsSql(
            jdbc = jdbc,
            cast = cast,
            scope = scope,
            split = split,
            requestedTypes = requestedTypes,
            platforms = platforms,
            clients = clients,
            libraries = libraries,
            playerPlatforms = playerPlatforms,
        )
    }

    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialMonthlyDimensionsSql(
            jdbc = jdbc,
            scope = scope,
            partial = partial,
            includeLibraries = includeLibraries,
            includeClients = includeClients,
            includePlayerPlatforms = includePlayerPlatforms,
            platforms = platforms,
            clients = clients,
            libraries = libraries,
            playerPlatforms = playerPlatforms,
        )
    }

    return DailyDimensionStatsRollup(
        platforms = platforms.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
        clients = clients.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
        libraries = libraries.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
        playerPlatforms = playerPlatforms.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
    )
}

@Suppress("LongParameterList")
private fun queryMonthlyDimensionsSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    requestedTypes: List<String>,
    platforms: MutableMap<String, LongArray>,
    clients: MutableMap<String, LongArray>,
    libraries: MutableMap<Pair<String, String?>, LongArray>,
    playerPlatforms: MutableMap<Pair<String, String?>, LongArray>,
) {
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    scope.serverId?.let {
        clauses += "server_id = ?"
        params += it
    }
    appendUserFilter(clauses, params, scope.userIds)
    split.fullFromMonth?.let {
        clauses += "utc_month >= ?"
        params += it
    }
    split.fullToMonth?.let {
        clauses += "utc_month <= ?"
        params += it
    }
    if (requestedTypes.size == 1) {
        clauses += "dimension_type = ?"
        params += requestedTypes.single()
    } else {
        clauses += "dimension_type IN (${requestedTypes.joinToString(",") { "?" }})"
        params.addAll(requestedTypes)
    }
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        """
        SELECT dimension_type,
               CASE WHEN dimension_type = '$ROLLUP_DIM_LIBRARY' THEN server_id ELSE '' END,
               dimension_key,
               SUM(play_count)$cast,
               SUM(watch_duration_sec)$cast
        FROM monthly_dimension_rollups
        $whereSql
        GROUP BY dimension_type,
                 CASE WHEN dimension_type = '$ROLLUP_DIM_LIBRARY' THEN server_id ELSE '' END,
                 dimension_key
        """.trimIndent()
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val dimType = rs.getString(1)
                val serverKey = rs.getString(2)
                val dimKey = rs.getString(3)
                val plays = rs.getLong(4)
                val watchSec = rs.getLong(5)
                when (dimType) {
                    ROLLUP_DIM_PLATFORM -> addDimensionCounts(platforms, dimKey, plays, watchSec)
                    ROLLUP_DIM_CLIENT -> addDimensionCounts(clients, dimKey, plays, watchSec)
                    ROLLUP_DIM_LIBRARY -> addDimensionCounts(libraries, serverKey to dimKey.takeIf { it.isNotEmpty() }, plays, watchSec)
                    ROLLUP_DIM_PLAYER_PLATFORM -> addDimensionCounts(playerPlatforms, parsePlayerPlatformKey(dimKey), plays, watchSec)
                }
            }
        }
    }
}

@Suppress("LongParameterList")
private fun foldPartialMonthlyDimensionsSql(
    jdbc: Connection,
    scope: StatsQueryScope,
    partial: TimeRange,
    includeLibraries: Boolean,
    includeClients: Boolean,
    includePlayerPlatforms: Boolean,
    platforms: MutableMap<String, LongArray>,
    clients: MutableMap<String, LongArray>,
    libraries: MutableMap<Pair<String, String?>, LongArray>,
    playerPlatforms: MutableMap<Pair<String, String?>, LongArray>,
) {
    val filter = buildHistorySqlFilter(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), prefix = SqlColumnPrefix.P)
    val sql =
        "SELECT p.server_id, m.library_section_key, m.media_type, d.player_platform, d.player_product, d.player_name, " +
            "p.watched_duration_sec " +
            "FROM playback_history p " +
            "JOIN history_media_dim m ON m.id = p.media_dim_id " +
            "JOIN history_device_dim d ON d.id = p.device_dim_id " +
            filter.whereSql
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val serverId = rs.getString(1)
                val librarySectionKey = rs.getString(2)
                val mediaType = rs.getString(3)
                val playerPlatform = rs.getString(4)
                val playerProduct = rs.getString(5)
                val playerName = rs.getString(6)
                val watchSec = rs.getInt(7).toLong()
                addDimensionCounts(platforms, normalizePlatformKey(playerPlatform, playerProduct, playerName), 1L, watchSec)
                if (includeClients) {
                    addDimensionCounts(clients, normalizeClientKey(playerProduct, playerName), 1L, watchSec)
                }
                val sectionKey = if (includeLibraries) librarySectionKey?.takeIf { it.isNotBlank() } else null
                if (includeLibraries && !(MediaPlaybackSemantics.isLiveTv(mediaType) && sectionKey == null)) {
                    addDimensionCounts(libraries, serverId to sectionKey, 1L, watchSec)
                }
                if (includePlayerPlatforms) {
                    val pairKey = parsePlayerPlatformKey(normalizePlayerPlatformKey(playerPlatform, playerProduct, playerName))
                    addDimensionCounts(playerPlatforms, pairKey, 1L, watchSec)
                }
            }
        }
    }
}

@Suppress("LongParameterList")
internal fun queryTopMediaRollup(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric = movieMetric,
    limit: Int,
    rankingStrategy: TopMediaRankingStrategy = TopMediaRankingStrategy.OVERVIEW,
    watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
): TopMediaStatsRollup {
    val split = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    if (split.isEmpty) return TopMediaStatsRollup.EMPTY

    val jdbc = tx.connection.connection as Connection
    val cast = bigintCast(jdbc)
    val ranked =
        when (rankingStrategy) {
            TopMediaRankingStrategy.OVERVIEW ->
                queryTopMediaOverview(jdbc, cast, scope, split, movieMetric, showMetric, limit, watchedThresholdPercent)
            TopMediaRankingStrategy.WRAPPED ->
                if (scope.userIds != null) {
                    queryTopMediaWrappedPersonal(jdbc, cast, scope, split, showMetric, limit, watchedThresholdPercent)
                } else {
                    queryTopMediaWrappedServerWide(jdbc, cast, scope, split, showMetric, limit, watchedThresholdPercent)
                }
        }

    val topMovies = resolveMovieCandidates(jdbc, scope, ranked.movies, ranked.movieComparator, limit)
    val topShows = resolveShowCandidates(jdbc, scope, ranked.shows, ranked.showComparator, limit)
    val topChannels = resolveChannelCandidates(jdbc, scope, ranked.channels, ranked.channelComparator, limit)

    return TopMediaStatsRollup(
        uniqueMoviesCount = ranked.uniqueMoviesCount,
        uniqueShowsCount = ranked.uniqueShowsCount,
        topMovies = topMovies,
        topShows = topShows,
        topMoviesRankingMode = ranked.topMoviesRankingMode,
        uniqueChannelsCount = ranked.uniqueChannelsCount,
        topChannels = topChannels,
    )
}

private data class RankedTopMediaOutcome(
    val uniqueMoviesCount: Int,
    val uniqueShowsCount: Int,
    val movies: List<RankedMediaKey>,
    val shows: List<RankedMediaKey>,
    val movieComparator: Comparator<Pair<RankedMediaKey, TopMediaRollupCandidate>>,
    val showComparator: Comparator<Pair<RankedMediaKey, TopMediaRollupCandidate>>,
    val topMoviesRankingMode: TopMoviesRankingMode? = null,
    val uniqueChannelsCount: Int = 0,
    val channels: List<RankedMediaKey> = emptyList(),
    val channelComparator: Comparator<Pair<RankedMediaKey, TopMediaRollupCandidate>> = showComparator,
)

@Suppress("LongParameterList")
private fun queryTopMediaOverview(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): RankedTopMediaOutcome {
    val canUseYearlyRollup =
        scope.userIds == null &&
            limit > 0 &&
            split.isFullMonthsOnly &&
            (split.fullFromMonth == null || Math.floorMod(split.fullFromMonth, MONTHS_PER_YEAR) == 0) &&
            (split.fullToMonth == null || Math.floorMod(split.fullToMonth, MONTHS_PER_YEAR) == MONTHS_PER_YEAR - 1)

    val ranked =
        if (canUseYearlyRollup) {
            queryYearlyRollupsRankedSql(
                jdbc = jdbc,
                cast = cast,
                serverId = scope.serverId,
                fromYear = split.fullFromMonth?.let { Math.floorDiv(it, MONTHS_PER_YEAR) },
                toYear = split.fullToMonth?.let { Math.floorDiv(it, MONTHS_PER_YEAR) },
                movieMetric = movieMetric,
                showMetric = showMetric,
                limit = limit,
                watchedThresholdPercent = watchedThresholdPercent,
            )
        } else if (split.isFullMonthsOnly && limit > 0) {
            queryMonthlyRollupsRankedSql(
                jdbc = jdbc,
                cast = cast,
                serverId = scope.serverId,
                userIds = scope.userIds,
                fromMonth = split.fullFromMonth,
                toMonth = split.fullToMonth,
                movieMetric = movieMetric,
                showMetric = showMetric,
                limit = limit,
                watchedThresholdPercent = watchedThresholdPercent,
            )
        } else {
            val movieTotals = HashMap<String, LongArray>()
            val showTotals = HashMap<String, LongArray>()
            val channelTotals = HashMap<String, LongArray>()
            if (split.hasFullMonths) {
                foldFullMonthlyMediaSql(jdbc, cast, scope, split, movieTotals, showTotals, channelTotals)
            }
            for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
                foldPartialMonthlyMediaSql(jdbc, scope, partial, movieTotals, showTotals, channelTotals)
            }
            RankedMediaRollupResult(
                uniqueMoviesCount = movieTotals.size,
                uniqueShowsCount = showTotals.size,
                movies = selectTopOverviewWithTies(movieTotals, movieMetric, limit, watchedThresholdPercent),
                shows = selectTopOverviewWithTies(showTotals, showMetric, limit, watchedThresholdPercent),
                uniqueChannelsCount = channelTotals.size,
                channels = selectTopOverviewWithTies(channelTotals, showMetric, limit, watchedThresholdPercent),
            )
        }
    return RankedTopMediaOutcome(
        uniqueMoviesCount = ranked.uniqueMoviesCount,
        uniqueShowsCount = ranked.uniqueShowsCount,
        movies = ranked.movies,
        shows = ranked.shows,
        movieComparator = compareBy(topCandidateComparator(movieMetric)) { it.second },
        showComparator = compareBy(topCandidateComparator(showMetric)) { it.second },
        uniqueChannelsCount = ranked.uniqueChannelsCount,
        channels = ranked.channels,
        channelComparator = compareBy(topCandidateComparator(showMetric)) { it.second },
    )
}

@Suppress("LongParameterList")
private fun queryTopMediaWrappedPersonal(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): RankedTopMediaOutcome {
    val movieTotals = HashMap<String, LongArray>()
    val showTotals = HashMap<String, LongArray>()
    if (split.hasFullMonths) {
        foldFullMonthlyMediaSql(jdbc, cast, scope, split, movieTotals, showTotals)
    }
    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialMonthlyMediaSql(jdbc, scope, partial, movieTotals, showTotals)
    }

    val allMovies =
        movieTotals.entries.map { (key, vals) ->
            RankedMediaKey(
                key = key,
                playCount = vals[0],
                watchDurationSec = vals[1],
                completedPlays = vals[2],
                watchRatioBp = vals[3],
                effectiveCompletions = effectiveCompletions(vals[2], vals[3], watchedThresholdPercent),
            )
        }
    val allShows =
        showTotals.entries.map { (key, vals) ->
            RankedMediaKey(
                key = key,
                playCount = vals[0],
                watchDurationSec = vals[1],
                completedPlays = vals[2],
                watchRatioBp = vals[3],
                effectiveCompletions = effectiveCompletions(vals[2], vals[3], watchedThresholdPercent),
            )
        }

    val maxMovieE = allMovies.maxOfOrNull { it.effectiveCompletions } ?: 0L
    val movieMode =
        when {
            allMovies.isEmpty() -> null
            maxMovieE <= 1L -> TopMoviesRankingMode.LONGEST
            else -> TopMoviesRankingMode.WATCHES
        }
    val movieKeyComp = wrappedPersonalMovieKeyComparator(movieMode ?: TopMoviesRankingMode.WATCHES)
    val showKeyComp = wrappedPersonalShowKeyComparator(showMetric)

    return RankedTopMediaOutcome(
        uniqueMoviesCount = allMovies.size,
        uniqueShowsCount = allShows.size,
        movies = selectTopKeysWithTies(allMovies, movieKeyComp, limit),
        shows = selectTopKeysWithTies(allShows, showKeyComp, limit),
        movieComparator =
            compareBy<Pair<RankedMediaKey, TopMediaRollupCandidate>, RankedMediaKey>(movieKeyComp) { it.first }
                .thenBy { it.second.title.lowercase() },
        showComparator =
            compareBy<Pair<RankedMediaKey, TopMediaRollupCandidate>, RankedMediaKey>(showKeyComp) { it.first }
                .thenBy { it.second.title.lowercase() },
        topMoviesRankingMode = movieMode,
    )
}

@Suppress("LongParameterList")
private fun queryTopMediaWrappedServerWide(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): RankedTopMediaOutcome {
    if (split.isFullMonthsOnly && limit > 0) {
        return queryTopMediaWrappedServerWideFullMonthsSql(jdbc, cast, scope, split, showMetric, limit, watchedThresholdPercent)
    }

    val movieByKeyAndViewer = HashMap<String, MutableMap<String, LongArray>>()
    val showByKeyAndViewer = HashMap<String, MutableMap<String, LongArray>>()
    val distinctMovieViewers = HashSet<String>()

    if (split.hasFullMonths) {
        foldFullMonthlyMediaByViewerSql(jdbc, cast, scope, split, movieByKeyAndViewer, showByKeyAndViewer, distinctMovieViewers)
    }
    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialMonthlyMediaByViewerSql(jdbc, scope, partial, movieByKeyAndViewer, showByKeyAndViewer, distinctMovieViewers)
    }

    val allMovies =
        movieByKeyAndViewer.entries.map { (key, viewers) ->
            aggregateServerWideMediaKey(
                key = key,
                viewers = viewers,
                isShow = false,
                showMetric = showMetric,
                watchedThresholdPercent = watchedThresholdPercent,
            )
        }
    val allShows =
        showByKeyAndViewer.entries.map { (key, viewers) ->
            aggregateServerWideMediaKey(
                key = key,
                viewers = viewers,
                isShow = true,
                showMetric = showMetric,
                watchedThresholdPercent = watchedThresholdPercent,
            )
        }

    val movieMode =
        when {
            allMovies.isEmpty() -> null
            distinctMovieViewers.size <= 1 -> {
                val maxMovieE = allMovies.maxOfOrNull { it.effectiveCompletions } ?: 0L
                if (maxMovieE <= 1L) TopMoviesRankingMode.LONGEST else TopMoviesRankingMode.WATCHES
            }
            else -> TopMoviesRankingMode.VIEWERS
        }
    val movieKeyComp =
        if (movieMode == TopMoviesRankingMode.VIEWERS) {
            wrappedServerWideMovieKeyComparator()
        } else {
            wrappedPersonalMovieKeyComparator(movieMode ?: TopMoviesRankingMode.WATCHES)
        }
    val showKeyComp = wrappedHybridShowKeyComparator(showMetric)

    return RankedTopMediaOutcome(
        uniqueMoviesCount = allMovies.size,
        uniqueShowsCount = allShows.size,
        movies = selectTopKeysWithTies(allMovies, movieKeyComp, limit),
        shows = selectTopKeysWithTies(allShows, showKeyComp, limit),
        movieComparator =
            compareBy<Pair<RankedMediaKey, TopMediaRollupCandidate>, RankedMediaKey>(movieKeyComp) { it.first }
                .thenBy { it.second.title.lowercase() },
        showComparator =
            compareBy<Pair<RankedMediaKey, TopMediaRollupCandidate>, RankedMediaKey>(showKeyComp) { it.first }
                .thenBy { it.second.title.lowercase() },
        topMoviesRankingMode = movieMode,
    )
}

@Suppress("LongParameterList", "LongMethod")
private fun queryTopMediaWrappedServerWideFullMonthsSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): RankedTopMediaOutcome {
    val divisor = effectiveCompletionsDivisor(watchedThresholdPercent)
    val baseClauses = mutableListOf<String>()
    val baseParams = mutableListOf<Any>()
    scope.serverId?.let {
        baseClauses += "r.server_id = ?"
        baseParams += it
    }
    split.fullFromMonth?.let {
        baseClauses += "r.utc_month >= ?"
        baseParams += it
    }
    split.fullToMonth?.let {
        baseClauses += "r.utc_month <= ?"
        baseParams += it
    }

    val movieClauses = listOf("r.media_type = 'movie'") + baseClauses
    val movieWhere = "WHERE ${movieClauses.joinToString(" AND ")}"
    val movieSql =
        """
        WITH per_viewer AS (
            SELECT r.media_key,
                   COALESCE(amu.account_id, r.user_id) AS viewer_id,
                   SUM(r.play_count)$cast AS pc,
                   SUM(r.watch_duration_sec)$cast AS wd,
                   SUM(r.completed_plays)$cast AS cp,
                   SUM(r.watch_ratio_bp)$cast AS wr
            FROM monthly_media_rollups r
            LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id
            $movieWhere
            GROUP BY r.media_key, COALESCE(amu.account_id, r.user_id)
        ),
        with_e AS (
            SELECT media_key, viewer_id, pc, wd, cp, wr,
                   CASE WHEN cp <= 0 OR wr <= 0 THEN 0
                        WHEN cp < ((wr + $EFFECTIVE_COMPLETIONS_OFFSET_BP) / ?) THEN cp
                        ELSE ((wr + $EFFECTIVE_COMPLETIONS_OFFSET_BP) / ?)
                   END AS eff
            FROM per_viewer
        ),
        agg AS (
            SELECT media_key,
                   SUM(pc)$cast AS pc,
                   SUM(wd)$cast AS wd,
                   SUM(cp)$cast AS cp,
                   SUM(wr)$cast AS wr,
                   SUM(eff)$cast AS eff,
                   SUM(CASE WHEN eff >= 1 THEN 1 ELSE 0 END) AS uv
            FROM with_e
            GROUP BY media_key
        ),
        meta AS (
            SELECT COUNT(DISTINCT viewer_id) AS total_viewers,
                   (SELECT MAX(eff) FROM agg) AS max_eff,
                   (SELECT COUNT(*) FROM agg) AS unique_movies
            FROM per_viewer
        ),
        ranked AS (
            SELECT a.media_key, a.pc, a.wd, a.cp, a.wr, a.eff, a.uv,
                   m.total_viewers, m.max_eff, m.unique_movies,
                   RANK() OVER (
                       ORDER BY
                           CASE WHEN m.total_viewers > 1 THEN a.uv ELSE 0 END DESC,
                           a.eff DESC,
                           CASE WHEN m.total_viewers <= 1 AND m.max_eff <= 1 THEN a.wd ELSE a.wr END DESC,
                           CASE WHEN m.total_viewers <= 1 AND m.max_eff <= 1 THEN a.wr ELSE a.wd END DESC,
                           a.pc DESC
                   ) AS rnk
            FROM agg a
            CROSS JOIN meta m
        )
        SELECT media_key, pc, wd, cp, wr, eff, uv, total_viewers, max_eff, unique_movies
        FROM ranked
        WHERE rnk <= ?
        """.trimIndent()

    val movieCandidates = ArrayList<RankedMediaKey>()
    var uniqueMovies = 0
    var totalMovieViewers = 0
    var maxMovieEff = 0L
    jdbc.prepareStatement(movieSql).use { stmt ->
        var idx = bindParams(stmt, baseParams, startIndex = 1)
        stmt.setLong(idx++, divisor)
        stmt.setLong(idx++, divisor)
        stmt.setInt(idx, limit)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                movieCandidates +=
                    RankedMediaKey(
                        key = rs.getString(1),
                        playCount = rs.getLong(2),
                        watchDurationSec = rs.getLong(3),
                        completedPlays = rs.getLong(4),
                        watchRatioBp = rs.getLong(5),
                        effectiveCompletions = rs.getLong(6),
                        uniqueViewers = rs.getInt(7),
                    )
                totalMovieViewers = rs.getInt(8)
                maxMovieEff = rs.getLong(9)
                uniqueMovies = rs.getInt(10)
            }
        }
    }

    val showClauses = listOf("r.media_type = 'episode'") + baseClauses
    val showWhere = "WHERE ${showClauses.joinToString(" AND ")}"
    val showSql =
        "SELECT r.media_key, COALESCE(amu.account_id, r.user_id), " +
            "SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast, " +
            "SUM(r.completed_plays)$cast, SUM(r.watch_ratio_bp)$cast " +
            "FROM monthly_media_rollups r " +
            "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id " +
            "$showWhere GROUP BY r.media_key, COALESCE(amu.account_id, r.user_id)"
    val showByKeyAndViewer = HashMap<String, MutableMap<String, LongArray>>()
    jdbc.prepareStatement(showSql).use { stmt ->
        bindParams(stmt, baseParams, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                addMediaCounts4(
                    target = showByKeyAndViewer.getOrPut(rs.getString(1)) { HashMap() },
                    key = rs.getString(2),
                    plays = rs.getLong(3),
                    watchSec = rs.getLong(4),
                    completed = rs.getLong(5),
                    ratioBp = rs.getLong(6),
                )
            }
        }
    }
    val allShows =
        showByKeyAndViewer.entries.map { (key, viewers) ->
            aggregateServerWideMediaKey(
                key = key,
                viewers = viewers,
                isShow = true,
                showMetric = showMetric,
                watchedThresholdPercent = watchedThresholdPercent,
            )
        }

    val movieMode =
        when {
            uniqueMovies == 0 -> null
            totalMovieViewers <= 1 -> if (maxMovieEff <= 1L) TopMoviesRankingMode.LONGEST else TopMoviesRankingMode.WATCHES
            else -> TopMoviesRankingMode.VIEWERS
        }
    val movieKeyComp =
        if (movieMode == TopMoviesRankingMode.VIEWERS) {
            wrappedServerWideMovieKeyComparator()
        } else {
            wrappedPersonalMovieKeyComparator(movieMode ?: TopMoviesRankingMode.WATCHES)
        }
    val showKeyComp = wrappedHybridShowKeyComparator(showMetric)

    return RankedTopMediaOutcome(
        uniqueMoviesCount = uniqueMovies,
        uniqueShowsCount = allShows.size,
        movies = movieCandidates,
        shows = selectTopKeysWithTies(allShows, showKeyComp, limit),
        movieComparator =
            compareBy<Pair<RankedMediaKey, TopMediaRollupCandidate>, RankedMediaKey>(movieKeyComp) { it.first }
                .thenBy { it.second.title.lowercase() },
        showComparator =
            compareBy<Pair<RankedMediaKey, TopMediaRollupCandidate>, RankedMediaKey>(showKeyComp) { it.first }
                .thenBy { it.second.title.lowercase() },
        topMoviesRankingMode = movieMode,
    )
}

private fun aggregateServerWideMediaKey(
    key: String,
    viewers: Map<String, LongArray>,
    isShow: Boolean,
    showMetric: TopMediaSortMetric,
    watchedThresholdPercent: Int,
): RankedMediaKey {
    var totalPlays = 0L
    var totalWatchSec = 0L
    var totalCompleted = 0L
    var totalRatioBp = 0L
    var totalEffective = 0L
    var uniqueCompletedViewers = 0
    var hybridScore = 0.0
    for (vals in viewers.values) {
        totalPlays += vals[0]
        totalWatchSec += vals[1]
        totalCompleted += vals[2]
        totalRatioBp += vals[3]
        val viewerE = effectiveCompletions(vals[2], vals[3], watchedThresholdPercent)
        totalEffective += viewerE
        if (viewerE >= 1L) {
            uniqueCompletedViewers++
            if (isShow) {
                val weightInput =
                    when (showMetric) {
                        TopMediaSortMetric.PLAYS -> viewerE.toDouble()
                        TopMediaSortMetric.DURATION -> vals[1].toDouble() / SECONDS_PER_HOUR
                    }
                hybridScore += hybridSublinearWeight(weightInput)
            }
        }
    }
    return RankedMediaKey(
        key = key,
        playCount = totalPlays,
        watchDurationSec = totalWatchSec,
        completedPlays = totalCompleted,
        watchRatioBp = totalRatioBp,
        effectiveCompletions = totalEffective,
        uniqueViewers = uniqueCompletedViewers,
        hybridScore = hybridScore,
    )
}

private fun resolveMovieCandidates(
    jdbc: Connection,
    scope: StatsQueryScope,
    candidates: List<RankedMediaKey>,
    comparator: Comparator<Pair<RankedMediaKey, TopMediaRollupCandidate>>,
    limit: Int,
): List<TopMediaRollupCandidate> {
    if (candidates.isEmpty() || limit <= 0) return emptyList()
    val metaByKey = lookupLatestMovieMetadata(jdbc, scope, candidates.map { it.key })
    return candidates
        .mapNotNull { candidate ->
            val meta = metaByKey[candidate.key] ?: return@mapNotNull null
            val (_, parsedYear) = parseMovieKey(candidate.key)
            val resolvedRatingKey = meta.thumbRatingKey ?: meta.ratingKey
            val resolvedServerId = if (meta.thumbRatingKey != null) meta.thumbServerId ?: meta.serverId else meta.serverId
            val resolved =
                TopMediaRollupCandidate(
                    ratingKey = resolvedRatingKey,
                    title = meta.title,
                    playCount = candidate.playCount,
                    watchDurationSec = candidate.watchDurationSec,
                    thumbPath = meta.thumbPath,
                    serverId = resolvedServerId,
                    completedPlayCount = candidate.effectiveCompletions,
                    uniqueViewers = candidate.uniqueViewers,
                    year = meta.year ?: parsedYear,
                )
            candidate to resolved
        }.sortedWith(comparator)
        .take(limit)
        .map { it.second }
}

private fun resolveShowCandidates(
    jdbc: Connection,
    scope: StatsQueryScope,
    candidates: List<RankedMediaKey>,
    comparator: Comparator<Pair<RankedMediaKey, TopMediaRollupCandidate>>,
    limit: Int,
): List<TopMediaRollupCandidate> {
    if (candidates.isEmpty() || limit <= 0) return emptyList()
    val metaByKey = lookupLatestShowMetadata(jdbc, scope, candidates.map { it.key })
    return candidates
        .mapNotNull { candidate ->
            val meta = metaByKey[candidate.key] ?: return@mapNotNull null
            val resolvedRatingKey = meta.thumbRatingKey ?: meta.ratingKey
            val resolvedServerId = if (meta.thumbRatingKey != null) meta.thumbServerId ?: meta.serverId else meta.serverId
            val resolved =
                TopMediaRollupCandidate(
                    ratingKey = resolvedRatingKey,
                    title = meta.title,
                    playCount = candidate.playCount,
                    watchDurationSec = candidate.watchDurationSec,
                    thumbPath = meta.thumbPath,
                    serverId = resolvedServerId,
                    completedPlayCount = candidate.effectiveCompletions,
                    uniqueViewers = candidate.uniqueViewers,
                )
            candidate to resolved
        }.sortedWith(comparator)
        .take(limit)
        .map { it.second }
}

private fun resolveChannelCandidates(
    jdbc: Connection,
    scope: StatsQueryScope,
    candidates: List<RankedMediaKey>,
    comparator: Comparator<Pair<RankedMediaKey, TopMediaRollupCandidate>>,
    limit: Int,
): List<TopMediaRollupCandidate> {
    if (candidates.isEmpty() || limit <= 0) return emptyList()
    val metaByKey = lookupLatestChannelMetadataFromDims(jdbc, scope, candidates.map { it.key })
    return candidates
        .mapNotNull { candidate ->
            val meta = metaByKey[candidate.key] ?: return@mapNotNull null
            val resolvedRatingKey = meta.thumbRatingKey ?: meta.ratingKey
            val resolvedServerId = if (meta.thumbRatingKey != null) meta.thumbServerId ?: meta.serverId else meta.serverId
            val resolved =
                TopMediaRollupCandidate(
                    ratingKey = resolvedRatingKey,
                    title = meta.title,
                    playCount = candidate.playCount,
                    watchDurationSec = candidate.watchDurationSec,
                    thumbPath = meta.thumbPath,
                    serverId = resolvedServerId,
                    completedPlayCount = 0L,
                    uniqueViewers = candidate.uniqueViewers,
                )
            candidate to resolved
        }.sortedWith(comparator)
        .take(limit)
        .map { it.second }
}

private fun lookupLatestChannelMetadataFromDims(
    jdbc: Connection,
    scope: StatsQueryScope,
    channelKeys: List<String>,
): Map<String, LatestPlayMeta> {
    if (channelKeys.isEmpty()) return emptyMap()
    val targetKeys = LinkedHashSet(channelKeys)
    val bucketsByKey = HashMap<String, DimIdBuckets>(targetKeys.size)
    val sql =
        "SELECT id, title, grandparent_title, thumb_path FROM history_media_dim " +
            "WHERE LOWER(media_type) = 'live_tv'"
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = normalizeLiveTvChannelKey(rs.getString(3), rs.getString(2))
                if (key !in targetKeys) continue
                val id = rs.getLong(1)
                val thumb = rs.getString(4)?.takeIf { it.isNotBlank() }
                val bucket = bucketsByKey.getOrPut(key) { DimIdBuckets() }
                bucket.allIds += id
                if (thumb != null) bucket.thumbIds += id
            }
        }
    }
    if (bucketsByKey.isEmpty()) return emptyMap()
    val result = HashMap<String, LatestPlayMeta>(targetKeys.size)
    resolveUnresolvedWithThumbFallback(
        jdbc = jdbc,
        scope = scope,
        bucketsByKey = bucketsByKey,
        isShow = true,
        result = result,
        remainingLatest = targetKeys,
        remainingThumb = targetKeys,
    )
    return result
}

internal fun queryMostRewatched(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    metric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
): List<RewatchedMediaRollupCandidate> {
    if (limit <= 0) return emptyList()
    if (scope.fromMs != null && scope.toMs != null && scope.fromMs > scope.toMs) return emptyList()

    val jdbc = tx.connection.connection as Connection
    val cast = bigintCast(jdbc)
    val allCandidates = ArrayList<RankedRewatchKey>()
    allCandidates += collectRewatchedMovies(jdbc, cast, scope, watchedThresholdPercent)
    allCandidates += collectRewatchedNonMovies(jdbc, scope, watchedThresholdPercent)
    if (allCandidates.isEmpty()) return emptyList()

    val keyComp = rewatchKeyComparator(metric)
    val selected = selectTopRewatchKeysWithTies(allCandidates, keyComp, limit)
    val movieKeys = selected.filter { it.isMovie }.map { it.key }
    val nonMovieKeys = selected.filter { !it.isMovie }.map { it.key }

    val movieMeta = if (movieKeys.isEmpty()) emptyMap() else lookupLatestMovieMetadata(jdbc, scope, movieKeys)
    val nonMovieMeta =
        if (nonMovieKeys.isEmpty()) {
            emptyMap()
        } else {
            lookupLatestScopedRatingKeyMetadata(jdbc, scope, nonMovieKeys, mediaTypeLower = null, excludeMovie = true)
        }

    return selected
        .mapNotNull { candidate ->
            val meta = (if (candidate.isMovie) movieMeta[candidate.key] else nonMovieMeta[candidate.key]) ?: return@mapNotNull null
            val resolvedRatingKey = meta.thumbRatingKey ?: meta.ratingKey
            val resolvedServerId = if (meta.thumbRatingKey != null) meta.thumbServerId ?: meta.serverId else meta.serverId
            RewatchedMediaRollupCandidate(
                ratingKey = resolvedRatingKey,
                mediaType = meta.mediaType,
                title = meta.title,
                grandparentTitle = meta.grandparentTitle,
                playCount = candidate.playCount,
                watchDurationSec = candidate.watchDurationSec,
                thumbPath = meta.thumbPath,
                serverId = resolvedServerId,
                completedPlayCount = candidate.completedPlayCount,
                rewatchCount = candidate.rewatchCount,
                uniqueRewatchers = candidate.uniqueRewatchers,
            )
        }.sortedWith(rewatchedCandidateComparator(metric))
        .take(limit)
}

private fun collectRewatchedMovies(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    watchedThresholdPercent: Int,
): List<RankedRewatchKey> {
    val split = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    if (split.isEmpty) return emptyList()
    val isPersonal = scope.userIds != null
    val movieByKeyAndViewer = HashMap<String, MutableMap<String, LongArray>>()

    if (split.hasFullMonths) {
        foldFullMonthlyRewatchMoviesSql(jdbc, cast, scope, split, isPersonal, movieByKeyAndViewer)
    }
    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialRewatchMoviesSql(jdbc, scope, partial, isPersonal, movieByKeyAndViewer)
    }

    return buildRewatchKeysFromViewerMap(movieByKeyAndViewer, isMovie = true, isPersonal = isPersonal, watchedThresholdPercent)
}

@Suppress("LongParameterList")
private fun foldFullMonthlyRewatchMoviesSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    isPersonal: Boolean,
    target: MutableMap<String, MutableMap<String, LongArray>>,
) {
    val clauses = mutableListOf("r.media_type = 'movie'")
    val params = mutableListOf<Any>()
    scope.serverId?.let {
        clauses += "r.server_id = ?"
        params += it
    }
    appendUserFilter(clauses, params, scope.userIds, prefix = SqlColumnPrefix.R)
    split.fullFromMonth?.let {
        clauses += "r.utc_month >= ?"
        params += it
    }
    split.fullToMonth?.let {
        clauses += "r.utc_month <= ?"
        params += it
    }
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        if (isPersonal) {
            "SELECT r.media_key, SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast, " +
                "SUM(r.completed_plays)$cast, SUM(r.watch_ratio_bp)$cast " +
                "FROM monthly_media_rollups r $whereSql GROUP BY r.media_key " +
                if (split.isFullMonthsOnly) "HAVING SUM(r.completed_plays) >= 2" else ""
        } else {
            "SELECT r.media_key, COALESCE(amu.account_id, r.user_id), " +
                "SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast, " +
                "SUM(r.completed_plays)$cast, SUM(r.watch_ratio_bp)$cast " +
                "FROM monthly_media_rollups r " +
                "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id " +
                "$whereSql GROUP BY r.media_key, COALESCE(amu.account_id, r.user_id) " +
                if (split.isFullMonthsOnly) "HAVING SUM(r.completed_plays) >= 2" else ""
        }
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = rs.getString(1)
                val viewerId = if (isPersonal) PERSONAL_VIEWER_KEY else rs.getString(2)
                val offset = if (isPersonal) 2 else 3
                addMediaCounts4(
                    target = target.getOrPut(key) { HashMap() },
                    key = viewerId,
                    plays = rs.getLong(offset),
                    watchSec = rs.getLong(offset + 1),
                    completed = rs.getLong(offset + 2),
                    ratioBp = rs.getLong(offset + 3),
                )
            }
        }
    }
}

private fun foldPartialRewatchMoviesSql(
    jdbc: Connection,
    scope: StatsQueryScope,
    partial: TimeRange,
    isPersonal: Boolean,
    target: MutableMap<String, MutableMap<String, LongArray>>,
) {
    val clauses = mutableListOf("LOWER(m.media_type) = 'movie'")
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), prefix = SqlColumnPrefix.P)
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        if (isPersonal) {
            "SELECT m.title, m.year, m.duration_ms, p.watched_duration_sec, p.is_watched " +
                "FROM playback_history p " +
                "JOIN history_media_dim m ON m.id = p.media_dim_id $whereSql"
        } else {
            "SELECT m.title, m.year, COALESCE(amu.account_id, p.user_id), " +
                "m.duration_ms, p.watched_duration_sec, p.is_watched " +
                "FROM playback_history p " +
                "JOIN history_media_dim m ON m.id = p.media_dim_id " +
                "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = p.user_id $whereSql"
        }
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val title = rs.getString(1)
                val year = rs.getObject(2)?.let { (it as Number).toInt() }
                val viewerId = if (isPersonal) PERSONAL_VIEWER_KEY else rs.getString(3)
                val offset = if (isPersonal) 3 else 4
                val durationMs = rs.getLong(offset)
                val watchedSec = rs.getInt(offset + 1)
                val isWatched = rs.getBoolean(offset + 2)
                val key = normalizeMovieKey(title, year)
                addMediaCounts4(
                    target = target.getOrPut(key) { HashMap() },
                    key = viewerId,
                    plays = 1L,
                    watchSec = watchedSec.toLong(),
                    completed = if (isWatched) 1L else 0L,
                    ratioBp = watchRatioToBp(watchedSec, durationMs, isWatched),
                )
            }
        }
    }
}

private fun collectRewatchedNonMovies(
    jdbc: Connection,
    scope: StatsQueryScope,
    watchedThresholdPercent: Int,
): List<RankedRewatchKey> {
    val isPersonal = scope.userIds != null
    val watchedTrue = watchedTrueSql(jdbc)

    // Stage 1: Covering partial index scan on idx_playback_history_watched_rewatch (is_watched = TRUE)
    // without touching history_media_dim; Stage 2 filters out movies/tracks on the tiny candidate set.
    val stage1Clauses = mutableListOf("p.is_watched = $watchedTrue")
    val stage1Params = mutableListOf<Any>()
    appendHistoryScopeClauses(stage1Clauses, stage1Params, scope, prefix = SqlColumnPrefix.P)
    val stage1Where = "WHERE ${stage1Clauses.joinToString(" AND ")}"
    val stage1Sql =
        if (isPersonal) {
            "SELECT p.server_id, p.rating_key FROM playback_history p " +
                "$stage1Where GROUP BY p.server_id, p.rating_key HAVING COUNT(*) >= 2"
        } else {
            "SELECT p.server_id, p.rating_key, COALESCE(amu.account_id, p.user_id) " +
                "FROM playback_history p " +
                "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = p.user_id " +
                "$stage1Where GROUP BY p.server_id, p.rating_key, COALESCE(amu.account_id, p.user_id) HAVING COUNT(*) >= 2"
        }

    val candidatePairs = HashMap<String, MutableSet<String>>()
    val ratingKeysByServer = LinkedHashMap<String, LinkedHashSet<String>>()
    jdbc.prepareStatement(stage1Sql).use { stmt ->
        bindParams(stmt, stage1Params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val sid = rs.getString(1)
                val rk = rs.getString(2)
                val viewer = if (isPersonal) PERSONAL_VIEWER_KEY else rs.getString(3)
                val scopedKey = encodeServerRatingKey(sid, rk)
                candidatePairs.getOrPut(scopedKey) { HashSet() }.add(viewer)
                ratingKeysByServer.getOrPut(sid) { LinkedHashSet() }.add(rk)
            }
        }
    }
    if (candidatePairs.isEmpty()) return emptyList()

    // Stage 1.5: Filter out movies/tracks via history_media_dim before Stage 2 touches playback_history,
    // and cache media_dim_id -> duration_ms so Stage 2 skips joining history_media_dim altogether.
    val nonMovieDurationByDimId = HashMap<Long, Long>()
    val nonMovieRatingKeysByServer = resolveNonMovieRewatchRatingKeys(jdbc, ratingKeysByServer, nonMovieDurationByDimId)
    if (nonMovieRatingKeysByServer.isEmpty()) return emptyList()

    // Stage 2: Full watch_ratio_bp verification per server using idx_playback_history_server_rating_stopped
    val totals = HashMap<String, MutableMap<String, LongArray>>()
    for ((serverId, ratingKeys) in nonMovieRatingKeysByServer) {
        for (chunk in ratingKeys.chunked(REWATCH_RATING_KEY_CHUNK_SIZE)) {
            foldRewatchedNonMovieChunk(
                jdbc = jdbc,
                scope = scope,
                serverId = serverId,
                isPersonal = isPersonal,
                chunk = chunk,
                candidatePairs = candidatePairs,
                nonMovieDurationByDimId = nonMovieDurationByDimId,
                totals = totals,
            )
        }
    }

    return buildRewatchKeysFromViewerMap(totals, isMovie = false, isPersonal = isPersonal, watchedThresholdPercent)
}

private fun resolveNonMovieRewatchRatingKeys(
    jdbc: Connection,
    ratingKeysByServer: Map<String, Set<String>>,
    durationByDimId: MutableMap<Long, Long>,
): Map<String, Set<String>> {
    val filtered = LinkedHashMap<String, LinkedHashSet<String>>()
    val isPg = isPostgresConnection(jdbc)
    for ((serverId, ratingKeys) in ratingKeysByServer) {
        if (ratingKeys.isEmpty()) continue
        if (isPg) {
            collectNonMovieDimsForServerPg(jdbc, serverId, ratingKeys, filtered, durationByDimId)
        } else {
            for (chunk in ratingKeys.chunked(REWATCH_RATING_KEY_CHUNK_SIZE)) {
                collectNonMovieDimsForServerChunk(jdbc, serverId, chunk, filtered, durationByDimId)
            }
        }
    }
    return filtered
}

private fun collectNonMovieDimsForServerPg(
    jdbc: Connection,
    serverId: String,
    ratingKeys: Set<String>,
    filtered: MutableMap<String, LinkedHashSet<String>>,
    durationByDimId: MutableMap<Long, Long>,
) {
    val sql =
        "SELECT id, rating_key, duration_ms FROM history_media_dim " +
            "WHERE server_id = ? AND rating_key = ANY(?::text[]) AND LOWER(media_type) NOT IN ('movie', 'track', 'live_tv')"
    val rkArr = jdbc.createArrayOf("text", ratingKeys.toTypedArray())
    try {
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.setString(1, serverId)
            stmt.setArray(2, rkArr)
            readNonMovieDimRows(stmt, serverId, filtered, durationByDimId)
        }
    } finally {
        rkArr.free()
    }
}

private fun collectNonMovieDimsForServerChunk(
    jdbc: Connection,
    serverId: String,
    chunk: List<String>,
    filtered: MutableMap<String, LinkedHashSet<String>>,
    durationByDimId: MutableMap<Long, Long>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val sql =
        "SELECT id, rating_key, duration_ms FROM history_media_dim " +
            "WHERE server_id = ? AND rating_key IN ($placeholders) AND LOWER(media_type) NOT IN ('movie', 'track', 'live_tv')"
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.setString(1, serverId)
        bindParams(stmt, chunk, startIndex = 2)
        readNonMovieDimRows(stmt, serverId, filtered, durationByDimId)
    }
}

private fun readNonMovieDimRows(
    stmt: PreparedStatement,
    serverId: String,
    filtered: MutableMap<String, LinkedHashSet<String>>,
    durationByDimId: MutableMap<Long, Long>,
) {
    stmt.executeQuery().use { rs ->
        while (rs.next()) {
            val dimId = rs.getLong(1)
            val rk = rs.getString(2)
            durationByDimId[dimId] = rs.getLong(3)
            filtered.getOrPut(serverId) { LinkedHashSet() }.add(rk)
        }
    }
}

@Suppress("LongParameterList")
private fun foldRewatchedNonMovieChunk(
    jdbc: Connection,
    scope: StatsQueryScope,
    serverId: String,
    isPersonal: Boolean,
    chunk: List<String>,
    candidatePairs: Map<String, Set<String>>,
    nonMovieDurationByDimId: Map<Long, Long>,
    totals: MutableMap<String, MutableMap<String, LongArray>>,
) {
    val stage2Clauses =
        mutableListOf(
            "p.server_id = ?",
            "p.rating_key IN (${chunk.joinToString(",") { "?" }})",
        )
    val stage2Params = mutableListOf<Any>(serverId)
    stage2Params.addAll(chunk)
    appendHistoryScopeClauses(stage2Clauses, stage2Params, scope.copy(serverId = null), prefix = SqlColumnPrefix.P)
    val stage2Where = "WHERE ${stage2Clauses.joinToString(" AND ")}"
    val stage2Sql =
        if (isPersonal) {
            "SELECT p.server_id, p.rating_key, p.media_dim_id, p.watched_duration_sec, p.is_watched " +
                "FROM playback_history p $stage2Where"
        } else {
            "SELECT p.server_id, p.rating_key, COALESCE(amu.account_id, p.user_id), " +
                "p.media_dim_id, p.watched_duration_sec, p.is_watched " +
                "FROM playback_history p " +
                "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = p.user_id $stage2Where"
        }
    jdbc.prepareStatement(stage2Sql).use { stmt ->
        bindParams(stmt, stage2Params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val sid = rs.getString(1)
                val rk = rs.getString(2)
                val scopedKey = encodeServerRatingKey(sid, rk)
                val allowedViewers = candidatePairs[scopedKey] ?: continue
                val viewer = if (isPersonal) PERSONAL_VIEWER_KEY else rs.getString(3)
                if (viewer !in allowedViewers) continue
                val offset = if (isPersonal) 3 else 4
                val durationMs = nonMovieDurationByDimId[rs.getLong(offset)] ?: continue
                val watchedSec = rs.getInt(offset + 1)
                val isWatched = rs.getBoolean(offset + 2)
                addMediaCounts4(
                    target = totals.getOrPut(scopedKey) { HashMap() },
                    key = viewer,
                    plays = 1L,
                    watchSec = watchedSec.toLong(),
                    completed = if (isWatched) 1L else 0L,
                    ratioBp = watchRatioToBp(watchedSec, durationMs, isWatched),
                )
            }
        }
    }
}

private fun buildRewatchKeysFromViewerMap(
    byKeyAndViewer: Map<String, Map<String, LongArray>>,
    isMovie: Boolean,
    isPersonal: Boolean,
    watchedThresholdPercent: Int,
): List<RankedRewatchKey> {
    val results = ArrayList<RankedRewatchKey>()
    for ((key, viewers) in byKeyAndViewer) {
        var totalPlays = 0L
        var totalWatchSec = 0L
        var totalCompletedE = 0L
        var totalRewatches = 0L
        var uniqueRewatchers = 0
        for (vals in viewers.values) {
            val viewerE = effectiveCompletions(vals[2], vals[3], watchedThresholdPercent)
            if (viewerE >= 2L) {
                totalPlays += vals[0]
                totalWatchSec += vals[1]
                totalCompletedE += viewerE
                totalRewatches += viewerE - 1L
                uniqueRewatchers++
            }
        }
        if (uniqueRewatchers > 0) {
            results +=
                RankedRewatchKey(
                    key = key,
                    isMovie = isMovie,
                    playCount = totalPlays,
                    watchDurationSec = totalWatchSec,
                    completedPlayCount = totalCompletedE,
                    rewatchCount = totalRewatches,
                    uniqueRewatchers = if (isPersonal) null else uniqueRewatchers,
                )
        }
    }
    return results
}

private data class RankedMediaRollupResult(
    val uniqueMoviesCount: Int,
    val uniqueShowsCount: Int,
    val movies: List<RankedMediaKey>,
    val shows: List<RankedMediaKey>,
    val uniqueChannelsCount: Int = 0,
    val channels: List<RankedMediaKey> = emptyList(),
)

@Suppress("LongParameterList")
private fun queryYearlyRollupsRankedSql(
    jdbc: Connection,
    cast: String,
    serverId: String?,
    fromYear: Int?,
    toYear: Int?,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): RankedMediaRollupResult {
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    serverId?.let {
        clauses += "server_id = ?"
        params += it
    }
    fromYear?.let {
        clauses += "utc_year >= ?"
        params += it
    }
    toYear?.let {
        clauses += "utc_year <= ?"
        params += it
    }
    val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
    return executeRankedMediaRollupQuery(
        jdbc = jdbc,
        cast = cast,
        table = RankedMediaRollupTable.YEARLY,
        whereSql = whereSql,
        params = params,
        movieMetric = movieMetric,
        showMetric = showMetric,
        limit = limit,
        watchedThresholdPercent = watchedThresholdPercent,
    )
}

@Suppress("LongParameterList")
private fun queryMonthlyRollupsRankedSql(
    jdbc: Connection,
    cast: String,
    serverId: String?,
    userIds: Set<String>?,
    fromMonth: Int?,
    toMonth: Int?,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): RankedMediaRollupResult {
    val table = if (userIds == null) RankedMediaRollupTable.SERVER_MONTHLY else RankedMediaRollupTable.USER_MONTHLY
    val filter = buildMonthlyRollupSqlFilter(serverId, userIds, fromMonth, toMonth)
    return executeRankedMediaRollupQuery(
        jdbc = jdbc,
        cast = cast,
        table = table,
        whereSql = filter.whereSql,
        params = filter.params,
        movieMetric = movieMetric,
        showMetric = showMetric,
        limit = limit,
        watchedThresholdPercent = watchedThresholdPercent,
    )
}

private enum class RankedMediaRollupTable(
    val tableName: String,
) {
    YEARLY("yearly_media_rollups"),
    SERVER_MONTHLY("server_monthly_media_rollups"),
    USER_MONTHLY("monthly_media_rollups"),
}

@Suppress("LongParameterList")
private fun executeRankedMediaRollupQuery(
    jdbc: Connection,
    cast: String,
    table: RankedMediaRollupTable,
    whereSql: String,
    params: List<Any>,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): RankedMediaRollupResult {
    val orderSql =
        if (movieMetric == showMetric) {
            when (movieMetric) {
                TopMediaSortMetric.PLAYS -> "pc DESC, wd DESC"
                TopMediaSortMetric.DURATION -> "wd DESC, pc DESC"
            }
        } else {
            val primaryExpr =
                when (movieMetric) {
                    TopMediaSortMetric.PLAYS -> "CASE WHEN media_type = 'movie' THEN pc ELSE wd END"
                    TopMediaSortMetric.DURATION -> "CASE WHEN media_type = 'movie' THEN wd ELSE pc END"
                }
            val secondaryExpr =
                when (movieMetric) {
                    TopMediaSortMetric.PLAYS -> "CASE WHEN media_type = 'movie' THEN wd ELSE pc END"
                    TopMediaSortMetric.DURATION -> "CASE WHEN media_type = 'movie' THEN pc ELSE wd END"
                }
            "$primaryExpr DESC, $secondaryExpr DESC"
        }
    val effectiveWhereSql =
        if (whereSql.isBlank()) {
            "WHERE media_type IN ('movie', 'episode', 'live_tv')"
        } else {
            "$whereSql AND media_type IN ('movie', 'episode', 'live_tv')"
        }
    val sql =
        """
        WITH agg AS (
            SELECT media_type, media_key,
                   SUM(play_count)$cast AS pc,
                   SUM(watch_duration_sec)$cast AS wd,
                   SUM(completed_plays)$cast AS cp,
                   SUM(watch_ratio_bp)$cast AS wr
            FROM ${table.tableName}
            $effectiveWhereSql
            GROUP BY media_type, media_key
        ),
        ranked AS (
            SELECT media_type, media_key, pc, wd, cp, wr,
                   COUNT(*) OVER (PARTITION BY media_type) AS unique_count,
                   RANK() OVER (PARTITION BY media_type ORDER BY $orderSql) AS rnk
            FROM agg
        )
        SELECT media_type, media_key, pc, wd, cp, wr, unique_count
        FROM ranked
        WHERE rnk <= ?
        """.trimIndent()

    var uniqueMovies = 0
    var uniqueShows = 0
    var uniqueChannels = 0
    val movies = ArrayList<RankedMediaKey>()
    val shows = ArrayList<RankedMediaKey>()
    val channels = ArrayList<RankedMediaKey>()
    jdbc.prepareStatement(sql).use { stmt ->
        val idx = bindParams(stmt, params, startIndex = 1)
        stmt.setInt(idx, limit)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val mediaType = rs.getString(1)
                val cp = rs.getLong(5)
                val wr = rs.getLong(6)
                val entry =
                    RankedMediaKey(
                        key = rs.getString(2),
                        playCount = rs.getLong(3),
                        watchDurationSec = rs.getLong(4),
                        completedPlays = cp,
                        watchRatioBp = wr,
                        effectiveCompletions = effectiveCompletions(cp, wr, watchedThresholdPercent),
                    )
                val uniqueCount = rs.getInt(7)
                when (mediaType) {
                    "movie" -> {
                        uniqueMovies = uniqueCount
                        movies += entry
                    }
                    "episode" -> {
                        uniqueShows = uniqueCount
                        shows += entry
                    }
                    "live_tv" -> {
                        uniqueChannels = uniqueCount
                        channels += entry
                    }
                }
            }
        }
    }
    return RankedMediaRollupResult(uniqueMovies, uniqueShows, movies, shows, uniqueChannels, channels)
}

@Suppress("LongParameterList")
private fun foldFullMonthlyMediaSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    movieTotals: MutableMap<String, LongArray>,
    showTotals: MutableMap<String, LongArray>,
    channelTotals: MutableMap<String, LongArray>? = null,
) {
    val tableName = if (scope.userIds == null) "server_monthly_media_rollups" else "monthly_media_rollups"
    val filter = buildMonthlyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth)
    val mediaInClause =
        if (channelTotals != null) {
            "media_type IN ('movie', 'episode', 'live_tv')"
        } else {
            "media_type IN ('movie', 'episode')"
        }
    val effectiveWhere =
        if (filter.whereSql.isBlank()) {
            "WHERE $mediaInClause"
        } else {
            "${filter.whereSql} AND $mediaInClause"
        }
    val sql =
        "SELECT media_type, media_key, SUM(play_count)$cast, SUM(watch_duration_sec)$cast, " +
            "SUM(completed_plays)$cast, SUM(watch_ratio_bp)$cast " +
            "FROM $tableName $effectiveWhere GROUP BY media_type, media_key"
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val target =
                    when (rs.getString(1)) {
                        "movie" -> movieTotals
                        "episode" -> showTotals
                        "live_tv" -> channelTotals
                        else -> null
                    } ?: continue
                addMediaCounts4(target, rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6))
            }
        }
    }
}

private fun foldPartialMonthlyMediaSql(
    jdbc: Connection,
    scope: StatsQueryScope,
    partial: TimeRange,
    movieTotals: MutableMap<String, LongArray>,
    showTotals: MutableMap<String, LongArray>,
    channelTotals: MutableMap<String, LongArray>? = null,
) {
    val filter = buildHistorySqlFilter(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), prefix = SqlColumnPrefix.P)
    val sql =
        "SELECT m.media_type, m.title, m.grandparent_title, m.year, m.duration_ms, " +
            "p.watched_duration_sec, p.is_watched " +
            "FROM playback_history p " +
            "JOIN history_media_dim m ON m.id = p.media_dim_id " +
            filter.whereSql
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                foldPartialMonthlyMediaRow(rs, movieTotals, showTotals, channelTotals)
            }
        }
    }
}

private fun foldPartialMonthlyMediaRow(
    rs: java.sql.ResultSet,
    movieTotals: MutableMap<String, LongArray>,
    showTotals: MutableMap<String, LongArray>,
    channelTotals: MutableMap<String, LongArray>?,
) {
    val mediaType = rs.getString(1)
    val title = rs.getString(2)
    val grandparentTitle = rs.getString(3)
    val year = rs.getObject(4)?.let { (it as Number).toInt() }
    val durationMs = rs.getLong(5)
    val watchedSec = rs.getInt(6)
    val isWatched = rs.getBoolean(7)
    val completed = if (isWatched) 1L else 0L
    val ratioBp = watchRatioToBp(watchedSec, durationMs, isWatched)
    when {
        mediaType.equals("movie", ignoreCase = true) ->
            addMediaCounts4(movieTotals, normalizeMovieKey(title, year), 1L, watchedSec.toLong(), completed, ratioBp)
        mediaType.equals("episode", ignoreCase = true) ->
            addMediaCounts4(showTotals, normalizeShowKey(grandparentTitle, title), 1L, watchedSec.toLong(), completed, ratioBp)
        channelTotals != null && MediaPlaybackSemantics.isLiveTv(mediaType) ->
            MediaPlaybackSemantics.rollupGroupKey(mediaType, title, grandparentTitle, year)?.let { channelKey ->
                addMediaCounts4(channelTotals, channelKey, 1L, watchedSec.coerceAtLeast(0).toLong(), 0L, 0L)
            }
    }
}

@Suppress("LongParameterList")
private fun foldFullMonthlyMediaByViewerSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    movieByKeyAndViewer: MutableMap<String, MutableMap<String, LongArray>>,
    showByKeyAndViewer: MutableMap<String, MutableMap<String, LongArray>>,
    distinctMovieViewers: MutableSet<String>,
) {
    val clauses = mutableListOf("r.media_type IN ('movie', 'episode')")
    val params = mutableListOf<Any>()
    scope.serverId?.let {
        clauses += "r.server_id = ?"
        params += it
    }
    split.fullFromMonth?.let {
        clauses += "r.utc_month >= ?"
        params += it
    }
    split.fullToMonth?.let {
        clauses += "r.utc_month <= ?"
        params += it
    }
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        "SELECT r.media_type, r.media_key, COALESCE(amu.account_id, r.user_id), " +
            "SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast, " +
            "SUM(r.completed_plays)$cast, SUM(r.watch_ratio_bp)$cast " +
            "FROM monthly_media_rollups r " +
            "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id " +
            "$whereSql GROUP BY r.media_type, r.media_key, COALESCE(amu.account_id, r.user_id)"
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val mediaType = rs.getString(1)
                val key = rs.getString(2)
                val viewerId = rs.getString(3)
                val plays = rs.getLong(4)
                val watchSec = rs.getLong(5)
                val completed = rs.getLong(6)
                val ratioBp = rs.getLong(7)
                if (mediaType == "movie") {
                    distinctMovieViewers += viewerId
                    addMediaCounts4(movieByKeyAndViewer.getOrPut(key) { HashMap() }, viewerId, plays, watchSec, completed, ratioBp)
                } else {
                    addMediaCounts4(showByKeyAndViewer.getOrPut(key) { HashMap() }, viewerId, plays, watchSec, completed, ratioBp)
                }
            }
        }
    }
}

@Suppress("LongParameterList")
private fun foldPartialMonthlyMediaByViewerSql(
    jdbc: Connection,
    scope: StatsQueryScope,
    partial: TimeRange,
    movieByKeyAndViewer: MutableMap<String, MutableMap<String, LongArray>>,
    showByKeyAndViewer: MutableMap<String, MutableMap<String, LongArray>>,
    distinctMovieViewers: MutableSet<String>,
) {
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), prefix = SqlColumnPrefix.P)
    val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        "SELECT m.media_type, m.title, m.grandparent_title, m.year, " +
            "COALESCE(amu.account_id, p.user_id), m.duration_ms, p.watched_duration_sec, p.is_watched " +
            "FROM playback_history p " +
            "JOIN history_media_dim m ON m.id = p.media_dim_id " +
            "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = p.user_id $whereSql"
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val mediaType = rs.getString(1)
                val title = rs.getString(2)
                val grandparentTitle = rs.getString(3)
                val year = rs.getObject(4)?.let { (it as Number).toInt() }
                val viewerId = rs.getString(5)
                val durationMs = rs.getLong(6)
                val watchedSec = rs.getInt(7)
                val isWatched = rs.getBoolean(8)
                val completed = if (isWatched) 1L else 0L
                val ratioBp = watchRatioToBp(watchedSec, durationMs, isWatched)
                if (mediaType.equals("movie", ignoreCase = true)) {
                    distinctMovieViewers += viewerId
                    val key = normalizeMovieKey(title, year)
                    addMediaCounts4(movieByKeyAndViewer.getOrPut(key) { HashMap() }, viewerId, 1L, watchedSec.toLong(), completed, ratioBp)
                } else if (mediaType.equals("episode", ignoreCase = true)) {
                    val key = normalizeShowKey(grandparentTitle, title)
                    addMediaCounts4(showByKeyAndViewer.getOrPut(key) { HashMap() }, viewerId, 1L, watchedSec.toLong(), completed, ratioBp)
                }
            }
        }
    }
}

private const val SERVER_RATING_KEY_SEPARATOR = '\u0000'

private fun encodeServerRatingKey(
    serverId: String,
    ratingKey: String,
): String = "$serverId$SERVER_RATING_KEY_SEPARATOR$ratingKey"

private fun decodeServerRatingKey(scopedKey: String): Pair<String, String> {
    val sep = scopedKey.indexOf(SERVER_RATING_KEY_SEPARATOR)
    return if (sep >= 0) {
        scopedKey.substring(0, sep) to scopedKey.substring(sep + 1)
    } else {
        "" to scopedKey
    }
}

private fun lookupLatestScopedRatingKeyMetadata(
    jdbc: Connection,
    scope: StatsQueryScope,
    scopedKeys: List<String>,
    mediaTypeLower: String?,
    excludeMovie: Boolean = false,
): Map<String, LatestPlayMeta> {
    if (scopedKeys.isEmpty()) return emptyMap()
    val decoded = scopedKeys.map { it to decodeServerRatingKey(it) }
    val clauses = mutableListOf("p.server_id = ?", "p.rating_key = ?")
    val baseParams = mutableListOf<Any>()
    if (mediaTypeLower != null) {
        clauses += "LOWER(m.media_type) = ?"
        baseParams += mediaTypeLower
    } else if (excludeMovie) {
        clauses += "LOWER(m.media_type) NOT IN ('movie', 'track', 'live_tv')"
    }
    appendHistoryScopeClauses(clauses, baseParams, scope, prefix = SqlColumnPrefix.P)
    val baseWhere = clauses.joinToString(" AND ")

    val result = HashMap<String, LatestPlayMeta>(scopedKeys.size)
    if (isPostgresConnection(jdbc)) {
        lookupLatestScopedRatingKeysLateralPg(jdbc, decoded, mediaTypeLower, excludeMovie, scope, result)
    } else {
        lookupLatestScopedRatingKeysPerKey(jdbc, baseWhere, baseParams, decoded, result)
    }
    val missing = decoded.filter { (key, _) -> result[key]?.thumbPath == null && key in result }
    fillMissingScopedThumbs(jdbc, baseWhere, baseParams, missing, result)
    return result
}

private fun lookupLatestScopedRatingKeysPerKey(
    jdbc: Connection,
    baseWhere: String,
    baseParams: List<Any>,
    decodedKeys: List<Pair<String, Pair<String, String>>>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val latestSql =
        "SELECT p.server_id, p.rating_key, m.media_type, m.title, m.grandparent_title, m.thumb_path " +
            "FROM playback_history p " +
            "JOIN history_media_dim m ON m.id = p.media_dim_id " +
            "WHERE $baseWhere ORDER BY p.stopped_at_ms DESC, p.id DESC LIMIT 1"
    jdbc.prepareStatement(latestSql).use { latestStmt ->
        for ((key, pair) in decodedKeys) {
            latestStmt.setString(1, pair.first)
            latestStmt.setString(2, pair.second)
            bindParams(latestStmt, baseParams, startIndex = 3)
            latestStmt.executeQuery().use { rs ->
                if (rs.next()) {
                    val sid = rs.getString(1)
                    val rk = rs.getString(2)
                    val thumb = rs.getString(6)?.takeIf { it.isNotBlank() }
                    result[key] =
                        LatestPlayMeta(
                            serverId = sid,
                            ratingKey = rk,
                            mediaType = rs.getString(3),
                            title = rs.getString(4),
                            grandparentTitle = rs.getString(5),
                            thumbServerId = if (thumb != null) sid else null,
                            thumbRatingKey = if (thumb != null) rk else null,
                            thumbPath = thumb,
                        )
                }
            }
        }
    }
}

private fun fillMissingScopedThumbs(
    jdbc: Connection,
    baseWhere: String,
    baseParams: List<Any>,
    missingKeys: List<Pair<String, Pair<String, String>>>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    if (missingKeys.isEmpty()) return
    val thumbSql =
        "SELECT p.server_id, p.rating_key, m.thumb_path " +
            "FROM playback_history p " +
            "JOIN history_media_dim m ON m.id = p.media_dim_id " +
            "WHERE $baseWhere AND m.thumb_path IS NOT NULL AND TRIM(m.thumb_path) <> '' " +
            "ORDER BY p.stopped_at_ms DESC, p.id DESC"
    jdbc.prepareStatement(thumbSql).use { thumbStmt ->
        for ((key, pair) in missingKeys) {
            thumbStmt.setString(1, pair.first)
            thumbStmt.setString(2, pair.second)
            bindParams(thumbStmt, baseParams, startIndex = 3)
            val foundThumb = findFirstNonBlankThumb(thumbStmt)
            if (foundThumb != null) {
                val existing = result.getValue(key)
                result[key] =
                    existing.copy(
                        thumbServerId = foundThumb.first,
                        thumbRatingKey = foundThumb.second,
                        thumbPath = foundThumb.third,
                    )
            }
        }
    }
}

@Suppress("LongParameterList")
private fun lookupLatestScopedRatingKeysLateralPg(
    jdbc: Connection,
    decodedKeys: List<Pair<String, Pair<String, String>>>,
    mediaTypeLower: String?,
    excludeMovie: Boolean,
    scope: StatsQueryScope,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val clauses = mutableListOf("p.server_id = k.sid", "p.rating_key = k.rk")
    val params = mutableListOf<Any>()
    if (mediaTypeLower != null) {
        clauses += "LOWER(m.media_type) = ?"
        params += mediaTypeLower
    } else if (excludeMovie) {
        clauses += "LOWER(m.media_type) NOT IN ('movie', 'track', 'live_tv')"
    }
    appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.P)
    val sql =
        """
        SELECT k.sid, k.rk, latest.server_id, latest.rating_key, latest.media_type,
               latest.title, latest.grandparent_title, latest.thumb_path
        FROM UNNEST(?::text[], ?::text[]) AS k(sid, rk)
        CROSS JOIN LATERAL (
            SELECT p.server_id,
                   p.rating_key,
                   m.media_type,
                   m.title,
                   m.grandparent_title,
                   m.thumb_path
            FROM playback_history p
            JOIN history_media_dim m ON m.id = p.media_dim_id
            WHERE ${clauses.joinToString(" AND ")}
            ORDER BY p.stopped_at_ms DESC, p.id DESC
            LIMIT 1
        ) latest
        """.trimIndent()
    val sidsArr = jdbc.createArrayOf("text", decodedKeys.map { it.second.first }.toTypedArray())
    val rksArr = jdbc.createArrayOf("text", decodedKeys.map { it.second.second }.toTypedArray())
    try {
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.setArray(1, sidsArr)
            stmt.setArray(2, rksArr)
            bindParams(stmt, params, startIndex = 3)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val key = encodeServerRatingKey(rs.getString(1), rs.getString(2))
                    val sid = rs.getString(3)
                    val rk = rs.getString(4)
                    val thumb = rs.getString(8)?.takeIf { it.isNotBlank() }
                    result[key] =
                        LatestPlayMeta(
                            serverId = sid,
                            ratingKey = rk,
                            mediaType = rs.getString(5),
                            title = rs.getString(6),
                            grandparentTitle = rs.getString(7),
                            thumbServerId = if (thumb != null) sid else null,
                            thumbRatingKey = if (thumb != null) rk else null,
                            thumbPath = thumb,
                        )
                }
            }
        }
    } finally {
        sidsArr.free()
        rksArr.free()
    }
}

private fun lookupLatestShowMetadata(
    jdbc: Connection,
    scope: StatsQueryScope,
    showKeys: List<String>,
): Map<String, LatestPlayMeta> =
    if (showKeys.isEmpty()) emptyMap() else lookupLatestShowMetadataFromDims(jdbc, scope, showKeys)

private data class DimIdBuckets(
    val allIds: MutableList<Long> = ArrayList(),
    val thumbIds: MutableList<Long> = ArrayList(),
)

private fun lookupMediaEntityIdsFromRollups(
    jdbc: Connection,
    rollupMediaType: String,
    mediaKeys: Set<String>,
): Set<Long> {
    if (mediaKeys.isEmpty()) return emptySet()
    val ids = LinkedHashSet<Long>(mediaKeys.size)
    for (chunk in mediaKeys.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        val placeholders = chunk.joinToString(",") { "?" }
        val sql =
            "SELECT DISTINCT media_entity_id FROM monthly_media_rollups " +
                "WHERE media_type = ? AND media_key IN ($placeholders) AND media_entity_id IS NOT NULL"
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.setString(1, rollupMediaType)
            chunk.forEachIndexed { idx, key -> stmt.setString(idx + 2, key) }
            stmt.executeQuery().use { rs ->
                while (rs.next()) ids += rs.getLong(1)
            }
        }
    }
    return ids
}

private data class RecentScanTracker(
    val targetKeys: Set<String>,
    val bestPlay: HashMap<String, Pair<Long, String>> = HashMap(targetKeys.size),
    val bestThumb: HashMap<String, Pair<Long, String>> = HashMap(targetKeys.size),
    val result: MutableMap<String, LatestPlayMeta>,
) {
    fun canStopEarly(currentStoppedAtMs: Long): Boolean {
        if (bestPlay.size < targetKeys.size || bestThumb.size < targetKeys.size) return false
        for ((ts, _) in bestPlay.values) {
            if (ts <= currentStoppedAtMs) return false
        }
        for ((ts, _) in bestThumb.values) {
            if (ts <= currentStoppedAtMs) return false
        }
        return true
    }
}

@Suppress("LongParameterList")
private fun scanRecentMediaMetadataFromDims(
    jdbc: Connection,
    scope: StatsQueryScope,
    isShow: Boolean,
    remainingLatest: MutableSet<String>,
    remainingThumb: MutableSet<String>,
    result: MutableMap<String, LatestPlayMeta>,
    scanLimit: Int,
) {
    if (scanLimit <= 0 || remainingLatest.isEmpty()) return
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.P)
    val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")} "
    // ORDER BY stopped_at_ms DESC (no id tie-break in SQL) streams directly off idx_playback_history_stopped_at,
    // idx_playback_history_user_stopped, or idx_playback_history_server_stopped with zero sort; exact id DESC
    // tie-breaking on identical timestamps is resolved while streaming.
    val sql =
        "SELECT p.stopped_at_ms, p.id, p.server_id, m.rating_key, m.media_type, " +
            "m.title, m.grandparent_title, m.thumb_path, m.year " +
            "FROM playback_history p " +
            "JOIN history_media_dim m ON m.id = p.media_dim_id " +
            "${whereSql}ORDER BY p.stopped_at_ms DESC LIMIT ?"
    val tracker = RecentScanTracker(targetKeys = HashSet(remainingLatest), result = result)
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.fetchSize = RECENT_META_FETCH_SIZE
        val nextIdx = bindParams(stmt, params, startIndex = 1)
        stmt.setInt(nextIdx, scanLimit)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val stoppedAtMs = rs.getLong(1)
                if (tracker.canStopEarly(stoppedAtMs)) break
                applyRecentDimMetaRow(rs, stoppedAtMs, isShow, tracker)
            }
        }
    }
    remainingLatest.removeAll(tracker.bestPlay.keys)
    remainingThumb.removeAll(tracker.bestThumb.keys)
}

private fun applyRecentDimMetaRow(
    rs: java.sql.ResultSet,
    stoppedAtMs: Long,
    isShow: Boolean,
    tracker: RecentScanTracker,
) {
    val mediaType = rs.getString(5)
    val expectedType = if (isShow) "episode" else "movie"
    if (!mediaType.equals(expectedType, ignoreCase = true)) return
    val rawTitle = rs.getString(6)
    val gp = rs.getString(7)
    val year = rs.getObject(9)?.let { (it as Number).toInt() }
    val key = if (isShow) normalizeShowKey(gp, rawTitle) else normalizeMovieKey(rawTitle, year)
    if (key !in tracker.targetKeys) return

    val playId = rs.getString(2)
    val sid = rs.getString(3)
    val rk = rs.getString(4)
    val thumb = rs.getString(8)?.takeIf { it.isNotBlank() }

    val prevPlay = tracker.bestPlay[key]
    val isBetterPlay = prevPlay == null || (stoppedAtMs == prevPlay.first && playId > prevPlay.second)
    if (isBetterPlay) {
        val existingThumb = tracker.result[key]
        val keepThumb = thumb == null && existingThumb?.thumbPath != null
        tracker.bestPlay[key] = stoppedAtMs to playId
        tracker.result[key] =
            LatestPlayMeta(
                serverId = sid,
                ratingKey = rk,
                mediaType = mediaType,
                title = if (isShow) normalizeShowTitle(gp, rawTitle) else rawTitle,
                grandparentTitle = gp,
                thumbServerId = if (keepThumb) existingThumb.thumbServerId else if (thumb != null) sid else null,
                thumbRatingKey = if (keepThumb) existingThumb.thumbRatingKey else if (thumb != null) rk else null,
                thumbPath = if (keepThumb) existingThumb.thumbPath else thumb,
                year = if (isShow) null else year,
            )
    }
    if (thumb != null) {
        val prevThumb = tracker.bestThumb[key]
        val isBetterThumb = prevThumb == null || (stoppedAtMs == prevThumb.first && playId > prevThumb.second)
        if (isBetterThumb) {
            tracker.bestThumb[key] = stoppedAtMs to playId
            tracker.result[key]?.let { existing ->
                tracker.result[key] = existing.copy(thumbServerId = sid, thumbRatingKey = rk, thumbPath = thumb)
            }
        }
    }
}

@Suppress("LongParameterList")
private fun resolveUnresolvedWithThumbFallback(
    jdbc: Connection,
    scope: StatsQueryScope,
    bucketsByKey: Map<String, DimIdBuckets>,
    isShow: Boolean,
    result: MutableMap<String, LatestPlayMeta>,
    remainingLatest: Set<String>,
    remainingThumb: Set<String>,
) {
    if (isPostgresConnection(jdbc)) {
        resolveUnresolvedBatchPg(jdbc, scope, bucketsByKey, isShow, result, remainingLatest, remainingThumb)
        return
    }
    for ((key, bucket) in bucketsByKey) {
        if (key in remainingLatest) {
            val latest = findLatestPlayMetaForMediaDimIds(jdbc, scope, bucket.allIds, isShow) ?: continue
            result[key] = latest
        }
        val existing = result[key] ?: continue
        if (key in remainingThumb && existing.thumbPath == null && bucket.thumbIds.isNotEmpty()) {
            val thumbMeta = findLatestPlayMetaForMediaDimIds(jdbc, scope, bucket.thumbIds, isShow)
            if (thumbMeta?.thumbPath != null) {
                result[key] =
                    existing.copy(
                        thumbServerId = thumbMeta.serverId,
                        thumbRatingKey = thumbMeta.ratingKey,
                        thumbPath = thumbMeta.thumbPath,
                    )
            }
        }
    }
}

@Suppress("LongParameterList")
private fun resolveUnresolvedBatchPg(
    jdbc: Connection,
    scope: StatsQueryScope,
    bucketsByKey: Map<String, DimIdBuckets>,
    isShow: Boolean,
    result: MutableMap<String, LatestPlayMeta>,
    remainingLatest: Set<String>,
    remainingThumb: Set<String>,
) {
    val latestPairs = ArrayList<Pair<String, Long>>()
    for ((key, bucket) in bucketsByKey) {
        if (key in remainingLatest) {
            for (id in bucket.allIds) latestPairs += key to id
        }
    }
    if (latestPairs.isNotEmpty()) {
        val resolvedLatest = queryLatestPlayMetaBatchPg(jdbc, scope, latestPairs, isShow)
        result.putAll(resolvedLatest)
    }

    val thumbPairs = ArrayList<Pair<String, Long>>()
    for ((key, bucket) in bucketsByKey) {
        val existing = result[key] ?: continue
        if (key in remainingThumb && existing.thumbPath == null && bucket.thumbIds.isNotEmpty()) {
            for (id in bucket.thumbIds) thumbPairs += key to id
        }
    }
    if (thumbPairs.isNotEmpty()) {
        val resolvedThumbs = queryLatestPlayMetaBatchPg(jdbc, scope, thumbPairs, isShow)
        for ((key, thumbMeta) in resolvedThumbs) {
            val existing = result[key] ?: continue
            if (thumbMeta.thumbPath != null) {
                result[key] =
                    existing.copy(
                        thumbServerId = thumbMeta.serverId,
                        thumbRatingKey = thumbMeta.ratingKey,
                        thumbPath = thumbMeta.thumbPath,
                    )
            }
        }
    }
}

private fun queryLatestPlayMetaBatchPg(
    jdbc: Connection,
    scope: StatsQueryScope,
    keyDimPairs: List<Pair<String, Long>>,
    isShow: Boolean,
): Map<String, LatestPlayMeta> {
    val clauses = mutableListOf("p.media_dim_id = d.id")
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.P)
    val sql =
        """
        SELECT DISTINCT ON (d.k)
               d.k, latest.stopped_at_ms, latest.id, latest.server_id,
               m.rating_key, m.media_type, m.title, m.grandparent_title, m.thumb_path, m.year
        FROM UNNEST(?::text[], ?::bigint[]) AS d(k, id)
        CROSS JOIN LATERAL (
            SELECT p.stopped_at_ms, p.id, p.server_id, p.media_dim_id
            FROM playback_history p
            WHERE ${clauses.joinToString(" AND ")}
            ORDER BY p.stopped_at_ms DESC, p.id DESC
            LIMIT 1
        ) latest
        JOIN history_media_dim m ON m.id = latest.media_dim_id
        ORDER BY d.k, latest.stopped_at_ms DESC, latest.id DESC
        """.trimIndent()
    val keysArr = jdbc.createArrayOf("text", keyDimPairs.map { it.first }.toTypedArray())
    val idsArr = jdbc.createArrayOf("bigint", keyDimPairs.map { it.second }.toTypedArray())
    val out = HashMap<String, LatestPlayMeta>()
    try {
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.setArray(1, keysArr)
            stmt.setArray(2, idsArr)
            bindParams(stmt, params, startIndex = 3)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    out[rs.getString(1)] = readDatedLatestPlayMeta(rs, isShow, startCol = 2).meta
                }
            }
        }
    } finally {
        keysArr.free()
        idsArr.free()
    }
    return out
}

fun lookupLatestShowMetadataFromDims(
    jdbc: Connection,
    scope: StatsQueryScope,
    showKeys: List<String>,
    recentScanLimit: Int = RECENT_META_SCAN_LIMIT,
): Map<String, LatestPlayMeta> {
    val result = HashMap<String, LatestPlayMeta>(showKeys.size)
    val remainingLatest = LinkedHashSet(showKeys)
    val remainingThumb = LinkedHashSet(showKeys)
    scanRecentMediaMetadataFromDims(jdbc, scope, isShow = true, remainingLatest, remainingThumb, result, recentScanLimit)
    val unresolved = remainingLatest + remainingThumb
    if (unresolved.isEmpty()) return result

    val bucketsByKey = HashMap<String, DimIdBuckets>(unresolved.size)
    val foldedTitles = unresolved.mapNotNullTo(LinkedHashSet()) { foldTitleForGraph(it).takeIf(String::isNotEmpty) }
    val matchedEntityIds = collectShowDimBucketsByFoldedTitles(jdbc, foldedTitles, unresolved, bucketsByKey)

    val missingAfterGraph = unresolved.filterTo(LinkedHashSet()) { it !in bucketsByKey }
    if (missingAfterGraph.isNotEmpty()) {
        val rollupEntityIds = lookupMediaEntityIdsFromRollups(jdbc, "episode", missingAfterGraph) - matchedEntityIds
        if (rollupEntityIds.isNotEmpty()) {
            collectShowDimBucketsByEntityIds(jdbc, rollupEntityIds, missingAfterGraph, bucketsByKey)
        }
        val stillMissing = missingAfterGraph.filterTo(LinkedHashSet()) { it !in bucketsByKey }
        if (stillMissing.isNotEmpty()) {
            collectUnlinkedShowDimBuckets(jdbc, stillMissing, bucketsByKey)
        }
    }

    resolveUnresolvedWithThumbFallback(jdbc, scope, bucketsByKey, isShow = true, result, remainingLatest, remainingThumb)
    return result
}

private fun collectShowDimBucketsByFoldedTitles(
    jdbc: Connection,
    foldedTitles: Set<String>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
): Set<Long> {
    if (foldedTitles.isEmpty()) return emptySet()
    val entityIds = LinkedHashSet<Long>(foldedTitles.size)
    for (chunk in foldedTitles.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        collectShowDimBucketsByTitleChunk(jdbc, chunk, targetKeys, bucketsByKey, entityIds)
    }
    return entityIds
}

private fun collectShowDimBucketsByTitleChunk(
    jdbc: Connection,
    chunk: List<String>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
    entityIds: MutableSet<Long>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val sql =
        "SELECT d.id, d.title, d.grandparent_title, d.thumb_path, e.id " +
            "FROM media_entities e " +
            "JOIN history_media_dim d ON d.media_entity_id = e.id " +
            "WHERE e.media_type = 'show' AND e.norm_title IN ($placeholders) AND LOWER(d.media_type) = 'episode'"
    jdbc.prepareStatement(sql).use { stmt ->
        chunk.forEachIndexed { idx, title -> stmt.setString(idx + 1, title) }
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                entityIds += rs.getLong(5)
                val key = normalizeShowKey(rs.getString(3), rs.getString(2))
                if (key !in targetKeys) continue
                val id = rs.getLong(1)
                val thumb = rs.getString(4)?.takeIf { it.isNotBlank() }
                val bucket = bucketsByKey.getOrPut(key) { DimIdBuckets() }
                bucket.allIds += id
                if (thumb != null) bucket.thumbIds += id
            }
        }
    }
}

private fun collectShowDimBucketsByEntityIds(
    jdbc: Connection,
    entityIds: Set<Long>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
    if (entityIds.isEmpty()) return
    for (chunk in entityIds.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        collectShowDimBucketsChunk(jdbc, chunk, targetKeys, bucketsByKey)
    }
}

private fun collectShowDimBucketsChunk(
    jdbc: Connection,
    chunk: List<Long>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val sql =
        "SELECT id, title, grandparent_title, thumb_path FROM history_media_dim " +
            "WHERE media_entity_id IN ($placeholders) AND LOWER(media_type) = 'episode'"
    jdbc.prepareStatement(sql).use { stmt ->
        chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = normalizeShowKey(rs.getString(3), rs.getString(2))
                if (key !in targetKeys) continue
                val id = rs.getLong(1)
                val thumb = rs.getString(4)?.takeIf { it.isNotBlank() }
                val bucket = bucketsByKey.getOrPut(key) { DimIdBuckets() }
                bucket.allIds += id
                if (thumb != null) bucket.thumbIds += id
            }
        }
    }
}

private fun collectUnlinkedShowDimBuckets(
    jdbc: Connection,
    fallbackKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
    val sql =
        "SELECT id, title, grandparent_title, thumb_path FROM history_media_dim " +
            "WHERE media_entity_id IS NULL AND LOWER(media_type) = 'episode'"
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = normalizeShowKey(rs.getString(3), rs.getString(2))
                if (key !in fallbackKeys) continue
                val id = rs.getLong(1)
                val thumb = rs.getString(4)?.takeIf { it.isNotBlank() }
                val bucket = bucketsByKey.getOrPut(key) { DimIdBuckets() }
                bucket.allIds += id
                if (thumb != null) bucket.thumbIds += id
            }
        }
    }
}

private data class DatedLatestPlayMeta(
    val stoppedAtMs: Long,
    val playId: String,
    val meta: LatestPlayMeta,
)

private fun readDatedLatestPlayMeta(
    rs: java.sql.ResultSet,
    isShow: Boolean,
    startCol: Int = 1,
): DatedLatestPlayMeta {
    val sid = rs.getString(startCol + 2)
    val rk = rs.getString(startCol + 3)
    val rawTitle = rs.getString(startCol + 5)
    val gp = rs.getString(startCol + 6)
    val thumb = rs.getString(startCol + 7)?.takeIf { it.isNotBlank() }
    val year = rs.getObject(startCol + 8)?.let { (it as Number).toInt() }
    return DatedLatestPlayMeta(
        stoppedAtMs = rs.getLong(startCol),
        playId = rs.getString(startCol + 1),
        meta =
            LatestPlayMeta(
                serverId = sid,
                ratingKey = rk,
                mediaType = rs.getString(startCol + 4),
                title = if (isShow) normalizeShowTitle(gp, rawTitle) else rawTitle,
                grandparentTitle = gp,
                thumbServerId = if (thumb != null) sid else null,
                thumbRatingKey = if (thumb != null) rk else null,
                thumbPath = thumb,
                year = if (isShow) null else year,
            ),
    )
}

private fun queryChunkLatestPlayMeta(
    jdbc: Connection,
    scope: StatsQueryScope,
    chunk: List<Long>,
    isShow: Boolean,
): DatedLatestPlayMeta? {
    val placeholders = chunk.joinToString(",") { "?" }
    val clauses = mutableListOf("p.media_dim_id IN ($placeholders)")
    val params = ArrayList<Any>(chunk.size + 4)
    params.addAll(chunk)
    appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.P)
    val sql =
        "SELECT p.stopped_at_ms, p.id, p.server_id, m.rating_key, m.media_type, " +
            "m.title, m.grandparent_title, m.thumb_path, m.year " +
            "FROM playback_history p " +
            "JOIN history_media_dim m ON m.id = p.media_dim_id " +
            "WHERE ${clauses.joinToString(" AND ")} " +
            "ORDER BY p.stopped_at_ms DESC, p.id DESC LIMIT 1"
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return null
            return readDatedLatestPlayMeta(rs, isShow)
        }
    }
}

private fun findLatestPlayMetaForMediaDimIds(
    jdbc: Connection,
    scope: StatsQueryScope,
    mediaDimIds: List<Long>,
    isShow: Boolean,
): LatestPlayMeta? {
    if (mediaDimIds.isEmpty()) return null
    var best: DatedLatestPlayMeta? = null
    for (chunk in mediaDimIds.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        val candidate = queryChunkLatestPlayMeta(jdbc, scope, chunk, isShow) ?: continue
        val current = best
        val isNewer =
            current == null ||
                candidate.stoppedAtMs > current.stoppedAtMs ||
                (candidate.stoppedAtMs == current.stoppedAtMs && candidate.playId > current.playId)
        if (isNewer) {
            best = candidate
        }
    }
    return best?.meta
}

private fun lookupLatestMovieMetadata(
    jdbc: Connection,
    scope: StatsQueryScope,
    movieKeys: List<String>,
): Map<String, LatestPlayMeta> =
    if (movieKeys.isEmpty()) emptyMap() else lookupLatestMovieMetadataFromDims(jdbc, scope, movieKeys)

fun lookupLatestMovieMetadataFromDims(
    jdbc: Connection,
    scope: StatsQueryScope,
    movieKeys: List<String>,
    recentScanLimit: Int = RECENT_META_SCAN_LIMIT,
): Map<String, LatestPlayMeta> {
    val result = HashMap<String, LatestPlayMeta>(movieKeys.size)
    val remainingLatest = LinkedHashSet(movieKeys)
    val remainingThumb = LinkedHashSet(movieKeys)
    // Movies have 1..2 media_dim rows per entity, so batched graph lookup on PostgreSQL avoids scanning recent plays.
    if (!isPostgresConnection(jdbc)) {
        scanRecentMediaMetadataFromDims(jdbc, scope, isShow = false, remainingLatest, remainingThumb, result, recentScanLimit)
    }
    val unresolved = remainingLatest + remainingThumb
    if (unresolved.isEmpty()) return result

    val bucketsByKey = HashMap<String, DimIdBuckets>(unresolved.size)
    val foldedTitles = LinkedHashSet<String>(unresolved.size)
    for (key in unresolved) {
        val (title, _) = parseMovieKey(key)
        val folded = foldTitleForGraph(title)
        if (folded.isNotEmpty()) {
            foldedTitles += folded
        }
    }
    val matchedEntityIds = collectMovieDimBucketsByFoldedTitles(jdbc, foldedTitles, unresolved, bucketsByKey)

    val missingAfterGraph = unresolved.filterTo(LinkedHashSet()) { it !in bucketsByKey }
    if (missingAfterGraph.isNotEmpty()) {
        val rollupEntityIds = lookupMediaEntityIdsFromRollups(jdbc, "movie", missingAfterGraph) - matchedEntityIds
        if (rollupEntityIds.isNotEmpty()) {
            collectMovieDimBucketsByEntityIds(jdbc, rollupEntityIds, missingAfterGraph, bucketsByKey)
        }
        val stillMissing = missingAfterGraph.filterTo(LinkedHashSet()) { it !in bucketsByKey }
        if (stillMissing.isNotEmpty()) {
            collectUnlinkedMovieDimBuckets(jdbc, stillMissing, bucketsByKey)
        }
    }

    resolveUnresolvedWithThumbFallback(jdbc, scope, bucketsByKey, isShow = false, result, remainingLatest, remainingThumb)
    return result
}

private fun collectMovieDimBucketsByFoldedTitles(
    jdbc: Connection,
    foldedTitles: Set<String>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
): Set<Long> {
    if (foldedTitles.isEmpty()) return emptySet()
    val entityIds = LinkedHashSet<Long>(foldedTitles.size)
    for (chunk in foldedTitles.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        collectMovieDimBucketsByTitleChunk(jdbc, chunk, targetKeys, bucketsByKey, entityIds)
    }
    return entityIds
}

private fun collectMovieDimBucketsByTitleChunk(
    jdbc: Connection,
    chunk: List<String>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
    entityIds: MutableSet<Long>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val sql =
        "SELECT d.id, d.title, d.year, d.thumb_path, e.id " +
            "FROM media_entities e " +
            "JOIN history_media_dim d ON d.media_entity_id = e.id " +
            "WHERE e.media_type = 'movie' AND e.norm_title IN ($placeholders) AND LOWER(d.media_type) = 'movie'"
    jdbc.prepareStatement(sql).use { stmt ->
        chunk.forEachIndexed { idx, title -> stmt.setString(idx + 1, title) }
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                entityIds += rs.getLong(5)
                val year = rs.getObject(3)?.let { (it as Number).toInt() }
                val key = normalizeMovieKey(rs.getString(2), year)
                if (key !in targetKeys) continue
                val id = rs.getLong(1)
                val thumb = rs.getString(4)?.takeIf { it.isNotBlank() }
                val bucket = bucketsByKey.getOrPut(key) { DimIdBuckets() }
                bucket.allIds += id
                if (thumb != null) bucket.thumbIds += id
            }
        }
    }
}

private fun collectMovieDimBucketsByEntityIds(
    jdbc: Connection,
    entityIds: Set<Long>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
    if (entityIds.isEmpty()) return
    for (chunk in entityIds.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        collectMovieDimBucketsChunk(jdbc, chunk, targetKeys, bucketsByKey)
    }
}

private fun collectMovieDimBucketsChunk(
    jdbc: Connection,
    chunk: List<Long>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val sql =
        "SELECT id, title, year, thumb_path FROM history_media_dim " +
            "WHERE media_entity_id IN ($placeholders) AND LOWER(media_type) = 'movie'"
    jdbc.prepareStatement(sql).use { stmt ->
        chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val year = rs.getObject(3)?.let { (it as Number).toInt() }
                val key = normalizeMovieKey(rs.getString(2), year)
                if (key !in targetKeys) continue
                val id = rs.getLong(1)
                val thumb = rs.getString(4)?.takeIf { it.isNotBlank() }
                val bucket = bucketsByKey.getOrPut(key) { DimIdBuckets() }
                bucket.allIds += id
                if (thumb != null) bucket.thumbIds += id
            }
        }
    }
}

private fun collectUnlinkedMovieDimBuckets(
    jdbc: Connection,
    fallbackKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
    val sql =
        "SELECT id, title, year, thumb_path FROM history_media_dim " +
            "WHERE media_entity_id IS NULL AND LOWER(media_type) = 'movie'"
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val year = rs.getObject(3)?.let { (it as Number).toInt() }
                val key = normalizeMovieKey(rs.getString(2), year)
                if (key !in fallbackKeys) continue
                val id = rs.getLong(1)
                val thumb = rs.getString(4)?.takeIf { it.isNotBlank() }
                val bucket = bucketsByKey.getOrPut(key) { DimIdBuckets() }
                bucket.allIds += id
                if (thumb != null) bucket.thumbIds += id
            }
        }
    }
}

private fun findFirstNonBlankThumb(stmt: PreparedStatement): Triple<String, String, String>? {
    stmt.executeQuery().use { rs ->
        while (rs.next()) {
            val sid = rs.getString(1)
            val rk = rs.getString(2)
            val thumb = rs.getString(3)
            if (!thumb.isNullOrBlank()) {
                return Triple(sid, rk, thumb)
            }
        }
    }
    return null
}

private fun selectTopOverviewWithTies(
    totals: Map<String, LongArray>,
    metric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): List<RankedMediaKey> {
    if (limit <= 0 || totals.isEmpty()) return emptyList()
    val comparator =
        when (metric) {
            TopMediaSortMetric.PLAYS ->
                compareByDescending<RankedMediaKey> { it.playCount }.thenByDescending { it.watchDurationSec }
            TopMediaSortMetric.DURATION ->
                compareByDescending<RankedMediaKey> { it.watchDurationSec }.thenByDescending { it.playCount }
        }
    val all =
        totals.entries.map { (key, vals) ->
            RankedMediaKey(
                key = key,
                playCount = vals[0],
                watchDurationSec = vals[1],
                completedPlays = vals[2],
                watchRatioBp = vals[3],
                effectiveCompletions = effectiveCompletions(vals[2], vals[3], watchedThresholdPercent),
            )
        }
    return selectTopKeysWithTies(all, comparator, limit)
}

private fun <T> selectTopKeysWithTies(
    items: List<T>,
    comparator: Comparator<T>,
    limit: Int,
): List<T> {
    if (limit <= 0 || items.isEmpty()) return emptyList()
    val sorted = items.sortedWith(comparator)
    if (sorted.size <= limit) return sorted
    val boundary = sorted[limit - 1]
    val result = ArrayList<T>(limit)
    for (entry in sorted) {
        if (result.size < limit || comparator.compare(entry, boundary) == 0) {
            result += entry
        } else {
            break
        }
    }
    return result
}

private fun selectTopRewatchKeysWithTies(
    items: List<RankedRewatchKey>,
    comparator: Comparator<RankedRewatchKey>,
    limit: Int,
): List<RankedRewatchKey> = selectTopKeysWithTies(items, comparator, limit)

private fun wrappedPersonalMovieKeyComparator(mode: TopMoviesRankingMode): Comparator<RankedMediaKey> =
    when (mode) {
        TopMoviesRankingMode.LONGEST ->
            compareByDescending<RankedMediaKey> { it.effectiveCompletions }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.watchRatioBp }
                .thenByDescending { it.playCount }
        TopMoviesRankingMode.WATCHES, TopMoviesRankingMode.VIEWERS ->
            compareByDescending<RankedMediaKey> { it.effectiveCompletions }
                .thenByDescending { it.watchRatioBp }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.playCount }
    }

private fun wrappedServerWideMovieKeyComparator(): Comparator<RankedMediaKey> =
    compareByDescending<RankedMediaKey> { it.uniqueViewers ?: 0 }
        .thenByDescending { it.effectiveCompletions }
        .thenByDescending { it.watchRatioBp }
        .thenByDescending { it.watchDurationSec }
        .thenByDescending { it.playCount }

private fun wrappedPersonalShowKeyComparator(metric: TopMediaSortMetric): Comparator<RankedMediaKey> =
    when (metric) {
        TopMediaSortMetric.PLAYS ->
            compareByDescending<RankedMediaKey> { it.effectiveCompletions }
                .thenByDescending { it.watchRatioBp }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.playCount }
        TopMediaSortMetric.DURATION ->
            compareByDescending<RankedMediaKey> { if (it.effectiveCompletions > 0L) 1 else 0 }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.effectiveCompletions }
                .thenByDescending { it.watchRatioBp }
                .thenByDescending { it.playCount }
    }

private fun wrappedHybridShowKeyComparator(metric: TopMediaSortMetric): Comparator<RankedMediaKey> =
    when (metric) {
        TopMediaSortMetric.PLAYS ->
            compareByDescending<RankedMediaKey> { it.hybridScore }
                .thenByDescending { it.effectiveCompletions }
                .thenByDescending { it.watchRatioBp }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.playCount }
        TopMediaSortMetric.DURATION ->
            compareByDescending<RankedMediaKey> { it.hybridScore }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.effectiveCompletions }
                .thenByDescending { it.watchRatioBp }
                .thenByDescending { it.playCount }
    }

private fun rewatchKeyComparator(metric: TopMediaSortMetric): Comparator<RankedRewatchKey> =
    when (metric) {
        TopMediaSortMetric.PLAYS ->
            compareByDescending<RankedRewatchKey> { it.rewatchCount }
                .thenByDescending { it.completedPlayCount }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.playCount }
        TopMediaSortMetric.DURATION ->
            compareByDescending<RankedRewatchKey> { it.watchDurationSec }
                .thenByDescending { it.rewatchCount }
                .thenByDescending { it.completedPlayCount }
                .thenByDescending { it.playCount }
    }

private fun buildHourlyRollupSqlFilter(
    serverId: String?,
    userIds: Set<String>?,
    fromHour: Long?,
    toHour: Long?,
): SqlFilterClause {
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    serverId?.let {
        clauses += "server_id = ?"
        params += it
    }
    appendUserFilter(clauses, params, userIds)
    fromHour?.let {
        clauses += "utc_hour >= ?"
        params += it
    }
    toHour?.let {
        clauses += "utc_hour <= ?"
        params += it
    }
    val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
    return SqlFilterClause(whereSql, params)
}

private fun buildDailyRollupSqlFilter(
    serverId: String?,
    userIds: Set<String>?,
    fromDay: Long?,
    toDay: Long?,
): SqlFilterClause {
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    serverId?.let {
        clauses += "server_id = ?"
        params += it
    }
    appendUserFilter(clauses, params, userIds)
    fromDay?.let {
        clauses += "utc_day >= ?"
        params += it
    }
    toDay?.let {
        clauses += "utc_day <= ?"
        params += it
    }
    val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
    return SqlFilterClause(whereSql, params)
}

private fun buildMonthlyRollupSqlFilter(
    serverId: String?,
    userIds: Set<String>?,
    fromMonth: Int?,
    toMonth: Int?,
): SqlFilterClause {
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    serverId?.let {
        clauses += "server_id = ?"
        params += it
    }
    appendUserFilter(clauses, params, userIds)
    fromMonth?.let {
        clauses += "utc_month >= ?"
        params += it
    }
    toMonth?.let {
        clauses += "utc_month <= ?"
        params += it
    }
    val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
    return SqlFilterClause(whereSql, params)
}

internal enum class SqlColumnPrefix(
    val sql: String,
) {
    NONE(""),
    P("p."),
    PH("ph."),
    R("r."),
}

private fun buildHistorySqlFilter(
    scope: StatsQueryScope,
    prefix: SqlColumnPrefix = SqlColumnPrefix.NONE,
): SqlFilterClause {
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope, prefix = prefix)
    val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
    return SqlFilterClause(whereSql, params)
}

internal fun appendHistoryScopeClauses(
    clauses: MutableList<String>,
    params: MutableList<Any>,
    scope: StatsQueryScope,
    prefix: SqlColumnPrefix = SqlColumnPrefix.NONE,
) {
    val colPrefix = prefix.sql
    scope.serverId?.let {
        clauses += "${colPrefix}server_id = ?"
        params += it
    }
    appendUserFilter(clauses, params, scope.userIds, prefix)
    scope.fromMs?.let {
        clauses += "${colPrefix}stopped_at_ms >= ?"
        params += it
    }
    scope.toMs?.let {
        clauses += "${colPrefix}stopped_at_ms <= ?"
        params += it
    }
}

private fun appendUserFilter(
    clauses: MutableList<String>,
    params: MutableList<Any>,
    userIds: Set<String>?,
    prefix: SqlColumnPrefix = SqlColumnPrefix.NONE,
) {
    if (userIds == null) return
    val colPrefix = prefix.sql
    when (userIds.size) {
        0 -> clauses += "1 = 0"
        1 -> {
            clauses += "${colPrefix}user_id = ?"
            params += userIds.single()
        }
        else -> {
            val sorted = userIds.sorted()
            clauses += "${colPrefix}user_id IN (${sorted.joinToString(",") { "?" }})"
            params.addAll(sorted)
        }
    }
}

internal fun bindParams(
    stmt: PreparedStatement,
    params: List<Any>,
    startIndex: Int,
): Int {
    var idx = startIndex
    for (param in params) {
        when (param) {
            is String -> stmt.setString(idx++, param)
            is Long -> stmt.setLong(idx++, param)
            is Int -> stmt.setInt(idx++, param)
            is Boolean -> stmt.setBoolean(idx++, param)
            else -> stmt.setObject(idx++, param)
        }
    }
    return idx
}

private fun addDecisionCounts(
    target: MutableMap<Pair<String, Boolean>, LongArray>,
    decision: String,
    hwTranscode: Boolean,
    plays: Long,
    watchSec: Long,
    completed: Long,
    bp: Long,
) {
    val arr = target.getOrPut(decision to hwTranscode) { LongArray(4) }
    arr[0] += plays
    arr[1] += watchSec
    arr[2] += completed
    arr[3] += bp
}

private fun addDailyCounts(
    target: MutableMap<Pair<Long, String?>, LongArray>,
    utcDay: Long,
    userId: String?,
    plays: Long,
    watchSec: Long,
) {
    val arr = target.getOrPut(utcDay to userId) { LongArray(2) }
    arr[0] += plays
    arr[1] += watchSec
}

private fun <K> addDimensionCounts(
    target: MutableMap<K, LongArray>,
    key: K,
    plays: Long,
    watchSec: Long,
) {
    val arr = target.getOrPut(key) { LongArray(2) }
    arr[0] += plays
    arr[1] += watchSec
}

private fun <K> addMediaCounts4(
    target: MutableMap<K, LongArray>,
    key: K,
    plays: Long,
    watchSec: Long,
    completed: Long,
    ratioBp: Long,
) {
    val arr = target.getOrPut(key) { LongArray(4) }
    arr[0] += plays
    arr[1] += watchSec
    arr[2] += completed
    arr[3] += ratioBp
}

private data class RankedTrackKey(
    val key: String,
    val playCount: Long,
    val listenDurationSec: Long,
    val uniqueListeners: Int?,
)

private data class RankedTrackRollupResult(
    val totalPlays: Long,
    val totalListenDurationSec: Long,
    val uniqueTracksCount: Int,
    val topTracks: List<RankedTrackKey>,
)

private data class LatestTrackMeta(
    val serverId: String,
    val ratingKey: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val thumbServerId: String?,
    val thumbRatingKey: String?,
    val thumbPath: String?,
)

private data class DatedLatestTrackMeta(
    val stoppedAtMs: Long,
    val playId: String,
    val meta: LatestTrackMeta,
)

private data class TrackDimIdBuckets(
    val allIds: MutableList<Long> = ArrayList(),
    val albumIds: MutableList<Long> = ArrayList(),
    val thumbIds: MutableList<Long> = ArrayList(),
)

private fun parseTrackKey(trackKey: String): Pair<String, String> {
    val sepIdx = trackKey.indexOf(MOVIE_KEY_YEAR_SEPARATOR)
    return if (sepIdx >= 0) {
        trackKey.substring(0, sepIdx) to trackKey.substring(sepIdx + 1)
    } else {
        "" to trackKey
    }
}

private fun topTrackKeyComparator(metric: TopMediaSortMetric): Comparator<RankedTrackKey> =
    when (metric) {
        TopMediaSortMetric.PLAYS ->
            compareByDescending<RankedTrackKey> { it.playCount }.thenByDescending { it.listenDurationSec }
        TopMediaSortMetric.DURATION ->
            compareByDescending<RankedTrackKey> { it.listenDurationSec }.thenByDescending { it.playCount }
    }

/**
 * Aggregates music (`media_type = 'track'`) plays across [scope] into listening totals and ranked top tracks,
 * using `monthly_media_rollups` for full UTC months and `playback_history` only for boundary partial months,
 * then resolving latest track metadata (title, artist, album, artwork) only for the winning top tracks.
 */
internal fun queryTopMusicTracks(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    metric: TopMediaSortMetric,
    limit: Int,
): TopMusicStatsRollup {
    val split = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    if (split.isEmpty) return TopMusicStatsRollup.EMPTY

    val jdbc = tx.connection.connection as Connection
    val cast = bigintCast(jdbc)
    val isPersonal = scope.userIds != null
    val safeLimit = limit.coerceAtLeast(0)

    val ranked =
        if (split.isFullMonthsOnly && safeLimit > 0) {
            queryFullMonthlyTracksRankedSql(jdbc, cast, scope, split, isPersonal, metric, safeLimit)
        } else {
            queryMixedMonthlyTracksRollup(jdbc, cast, scope, split, isPersonal, metric, safeLimit)
        }

    if (ranked.uniqueTracksCount == 0) return TopMusicStatsRollup.EMPTY
    if (safeLimit == 0 || ranked.topTracks.isEmpty()) {
        return TopMusicStatsRollup(
            totalPlays = ranked.totalPlays,
            totalListenDurationSec = ranked.totalListenDurationSec,
            uniqueTracksCount = ranked.uniqueTracksCount,
            topTracks = emptyList(),
        )
    }

    val metaByKey = lookupLatestTrackMetadataFromDims(jdbc, scope, ranked.topTracks.map { it.key })
    val resolvedTracks =
        ranked.topTracks
            .mapNotNull { candidate ->
                val meta = metaByKey[candidate.key] ?: return@mapNotNull null
                val resolvedServerId = meta.thumbServerId ?: meta.serverId
                val resolvedRatingKey = meta.thumbRatingKey ?: meta.ratingKey
                TopTrackRollupCandidate(
                    ratingKey = resolvedRatingKey,
                    title = meta.title,
                    artist = meta.artist,
                    album = meta.album,
                    playCount = candidate.playCount,
                    listenDurationSec = candidate.listenDurationSec,
                    thumbPath = meta.thumbPath,
                    serverId = resolvedServerId,
                    uniqueListeners = candidate.uniqueListeners,
                )
            }.sortedWith(topTrackCandidateComparator(metric))
            .take(safeLimit)

    return TopMusicStatsRollup(
        totalPlays = ranked.totalPlays,
        totalListenDurationSec = ranked.totalListenDurationSec,
        uniqueTracksCount = ranked.uniqueTracksCount,
        topTracks = resolvedTracks,
    )
}

@Suppress("LongParameterList")
private fun queryFullMonthlyTracksRankedSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    isPersonal: Boolean,
    metric: TopMediaSortMetric,
    limit: Int,
): RankedTrackRollupResult {
    val clauses = mutableListOf("r.media_type = 'track'")
    val params = mutableListOf<Any>()
    scope.serverId?.let {
        clauses += "r.server_id = ?"
        params += it
    }
    appendUserFilter(clauses, params, scope.userIds, prefix = SqlColumnPrefix.R)
    split.fullFromMonth?.let {
        clauses += "r.utc_month >= ?"
        params += it
    }
    split.fullToMonth?.let {
        clauses += "r.utc_month <= ?"
        params += it
    }
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val orderSql =
        when (metric) {
            TopMediaSortMetric.PLAYS -> "pc DESC, wd DESC"
            TopMediaSortMetric.DURATION -> "wd DESC, pc DESC"
        }
    val sql =
        if (isPersonal) {
            """
            WITH agg AS (
                SELECT r.media_key,
                       SUM(r.play_count)$cast AS pc,
                       SUM(r.watch_duration_sec)$cast AS wd
                FROM monthly_media_rollups r
                $whereSql
                GROUP BY r.media_key
            ),
            ranked AS (
                SELECT media_key, pc, wd,
                       COUNT(*) OVER () AS unique_count,
                       SUM(pc) OVER ()$cast AS grand_plays,
                       SUM(wd) OVER ()$cast AS grand_duration,
                       RANK() OVER (ORDER BY $orderSql) AS rnk
                FROM agg
            )
            SELECT media_key, pc, wd, unique_count, grand_plays, grand_duration
            FROM ranked
            WHERE rnk <= ?
            """.trimIndent()
        } else {
            """
            WITH agg AS (
                SELECT r.media_key,
                       SUM(r.play_count)$cast AS pc,
                       SUM(r.watch_duration_sec)$cast AS wd,
                       COUNT(DISTINCT COALESCE(amu.account_id, r.user_id)) AS ul
                FROM monthly_media_rollups r
                LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id
                $whereSql
                GROUP BY r.media_key
            ),
            ranked AS (
                SELECT media_key, pc, wd, ul,
                       COUNT(*) OVER () AS unique_count,
                       SUM(pc) OVER ()$cast AS grand_plays,
                       SUM(wd) OVER ()$cast AS grand_duration,
                       RANK() OVER (ORDER BY $orderSql) AS rnk
                FROM agg
            )
            SELECT media_key, pc, wd, ul, unique_count, grand_plays, grand_duration
            FROM ranked
            WHERE rnk <= ?
            """.trimIndent()
        }

    var totalPlays = 0L
    var totalDuration = 0L
    var uniqueCount = 0
    val candidates = ArrayList<RankedTrackKey>()
    jdbc.prepareStatement(sql).use { stmt ->
        val nextIdx = bindParams(stmt, params, startIndex = 1)
        stmt.setInt(nextIdx, limit)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = rs.getString(1)
                val plays = rs.getLong(2)
                val duration = rs.getLong(3)
                if (isPersonal) {
                    uniqueCount = rs.getInt(4)
                    totalPlays = rs.getLong(5)
                    totalDuration = rs.getLong(6)
                    candidates += RankedTrackKey(key, plays, duration, uniqueListeners = null)
                } else {
                    val listeners = rs.getInt(4)
                    uniqueCount = rs.getInt(5)
                    totalPlays = rs.getLong(6)
                    totalDuration = rs.getLong(7)
                    candidates += RankedTrackKey(key, plays, duration, uniqueListeners = listeners)
                }
            }
        }
    }
    return RankedTrackRollupResult(totalPlays, totalDuration, uniqueCount, candidates)
}

@Suppress("LongParameterList")
private fun queryMixedMonthlyTracksRollup(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    isPersonal: Boolean,
    metric: TopMediaSortMetric,
    limit: Int,
): RankedTrackRollupResult {
    val totals = HashMap<String, LongArray>()
    val listenersByTrack = if (isPersonal) null else HashMap<String, MutableSet<String>>()

    if (split.hasFullMonths) {
        foldFullMonthlyTracksSql(jdbc, cast, scope, split, isPersonal, totals, listenersByTrack)
    }
    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialMonthlyTracksSql(jdbc, scope, partial, isPersonal, totals, listenersByTrack)
    }
    if (totals.isEmpty()) {
        return RankedTrackRollupResult(0L, 0L, 0, emptyList())
    }

    var totalPlays = 0L
    var totalDuration = 0L
    val all = ArrayList<RankedTrackKey>(totals.size)
    for ((key, vals) in totals) {
        totalPlays += vals[0]
        totalDuration += vals[1]
        if (limit > 0) {
            all +=
                RankedTrackKey(
                    key = key,
                    playCount = vals[0],
                    listenDurationSec = vals[1],
                    uniqueListeners = listenersByTrack?.get(key)?.size,
                )
        }
    }
    val top = if (limit > 0) selectTopKeysWithTies(all, topTrackKeyComparator(metric), limit) else emptyList()
    return RankedTrackRollupResult(totalPlays, totalDuration, totals.size, top)
}

@Suppress("LongParameterList")
private fun foldFullMonthlyTracksSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    isPersonal: Boolean,
    totals: MutableMap<String, LongArray>,
    listenersByTrack: MutableMap<String, MutableSet<String>>?,
) {
    val clauses = mutableListOf("r.media_type = 'track'")
    val params = mutableListOf<Any>()
    scope.serverId?.let {
        clauses += "r.server_id = ?"
        params += it
    }
    appendUserFilter(clauses, params, scope.userIds, prefix = SqlColumnPrefix.R)
    split.fullFromMonth?.let {
        clauses += "r.utc_month >= ?"
        params += it
    }
    split.fullToMonth?.let {
        clauses += "r.utc_month <= ?"
        params += it
    }
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        if (isPersonal) {
            "SELECT r.media_key, SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast " +
                "FROM monthly_media_rollups r $whereSql GROUP BY r.media_key"
        } else {
            "SELECT r.media_key, COALESCE(amu.account_id, r.user_id), " +
                "SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast " +
                "FROM monthly_media_rollups r " +
                "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id " +
                "$whereSql GROUP BY r.media_key, COALESCE(amu.account_id, r.user_id)"
        }
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = rs.getString(1)
                if (isPersonal) {
                    addDimensionCounts(totals, key, rs.getLong(2), rs.getLong(3))
                } else {
                    val viewerId = rs.getString(2)
                    addDimensionCounts(totals, key, rs.getLong(3), rs.getLong(4))
                    listenersByTrack?.getOrPut(key) { HashSet() }?.add(viewerId)
                }
            }
        }
    }
}

@Suppress("LongParameterList")
private fun foldPartialMonthlyTracksSql(
    jdbc: Connection,
    scope: StatsQueryScope,
    partial: TimeRange,
    isPersonal: Boolean,
    totals: MutableMap<String, LongArray>,
    listenersByTrack: MutableMap<String, MutableSet<String>>?,
) {
    val clauses = mutableListOf("LOWER(m.media_type) = 'track'")
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), prefix = SqlColumnPrefix.P)
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        if (isPersonal) {
            "SELECT m.title, m.grandparent_title, p.watched_duration_sec " +
                "FROM playback_history p " +
                "JOIN history_media_dim m ON m.id = p.media_dim_id $whereSql"
        } else {
            "SELECT m.title, m.grandparent_title, p.watched_duration_sec, COALESCE(amu.account_id, p.user_id) " +
                "FROM playback_history p " +
                "JOIN history_media_dim m ON m.id = p.media_dim_id " +
                "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = p.user_id $whereSql"
        }
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val title = rs.getString(1)
                val artist = rs.getString(2)?.trim()?.takeIf { it.isNotEmpty() }
                val listenSec = rs.getInt(3).coerceAtLeast(0).toLong()
                val key = normalizeTrackKey(artist, title)
                addDimensionCounts(totals, key, 1L, listenSec)
                if (!isPersonal) {
                    listenersByTrack?.getOrPut(key) { HashSet() }?.add(rs.getString(4))
                }
            }
        }
    }
}

private fun lookupLatestTrackMetadataFromDims(
    jdbc: Connection,
    scope: StatsQueryScope,
    trackKeys: List<String>,
): Map<String, LatestTrackMeta> {
    if (trackKeys.isEmpty()) return emptyMap()
    val targetKeys = LinkedHashSet(trackKeys)
    val bucketsByKey = HashMap<String, TrackDimIdBuckets>(targetKeys.size)
    val foldedTitles = LinkedHashSet<String>(targetKeys.size)
    for (key in targetKeys) {
        val (_, title) = parseTrackKey(key)
        val foldedTitle = foldTitleForGraph(title)
        if (foldedTitle.isNotEmpty()) {
            foldedTitles += foldedTitle
        }
    }
    val matchedEntityIds = collectTrackDimBucketsByFoldedTitles(jdbc, foldedTitles, targetKeys, bucketsByKey)

    val missingAfterGraph = targetKeys.filterTo(LinkedHashSet()) { it !in bucketsByKey }
    if (missingAfterGraph.isNotEmpty()) {
        val rollupEntityIds = lookupMediaEntityIdsFromRollups(jdbc, "track", missingAfterGraph) - matchedEntityIds
        if (rollupEntityIds.isNotEmpty()) {
            collectTrackDimBucketsByEntityIds(jdbc, rollupEntityIds, missingAfterGraph, bucketsByKey)
        }
        val stillMissing = missingAfterGraph.filterTo(LinkedHashSet()) { it !in bucketsByKey }
        if (stillMissing.isNotEmpty()) {
            collectUnlinkedTrackDimBuckets(jdbc, stillMissing, bucketsByKey)
        }
    }

    val result = HashMap<String, LatestTrackMeta>(targetKeys.size)
    resolveTrackMetaBuckets(jdbc, scope, bucketsByKey, result)

    val unresolvedKeys = targetKeys.filterTo(LinkedHashSet()) { it !in result }
    if (unresolvedKeys.isNotEmpty()) {
        val fallbackBuckets = HashMap<String, TrackDimIdBuckets>(unresolvedKeys.size)
        val rollupEntityIds = lookupMediaEntityIdsFromRollups(jdbc, "track", unresolvedKeys) - matchedEntityIds
        if (rollupEntityIds.isNotEmpty()) {
            collectTrackDimBucketsByEntityIds(jdbc, rollupEntityIds, unresolvedKeys, fallbackBuckets)
        }
        collectUnlinkedTrackDimBuckets(jdbc, unresolvedKeys, fallbackBuckets)
        if (fallbackBuckets.isNotEmpty()) {
            resolveTrackMetaBuckets(jdbc, scope, fallbackBuckets, result)
        }
        val stillUnresolved = unresolvedKeys.filterTo(LinkedHashSet()) { it !in result }
        if (stillUnresolved.isNotEmpty()) {
            val allFallbackBuckets = HashMap<String, TrackDimIdBuckets>(stillUnresolved.size)
            collectAllTrackDimBuckets(jdbc, scope.serverId, stillUnresolved, allFallbackBuckets)
            if (allFallbackBuckets.isNotEmpty()) {
                resolveTrackMetaBuckets(jdbc, scope, allFallbackBuckets, result)
            }
        }
    }
    return result
}

private fun resolveTrackMetaBuckets(
    jdbc: Connection,
    scope: StatsQueryScope,
    bucketsByKey: Map<String, TrackDimIdBuckets>,
    result: MutableMap<String, LatestTrackMeta>,
) {
    if (isPostgresConnection(jdbc)) {
        resolveTrackMetaBatchPg(jdbc, scope, bucketsByKey, result)
    } else {
        resolveTrackMetaPerKey(jdbc, scope, bucketsByKey, result)
    }
}

private fun collectAllTrackDimBuckets(
    jdbc: Connection,
    serverId: String?,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, TrackDimIdBuckets>,
) {
    val sql =
        if (serverId != null) {
            "SELECT id, grandparent_title, title, parent_title, thumb_path FROM history_media_dim " +
                "WHERE server_id = ? AND LOWER(media_type) = 'track'"
        } else {
            "SELECT id, grandparent_title, title, parent_title, thumb_path FROM history_media_dim " +
                "WHERE LOWER(media_type) = 'track'"
        }
    jdbc.prepareStatement(sql).use { stmt ->
        if (serverId != null) stmt.setString(1, serverId)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = normalizeTrackKey(rs.getString(2), rs.getString(3))
                if (key !in targetKeys) continue
                addTrackDimBucket(bucketsByKey, key, rs.getLong(1), rs.getString(4), rs.getString(5))
            }
        }
    }
}

private fun collectTrackDimBucketsByFoldedTitles(
    jdbc: Connection,
    foldedTitles: Set<String>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, TrackDimIdBuckets>,
): Set<Long> {
    if (foldedTitles.isEmpty()) return emptySet()
    val entityIds = LinkedHashSet<Long>(foldedTitles.size)
    for (chunk in foldedTitles.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        collectTrackDimBucketsByTitleChunk(jdbc, chunk, targetKeys, bucketsByKey, entityIds)
    }
    return entityIds
}

private fun collectTrackDimBucketsByTitleChunk(
    jdbc: Connection,
    chunk: List<String>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, TrackDimIdBuckets>,
    entityIds: MutableSet<Long>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val sql =
        "SELECT d.id, d.grandparent_title, d.title, d.parent_title, d.thumb_path, e.id " +
            "FROM media_entities e " +
            "JOIN history_media_dim d ON d.media_entity_id = e.id " +
            "WHERE e.media_type = 'track' AND e.norm_title IN ($placeholders) AND LOWER(d.media_type) = 'track'"
    jdbc.prepareStatement(sql).use { stmt ->
        chunk.forEachIndexed { idx, title -> stmt.setString(idx + 1, title) }
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                entityIds += rs.getLong(6)
                val key = normalizeTrackKey(rs.getString(2), rs.getString(3))
                if (key !in targetKeys) continue
                addTrackDimBucket(bucketsByKey, key, rs.getLong(1), rs.getString(4), rs.getString(5))
            }
        }
    }
}

private fun addTrackDimBucket(
    bucketsByKey: MutableMap<String, TrackDimIdBuckets>,
    trackKey: String,
    id: Long,
    rawAlbum: String?,
    rawThumb: String?,
) {
    val album = rawAlbum?.trim()?.takeIf { it.isNotEmpty() }
    val thumb = rawThumb?.trim()?.takeIf { it.isNotEmpty() }
    val bucket = bucketsByKey.getOrPut(trackKey) { TrackDimIdBuckets() }
    bucket.allIds += id
    if (album != null) bucket.albumIds += id
    if (thumb != null) bucket.thumbIds += id
}

private fun collectTrackDimBucketsByEntityIds(
    jdbc: Connection,
    entityIds: Set<Long>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, TrackDimIdBuckets>,
) {
    if (entityIds.isEmpty()) return
    for (chunk in entityIds.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        collectTrackDimBucketsChunk(jdbc, chunk, targetKeys, bucketsByKey)
    }
}

private fun collectTrackDimBucketsChunk(
    jdbc: Connection,
    chunk: List<Long>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, TrackDimIdBuckets>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val sql =
        "SELECT id, grandparent_title, title, parent_title, thumb_path FROM history_media_dim " +
            "WHERE media_entity_id IN ($placeholders) AND LOWER(media_type) = 'track'"
    jdbc.prepareStatement(sql).use { stmt ->
        chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = normalizeTrackKey(rs.getString(2), rs.getString(3))
                if (key !in targetKeys) continue
                addTrackDimBucket(bucketsByKey, key, rs.getLong(1), rs.getString(4), rs.getString(5))
            }
        }
    }
}

private fun collectUnlinkedTrackDimBuckets(
    jdbc: Connection,
    fallbackKeys: Set<String>,
    bucketsByKey: MutableMap<String, TrackDimIdBuckets>,
) {
    val sql =
        "SELECT id, grandparent_title, title, parent_title, thumb_path FROM history_media_dim " +
            "WHERE media_entity_id IS NULL AND LOWER(media_type) = 'track'"
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = normalizeTrackKey(rs.getString(2), rs.getString(3))
                if (key !in fallbackKeys) continue
                addTrackDimBucket(bucketsByKey, key, rs.getLong(1), rs.getString(4), rs.getString(5))
            }
        }
    }
}

private fun resolveTrackMetaPerKey(
    jdbc: Connection,
    scope: StatsQueryScope,
    bucketsByKey: Map<String, TrackDimIdBuckets>,
    result: MutableMap<String, LatestTrackMeta>,
) {
    for ((key, bucket) in bucketsByKey) {
        var meta = findLatestTrackMetaForDimIds(jdbc, scope, bucket.allIds) ?: continue
        if (meta.album == null && bucket.albumIds.isNotEmpty()) {
            val albumMeta = findLatestTrackMetaForDimIds(jdbc, scope, bucket.albumIds)
            if (albumMeta?.album != null) {
                meta = meta.copy(album = albumMeta.album)
            }
        }
        if (meta.thumbPath == null && bucket.thumbIds.isNotEmpty()) {
            val thumbMeta = findLatestTrackMetaForDimIds(jdbc, scope, bucket.thumbIds)
            if (thumbMeta?.thumbPath != null) {
                meta =
                    meta.copy(
                        thumbServerId = thumbMeta.serverId,
                        thumbRatingKey = thumbMeta.ratingKey,
                        thumbPath = thumbMeta.thumbPath,
                    )
            }
        }
        result[key] = meta
    }
}

private fun resolveTrackMetaBatchPg(
    jdbc: Connection,
    scope: StatsQueryScope,
    bucketsByKey: Map<String, TrackDimIdBuckets>,
    result: MutableMap<String, LatestTrackMeta>,
) {
    val latestPairs = ArrayList<Pair<String, Long>>()
    for ((key, bucket) in bucketsByKey) {
        for (id in bucket.allIds) latestPairs += key to id
    }
    if (latestPairs.isNotEmpty()) {
        result.putAll(queryLatestTrackMetaBatchPg(jdbc, scope, latestPairs))
    }

    val albumPairs = ArrayList<Pair<String, Long>>()
    for ((key, bucket) in bucketsByKey) {
        val existing = result[key] ?: continue
        if (existing.album == null && bucket.albumIds.isNotEmpty()) {
            for (id in bucket.albumIds) albumPairs += key to id
        }
    }
    if (albumPairs.isNotEmpty()) {
        for ((key, albumMeta) in queryLatestTrackMetaBatchPg(jdbc, scope, albumPairs)) {
            val existing = result[key] ?: continue
            if (albumMeta.album != null) {
                result[key] = existing.copy(album = albumMeta.album)
            }
        }
    }

    val thumbPairs = ArrayList<Pair<String, Long>>()
    for ((key, bucket) in bucketsByKey) {
        val existing = result[key] ?: continue
        if (existing.thumbPath == null && bucket.thumbIds.isNotEmpty()) {
            for (id in bucket.thumbIds) thumbPairs += key to id
        }
    }
    if (thumbPairs.isNotEmpty()) {
        for ((key, thumbMeta) in queryLatestTrackMetaBatchPg(jdbc, scope, thumbPairs)) {
            val existing = result[key] ?: continue
            if (thumbMeta.thumbPath != null) {
                result[key] =
                    existing.copy(
                        thumbServerId = thumbMeta.serverId,
                        thumbRatingKey = thumbMeta.ratingKey,
                        thumbPath = thumbMeta.thumbPath,
                    )
            }
        }
    }
}

private fun queryLatestTrackMetaBatchPg(
    jdbc: Connection,
    scope: StatsQueryScope,
    keyDimPairs: List<Pair<String, Long>>,
): Map<String, LatestTrackMeta> {
    val clauses = mutableListOf("p.media_dim_id = d.id")
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.P)
    val sql =
        """
        SELECT DISTINCT ON (d.k)
               d.k, latest.stopped_at_ms, latest.id, latest.server_id,
               m.rating_key, m.title, m.grandparent_title, m.parent_title, m.thumb_path
        FROM UNNEST(?::text[], ?::bigint[]) AS d(k, id)
        CROSS JOIN LATERAL (
            SELECT p.stopped_at_ms, p.id, p.server_id, p.media_dim_id
            FROM playback_history p
            WHERE ${clauses.joinToString(" AND ")}
            ORDER BY p.stopped_at_ms DESC, p.id DESC
            LIMIT 1
        ) latest
        JOIN history_media_dim m ON m.id = latest.media_dim_id
        ORDER BY d.k, latest.stopped_at_ms DESC, latest.id DESC
        """.trimIndent()
    val keysArr = jdbc.createArrayOf("text", keyDimPairs.map { it.first }.toTypedArray())
    val idsArr = jdbc.createArrayOf("bigint", keyDimPairs.map { it.second }.toTypedArray())
    val out = HashMap<String, LatestTrackMeta>()
    try {
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.setArray(1, keysArr)
            stmt.setArray(2, idsArr)
            bindParams(stmt, params, startIndex = 3)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    out[rs.getString(1)] = readDatedLatestTrackMeta(rs, startCol = 2).meta
                }
            }
        }
    } finally {
        keysArr.free()
        idsArr.free()
    }
    return out
}

private fun findLatestTrackMetaForDimIds(
    jdbc: Connection,
    scope: StatsQueryScope,
    mediaDimIds: List<Long>,
): LatestTrackMeta? {
    if (mediaDimIds.isEmpty()) return null
    var best: DatedLatestTrackMeta? = null
    for (chunk in mediaDimIds.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        val candidate = queryChunkLatestTrackMeta(jdbc, scope, chunk) ?: continue
        val current = best
        val isNewer =
            current == null ||
                candidate.stoppedAtMs > current.stoppedAtMs ||
                (candidate.stoppedAtMs == current.stoppedAtMs && candidate.playId > current.playId)
        if (isNewer) {
            best = candidate
        }
    }
    return best?.meta
}

private fun queryChunkLatestTrackMeta(
    jdbc: Connection,
    scope: StatsQueryScope,
    chunk: List<Long>,
): DatedLatestTrackMeta? {
    val placeholders = chunk.joinToString(",") { "?" }
    val clauses = mutableListOf("p.media_dim_id IN ($placeholders)")
    val params = ArrayList<Any>(chunk.size + 4)
    params.addAll(chunk)
    appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.P)
    val sql =
        "SELECT p.stopped_at_ms, p.id, p.server_id, m.rating_key, m.title, " +
            "m.grandparent_title, m.parent_title, m.thumb_path " +
            "FROM playback_history p " +
            "JOIN history_media_dim m ON m.id = p.media_dim_id " +
            "WHERE ${clauses.joinToString(" AND ")} " +
            "ORDER BY p.stopped_at_ms DESC, p.id DESC LIMIT 1"
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return null
            return readDatedLatestTrackMeta(rs)
        }
    }
}

private fun readDatedLatestTrackMeta(
    rs: java.sql.ResultSet,
    startCol: Int = 1,
): DatedLatestTrackMeta {
    val sid = rs.getString(startCol + 2)
    val rk = rs.getString(startCol + 3)
    val title = rs.getString(startCol + 4)
    val artist = rs.getString(startCol + 5)?.trim()?.takeIf { it.isNotEmpty() }
    val album = rs.getString(startCol + 6)?.trim()?.takeIf { it.isNotEmpty() }
    val thumb = rs.getString(startCol + 7)?.trim()?.takeIf { it.isNotEmpty() }
    return DatedLatestTrackMeta(
        stoppedAtMs = rs.getLong(startCol),
        playId = rs.getString(startCol + 1),
        meta =
            LatestTrackMeta(
                serverId = sid,
                ratingKey = rk,
                title = title,
                artist = artist,
                album = album,
                thumbServerId = if (thumb != null) sid else null,
                thumbRatingKey = if (thumb != null) rk else null,
                thumbPath = thumb,
            ),
    )
}

private const val COL_SERVER_ID = 1
private const val COL_RATING_KEY = 2
private const val COL_TITLE = 3
private const val COL_YEAR = 4
private const val COL_THUMB_PATH = 5
private const val COL_DURATION_MS = 6
private const val COL_WATCHED_DURATION_SEC = 7
private const val COL_PAUSED_DURATION_SEC = 8
private const val COL_COMPLETION_PERCENT = 9
private const val COL_IS_WATCHED = 10
private const val COL_STARTED_AT_MS = 11
private const val COL_STOPPED_AT_MS = 12
private const val COL_ADDED_AT_MS = 13
private const val COL_CACHED_SECTION_KEY = 14

private const val BULK_PARAM_SERVER_ID = 1
private const val BULK_PARAM_SECTION_KEY = 2
private const val BULK_PARAM_DAY_START_MS = 3
private const val BULK_PARAM_DAY_END_MS = 4

/**
 * Fetches personal movie plays for Wrapped highlights, left-joining `media_items_cache` for library arrival timestamps.
 * Bounded to a single canonical viewer's [userIds] and `[fromMs, toMs]` window via existing indexes.
 */
internal fun queryPersonalMoviePlaysForHighlights(
    tx: JdbcTransaction,
    serverId: String?,
    userIds: Set<String>,
    fromMs: Long,
    toMs: Long,
): List<PersonalMoviePlayRow> {
    if (userIds.isEmpty() || fromMs > toMs) return emptyList()
    val jdbc = tx.connection.connection as Connection
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(
        clauses = clauses,
        params = params,
        scope = StatsQueryScope(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs),
        prefix = SqlColumnPrefix.PH,
    )
    clauses += "LOWER(m.media_type) = 'movie'"
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        """
        SELECT ph.server_id,
               ph.rating_key,
               m.title,
               m.year,
               m.thumb_path,
               m.duration_ms,
               ph.watched_duration_sec,
               ph.paused_duration_sec,
               ph.completion_percent,
               ph.is_watched,
               ph.started_at_ms,
               ph.stopped_at_ms,
               mic.added_at_ms,
               mic.section_key
        FROM playback_history ph
        JOIN history_media_dim m ON m.id = ph.media_dim_id
        LEFT JOIN media_items_cache mic
               ON mic.server_id = ph.server_id
              AND mic.rating_key = ph.rating_key
        $whereSql
        ORDER BY ph.stopped_at_ms ASC, ph.id ASC
        """.trimIndent()
    val rows = ArrayList<PersonalMoviePlayRow>()
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                rows +=
                    PersonalMoviePlayRow(
                        serverId = rs.getString(COL_SERVER_ID),
                        ratingKey = rs.getString(COL_RATING_KEY),
                        title = rs.getString(COL_TITLE),
                        year = rs.getObject(COL_YEAR)?.let { (it as Number).toInt() },
                        thumbPath = rs.getString(COL_THUMB_PATH),
                        durationMs = rs.getLong(COL_DURATION_MS),
                        watchedDurationSec = rs.getInt(COL_WATCHED_DURATION_SEC),
                        pausedDurationSec = rs.getInt(COL_PAUSED_DURATION_SEC),
                        completionPercent = rs.getDouble(COL_COMPLETION_PERCENT),
                        isWatched = rs.getBoolean(COL_IS_WATCHED),
                        startedAtMs = rs.getLong(COL_STARTED_AT_MS),
                        stoppedAtMs = rs.getLong(COL_STOPPED_AT_MS),
                        addedAtMs = rs.getObject(COL_ADDED_AT_MS)?.let { (it as Number).toLong() },
                        cachedSectionKey = rs.getString(COL_CACHED_SECTION_KEY),
                    )
            }
        }
    }
    return rows
}

/**
 * Identifies `(serverId, sectionKey, utcAddedDay)` buckets whose cached movie count in `media_items_cache`
 * exceeds [threshold], protecting `instantWatch` from NAS/library migrations. Uses `idx_media_items_cache_section_added`.
 */
internal fun queryBulkImportedMovieDays(
    tx: JdbcTransaction,
    buckets: Set<MovieImportDayBucket>,
    threshold: Int = BULK_IMPORT_MOVIE_DAY_THRESHOLD,
): Set<MovieImportDayBucket> {
    if (buckets.isEmpty()) return emptySet()
    val jdbc = tx.connection.connection as Connection
    val sql =
        """
        SELECT COUNT(*)
        FROM media_items_cache
        WHERE server_id = ?
          AND section_key = ?
          AND added_at_ms >= ?
          AND added_at_ms <= ?
          AND LOWER(media_type) = 'movie'
        """.trimIndent()
    val bulkDays = HashSet<MovieImportDayBucket>()
    jdbc.prepareStatement(sql).use { stmt ->
        for (bucket in buckets) {
            val dayStartMs = bucket.utcAddedDay * MILLIS_PER_UTC_DAY
            val dayEndMs = (bucket.utcAddedDay + 1L) * MILLIS_PER_UTC_DAY - 1L
            stmt.setString(BULK_PARAM_SERVER_ID, bucket.serverId)
            stmt.setString(BULK_PARAM_SECTION_KEY, bucket.sectionKey)
            stmt.setLong(BULK_PARAM_DAY_START_MS, dayStartMs)
            stmt.setLong(BULK_PARAM_DAY_END_MS, dayEndMs)
            stmt.executeQuery().use { rs ->
                if (rs.next() && rs.getLong(1) > threshold.toLong()) {
                    bulkDays += bucket
                }
            }
        }
    }
    return bulkDays
}
