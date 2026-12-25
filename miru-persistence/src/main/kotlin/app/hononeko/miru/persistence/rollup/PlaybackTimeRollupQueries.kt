package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.analytics.rollup.BULK_IMPORT_MOVIE_DAY_THRESHOLD
import app.hononeko.miru.analytics.rollup.MILLIS_PER_UTC_DAY
import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.analytics.rollup.rollupUtcHour
import app.hononeko.miru.domain.EffectiveStreamDecision
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.classifyStreamDecision
import app.hononeko.miru.domain.normalizeClientKey
import app.hononeko.miru.domain.normalizePlatformKey
import app.hononeko.miru.domain.normalizePlayerPlatformKey
import app.hononeko.miru.domain.parsePlayerPlatformKey
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.buildWhere
import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.DecisionRollupBucket
import app.hononeko.miru.persistence.model.DimensionCountDuration
import app.hononeko.miru.persistence.model.HourlyPlayBucket
import app.hononeko.miru.persistence.model.HourlyUserPlayBucket
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.PersonalMoviePlayRow
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection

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
    val cast = SqlDialectOps.forConnection(jdbc).bigintCastSuffix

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
    val cast = SqlDialectOps.forConnection(jdbc).bigintCastSuffix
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
    val cast = SqlDialectOps.forConnection(jdbc).bigintCastSuffix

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
    val cast = SqlDialectOps.forConnection(jdbc).bigintCastSuffix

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
    val cast = SqlDialectOps.forConnection(jdbc).bigintCastSuffix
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
    val dialect = SqlDialectOps.forConnection(jdbc)
    val scope = StatsQueryScope(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs)
    val query =
        buildSql(dialect) {
            append(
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
                """.trimIndent(),
            )
            append(" ")
            appendQuery(
                buildWhere(dialect) {
                    andHistoryScope(scope, prefix = SqlColumnPrefix.PH)
                    andRaw("LOWER(m.media_type) = 'movie'")
                },
            )
            append(" ORDER BY ph.stopped_at_ms ASC, ph.id ASC")
        }
    val rows = ArrayList<PersonalMoviePlayRow>()
    query.forEachRow(jdbc, dialect) { rs ->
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
    val dialect = SqlDialectOps.forConnection(jdbc)
    val bulkDays = HashSet<MovieImportDayBucket>()
    for (bucket in buckets) {
        val dayStartMs = bucket.utcAddedDay * MILLIS_PER_UTC_DAY
        val dayEndMs = (bucket.utcAddedDay + 1L) * MILLIS_PER_UTC_DAY - 1L
        val query =
            buildSql(dialect) {
                bind("serverId", bucket.serverId)
                bind("sectionKey", bucket.sectionKey)
                bind("dayStartMs", dayStartMs)
                bind("dayEndMs", dayEndMs)
                append(
                    """
                    SELECT COUNT(*)
                    FROM media_items_cache
                    WHERE server_id = :serverId
                      AND section_key = :sectionKey
                      AND added_at_ms >= :dayStartMs
                      AND added_at_ms <= :dayEndMs
                      AND LOWER(media_type) = 'movie'
                    """.trimIndent(),
                )
            }
        val count = query.query(jdbc, dialect) { rs -> if (rs.next()) rs.getLong(1) else 0L }
        if (count > threshold.toLong()) {
            bulkDays += bucket
        }
    }
    return bulkDays
}
