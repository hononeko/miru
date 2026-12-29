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
    val dialect = SqlDialectOps.forConnection(jdbc)
    val cast = dialect.bigintCastSuffix

    if (split.isFullMonthsOnly) {
        val where = buildMonthlyRollupWhereQuery(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth, dialect)
        val query =
            buildSql(dialect) {
                append(
                    "SELECT device_dim_id, stream_profile_dim_id, SUM(play_count)$cast, SUM(watch_duration_sec)$cast " +
                        "FROM monthly_stream_tech_rollups ",
                )
                appendQuery(where)
                append(" GROUP BY device_dim_id, stream_profile_dim_id")
            }
        val results = ArrayList<StreamTechDimAggregate>()
        query.forEachRow(jdbc, dialect) { rs ->
            results +=
                StreamTechDimAggregate(
                    deviceDimId = rs.getInt(1),
                    streamProfileDimId = rs.getInt(2),
                    playCount = rs.getLong(3),
                    watchDurationSec = rs.getLong(4),
                )
        }
        return results
    }

    val totals = HashMap<Long, LongArray>()
    if (split.hasFullMonths) {
        val where = buildMonthlyRollupWhereQuery(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth, dialect)
        val query =
            buildSql(dialect) {
                append(
                    "SELECT device_dim_id, stream_profile_dim_id, SUM(play_count)$cast, SUM(watch_duration_sec)$cast " +
                        "FROM monthly_stream_tech_rollups ",
                )
                appendQuery(where)
                append(" GROUP BY device_dim_id, stream_profile_dim_id")
            }
        query.forEachRow(jdbc, dialect) { rs ->
            val key = packDimPair(rs.getInt(1), rs.getInt(2))
            val arr = totals.getOrPut(key) { LongArray(2) }
            arr[0] += rs.getLong(3)
            arr[1] += rs.getLong(4)
        }
    }

    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        val where = buildHistoryWhereQuery(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), dialect = dialect)
        val query =
            buildSql(dialect) {
                append(
                    "SELECT device_dim_id, stream_profile_dim_id, COUNT(*)$cast, COALESCE(SUM(watched_duration_sec)$cast, 0) " +
                        "FROM playback_history ",
                )
                appendQuery(where)
                append(" GROUP BY device_dim_id, stream_profile_dim_id")
            }
        query.forEachRow(jdbc, dialect) { rs ->
            val key = packDimPair(rs.getInt(1), rs.getInt(2))
            val arr = totals.getOrPut(key) { LongArray(2) }
            arr[0] += rs.getLong(3)
            arr[1] += rs.getLong(4)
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
    val dialect = SqlDialectOps.forConnection(jdbc)
    val table = if (scope.userIds == null) HourlyRollupTable.SERVER else HourlyRollupTable.USER

    if (split.isFullHoursOnly) {
        val results = ArrayList<HourlyPlayBucket>()
        forEachFullHourlyPlaybackSql(jdbc, dialect, table, scope, split) { utcHour, plays, watchSec ->
            results += HourlyPlayBucket(utcHour, playCount = plays, watchDurationSec = watchSec)
        }
        return results
    }

    val totals = HashMap<Long, LongArray>()
    if (split.hasFullHours) {
        forEachFullHourlyPlaybackSql(jdbc, dialect, table, scope, split) { utcHour, plays, watchSec ->
            addDimensionCounts(totals, utcHour, plays, watchSec)
        }
    }
    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialHourlyPlaybackSql(jdbc, dialect, scope, partial, totals)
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
    dialect: SqlDialectOps,
    table: HourlyRollupTable,
    scope: StatsQueryScope,
    split: HourlyRangeSplit,
    crossinline onRow: (utcHour: Long, plays: Long, watchSec: Long) -> Unit,
) {
    val cast = dialect.bigintCastSuffix
    val where = buildHourlyRollupWhereQuery(scope.serverId, scope.userIds, split.fullFromHour, split.fullToHour, dialect)
    val canSkipGroupBy = scope.userIds == null && scope.serverId != null
    val query =
        buildSql(dialect) {
            if (canSkipGroupBy) {
                append("SELECT utc_hour, play_count, watch_duration_sec FROM ${table.tableName} ")
                appendQuery(where)
            } else {
                append("SELECT utc_hour, SUM(play_count)$cast, SUM(watch_duration_sec)$cast FROM ${table.tableName} ")
                appendQuery(where)
                append(" GROUP BY utc_hour")
            }
        }
    query.forEachRow(jdbc, dialect) { rs ->
        onRow(rs.getLong(1), rs.getLong(2), rs.getLong(3))
    }
}

private fun foldPartialHourlyPlaybackSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    partial: TimeRange,
    totals: MutableMap<Long, LongArray>,
) {
    val cast = dialect.bigintCastSuffix
    val targetHour = rollupUtcHour(partial.fromMs)
    val where = buildHistoryWhereQuery(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), dialect = dialect)
    val query =
        buildSql(dialect) {
            append("SELECT COUNT(*)$cast, COALESCE(SUM(watched_duration_sec)$cast, 0) FROM playback_history ")
            appendQuery(where)
        }
    query.query(jdbc, dialect) { rs ->
        if (rs.next()) {
            val plays = rs.getLong(1)
            if (plays > 0L) {
                addDimensionCounts(totals, targetHour, plays, rs.getLong(2))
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
    val dialect = SqlDialectOps.forConnection(jdbc)
    val cast = dialect.bigintCastSuffix

    if (split.isFullHoursOnly) {
        val where = buildHourlyRollupWhereQuery(scope.serverId, scope.userIds, split.fullFromHour, split.fullToHour, dialect)
        val query =
            buildSql(dialect) {
                if (scope.serverId != null) {
                    append("SELECT utc_hour, user_id, play_count, watch_duration_sec FROM hourly_playback_rollups ")
                    appendQuery(where)
                } else {
                    append("SELECT utc_hour, user_id, SUM(play_count)$cast, SUM(watch_duration_sec)$cast FROM hourly_playback_rollups ")
                    appendQuery(where)
                    append(" GROUP BY utc_hour, user_id")
                }
            }
        val results = ArrayList<HourlyUserPlayBucket>()
        query.forEachRow(jdbc, dialect) { rs ->
            results +=
                HourlyUserPlayBucket(
                    utcHour = rs.getLong(1),
                    userId = rs.getString(2),
                    playCount = rs.getLong(3),
                    watchDurationSec = rs.getLong(4),
                )
        }
        return results
    }

    val totals = HashMap<Pair<Long, String>, LongArray>()
    if (split.hasFullHours) {
        val where = buildHourlyRollupWhereQuery(scope.serverId, scope.userIds, split.fullFromHour, split.fullToHour, dialect)
        val query =
            buildSql(dialect) {
                if (scope.serverId != null) {
                    append("SELECT utc_hour, user_id, play_count, watch_duration_sec FROM hourly_playback_rollups ")
                    appendQuery(where)
                } else {
                    append("SELECT utc_hour, user_id, SUM(play_count)$cast, SUM(watch_duration_sec)$cast FROM hourly_playback_rollups ")
                    appendQuery(where)
                    append(" GROUP BY utc_hour, user_id")
                }
            }
        query.forEachRow(jdbc, dialect) { rs ->
            addDimensionCounts(totals, rs.getLong(1) to rs.getString(2), rs.getLong(3), rs.getLong(4))
        }
    }

    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        val targetHour = rollupUtcHour(partial.fromMs)
        val where = buildHistoryWhereQuery(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), dialect = dialect)
        val query =
            buildSql(dialect) {
                append("SELECT user_id, COUNT(*)$cast, COALESCE(SUM(watched_duration_sec)$cast, 0) FROM playback_history ")
                appendQuery(where)
                append(" GROUP BY user_id")
            }
        query.forEachRow(jdbc, dialect) { rs ->
            addDimensionCounts(totals, targetHour to rs.getString(1), rs.getLong(2), rs.getLong(3))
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

    val jdbc = tx.connection.connection as Connection
    val dialect = SqlDialectOps.forConnection(jdbc)
    if (!isRollupStateReady(jdbc)) {
        val decisions = HashMap<Pair<String, Boolean>, LongArray>()
        val excludedPlays = foldPartialDecisionsSql(jdbc, dialect, scope, scope.fromMs, scope.toMs, decisions)
        val dailyBuckets =
            if (includeDailyBuckets) {
                queryLiveDailyBucketsSql(jdbc, dialect, scope, includePerDayUsers)
            } else {
                emptyList()
            }
        return DailyPlaybackStatsRollup(
            decisions =
                decisions.entries.map { (key, vals) ->
                    DecisionRollupBucket(
                        streamDecision = key.first,
                        hwTranscode = key.second,
                        playCount = vals[0],
                        watchDurationSec = vals[1],
                        completedPlays = vals[2],
                        completionPercentBp = vals[3],
                    )
                },
            dailyBuckets = dailyBuckets,
            completionExcludedPlays = excludedPlays,
        )
    }

    val monthSplit = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    val (decisions, partialExcludedPlays) = queryDecisionsRollup(jdbc, dialect, scope, monthSplit)
    val fullMonthExcludedPlays =
        if (monthSplit.isFullMonthsOnly || monthSplit.hasFullMonths) {
            queryFullMonthCompletionExcludedPlays(jdbc, dialect, scope, monthSplit)
        } else {
            0L
        }
    val dailyBuckets =
        if (includeDailyBuckets) {
            queryDailyBucketsRollup(jdbc, dialect, scope, daySplit, includePerDayUsers)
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
    val dialect = SqlDialectOps.forConnection(jdbc)
    val activeUserIds = HashSet<String>()
    if (monthSplit.isFullMonthsOnly || monthSplit.hasFullMonths) {
        val where = buildMonthlyRollupWhereQuery(scope.serverId, scope.userIds, monthSplit.fullFromMonth, monthSplit.fullToMonth, dialect)
        buildSql(dialect) {
            append("SELECT DISTINCT user_id FROM monthly_decision_rollups ")
            appendQuery(where)
        }.forEachRow(jdbc, dialect) { rs ->
            activeUserIds += rs.getString(1)
        }
    }
    for (partial in listOfNotNull(monthSplit.partialStart, monthSplit.partialEnd)) {
        val where = buildHistoryWhereQuery(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), dialect = dialect)
        buildSql(dialect) {
            append("SELECT DISTINCT user_id FROM playback_history ")
            appendQuery(where)
        }.forEachRow(jdbc, dialect) { rs ->
            activeUserIds += rs.getString(1)
        }
    }
    return activeUserIds
}

private fun queryFullMonthCompletionExcludedPlays(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
): Long {
    val cast = dialect.bigintCastSuffix
    val where =
        buildWhere(dialect) {
            andMonthlyRollupScope(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth)
            andRaw("dimension_type = '$ROLLUP_DIM_COMPLETION_EXCLUDED'")
        }
    return buildSql(dialect) {
        append("SELECT COALESCE(SUM(play_count)$cast, 0) FROM monthly_dimension_rollups ")
        appendQuery(where)
    }.query(jdbc, dialect) { rs ->
        if (rs.next()) rs.getLong(1) else 0L
    }
}

private fun queryDecisionsRollup(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
): Pair<List<DecisionRollupBucket>, Long> {
    val cast = dialect.bigintCastSuffix
    if (split.isFullMonthsOnly) {
        val where = buildMonthlyRollupWhereQuery(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth, dialect)
        val query =
            buildSql(dialect) {
                append(
                    "SELECT stream_decision, hw_transcode, SUM(play_count)$cast, SUM(watch_duration_sec)$cast, " +
                        "SUM(completed_plays)$cast, SUM(completion_percent_bp)$cast " +
                        "FROM monthly_decision_rollups ",
                )
                appendQuery(where)
                append(" GROUP BY stream_decision, hw_transcode")
            }
        val results = ArrayList<DecisionRollupBucket>(8)
        query.forEachRow(jdbc, dialect) { rs ->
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
        return results to 0L
    }

    val decisions = HashMap<Pair<String, Boolean>, LongArray>()
    if (split.hasFullMonths) {
        val where = buildMonthlyRollupWhereQuery(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth, dialect)
        val query =
            buildSql(dialect) {
                append(
                    "SELECT stream_decision, hw_transcode, SUM(play_count)$cast, SUM(watch_duration_sec)$cast, " +
                        "SUM(completed_plays)$cast, SUM(completion_percent_bp)$cast " +
                        "FROM monthly_decision_rollups ",
                )
                appendQuery(where)
                append(" GROUP BY stream_decision, hw_transcode")
            }
        query.forEachRow(jdbc, dialect) { rs ->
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

    var partialExcludedPlays = 0L
    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        val partialDaySplit = splitRangeByUtcDay(partial.fromMs, partial.toMs)
        if (partialDaySplit.hasFullDays) {
            partialExcludedPlays += foldFullDailyDecisionsSql(jdbc, dialect, scope, partialDaySplit, decisions)
        }
        for (dayPartial in listOfNotNull(partialDaySplit.partialStart, partialDaySplit.partialEnd)) {
            partialExcludedPlays += foldPartialDecisionsSql(jdbc, dialect, scope, dayPartial.fromMs, dayPartial.toMs, decisions)
        }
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

private fun foldFullDailyDecisionsSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: DailyRangeSplit,
    decisions: MutableMap<Pair<String, Boolean>, LongArray>,
): Long {
    val cast = dialect.bigintCastSuffix
    val where = buildDailyRollupWhereQuery(scope.serverId, scope.userIds, split.fullFromDay, split.fullToDay, dialect)
    val query =
        buildSql(dialect) {
            append(
                "SELECT stream_decision, hw_transcode, SUM(play_count)$cast, SUM(watch_duration_sec)$cast, " +
                    "SUM(completed_plays)$cast, SUM(completion_percent_bp)$cast, SUM(completion_excluded_plays)$cast " +
                    "FROM daily_decision_rollups ",
            )
            appendQuery(where)
            append(" GROUP BY stream_decision, hw_transcode")
        }
    var excludedPlays = 0L
    query.forEachRow(jdbc, dialect) { rs ->
        addDecisionCounts(
            target = decisions,
            decision = rs.getString(1),
            hwTranscode = rs.getBoolean(2),
            plays = rs.getLong(3),
            watchSec = rs.getLong(4),
            completed = rs.getLong(5),
            bp = rs.getLong(6),
        )
        excludedPlays += rs.getLong(7)
    }
    return excludedPlays
}

private fun foldPartialDecisionsSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    fromMs: Long?,
    toMs: Long?,
    decisions: MutableMap<Pair<String, Boolean>, LongArray>,
): Long {
    val cast = dialect.bigintCastSuffix
    val bpExpr = dialect.completionPercentBpExpr("p.completion_percent")
    val where = buildHistoryWhereQuery(scope.copy(fromMs = fromMs, toMs = toMs), SqlColumnPrefix.P, dialect)
    val query =
        buildSql(dialect) {
            append(
                """
                SELECT s.stream_decision, s.video_decision, s.audio_decision, s.hw_transcode, s.media_type,
                       a.is_watched, a.play_count, a.watch_duration_sec, a.completion_percent_bp
                FROM (
                    SELECT p.stream_profile_dim_id,
                           p.is_watched,
                           COUNT(*)$cast AS play_count,
                           COALESCE(SUM(p.watched_duration_sec)$cast, 0) AS watch_duration_sec,
                           COALESCE(SUM($bpExpr)$cast, 0) AS completion_percent_bp
                    FROM playback_history p
                """.trimIndent(),
            )
            append("\n")
            appendQuery(where)
            append(
                """

                    GROUP BY p.stream_profile_dim_id, p.is_watched
                ) a
                JOIN history_stream_profile_dim s ON s.id = a.stream_profile_dim_id
                """.trimIndent(),
            )
        }
    var excludedPlays = 0L
    query.forEachRow(jdbc, dialect) { rs ->
        val mediaType = rs.getString(5)
        val isWatched = rs.getBoolean(6)
        val playCount = rs.getLong(7)
        val watchSec = rs.getLong(8)
        val supportsCompletion = MediaPlaybackSemantics.supportsCompletionPercent(mediaType)
        if (!supportsCompletion) {
            excludedPlays += playCount
        }
        val effective =
            classifyStreamDecision(
                streamDecision = rs.getString(1),
                videoDecision = rs.getString(2),
                audioDecision = rs.getString(3),
                hwTranscode = rs.getBoolean(4),
                mediaType = mediaType,
            )
        val completed = if (isWatched) playCount else 0L
        val bp = if (supportsCompletion) rs.getLong(9) else 0L
        addDecisionCounts(
            target = decisions,
            decision = effective.rollupKey,
            hwTranscode = effective == EffectiveStreamDecision.HW_TRANSCODE,
            plays = playCount,
            watchSec = watchSec,
            completed = completed,
            bp = bp,
        )
    }
    return excludedPlays
}

private fun queryLiveDailyBucketsSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    includePerDayUsers: Boolean,
): List<DailyUserRollupBucket> {
    val cast = dialect.bigintCastSuffix
    val utcDayExpr = dialect.utcDayBucket("stopped_at_ms")
    val where = buildHistoryWhereQuery(scope, dialect = dialect)
    val query =
        buildSql(dialect) {
            if (includePerDayUsers) {
                append(
                    "SELECT $utcDayExpr AS utc_day, user_id, COUNT(*)$cast, " +
                        "COALESCE(SUM(watched_duration_sec)$cast, 0) FROM playback_history ",
                )
                appendQuery(where)
                append(" GROUP BY $utcDayExpr, user_id")
            } else {
                append(
                    "SELECT $utcDayExpr AS utc_day, COUNT(*)$cast, " +
                        "COALESCE(SUM(watched_duration_sec)$cast, 0) FROM playback_history ",
                )
                appendQuery(where)
                append(" GROUP BY $utcDayExpr")
            }
        }
    val results = ArrayList<DailyUserRollupBucket>()
    query.forEachRow(jdbc, dialect) { rs ->
        if (includePerDayUsers) {
            results += DailyUserRollupBucket(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4))
        } else {
            results += DailyUserRollupBucket(rs.getLong(1), null, rs.getLong(2), rs.getLong(3))
        }
    }
    return results
}

private fun queryDailyBucketsRollup(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: DailyRangeSplit,
    includePerDayUsers: Boolean,
): List<DailyUserRollupBucket> {
    if (split.isFullDaysOnly) {
        val results = ArrayList<DailyUserRollupBucket>(if (includePerDayUsers) 1_024 else 384)
        forEachFullDailyBucketSql(jdbc, dialect, scope, split, includePerDayUsers) { utcDay, userId, plays, watchSec ->
            results += DailyUserRollupBucket(utcDay, userId, plays, watchSec)
        }
        return results
    }

    val daily = HashMap<Pair<Long, String?>, LongArray>()
    if (split.hasFullDays) {
        forEachFullDailyBucketSql(jdbc, dialect, scope, split, includePerDayUsers) { utcDay, userId, plays, watchSec ->
            addDailyCounts(daily, utcDay, userId, plays, watchSec)
        }
    }

    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialDailyBucketsSql(jdbc, dialect, scope, partial, includePerDayUsers, daily)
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
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: DailyRangeSplit,
    includePerDayUsers: Boolean,
    crossinline onRow: (utcDay: Long, userId: String?, plays: Long, watchSec: Long) -> Unit,
) {
    val cast = dialect.bigintCastSuffix
    val where = buildDailyRollupWhereQuery(scope.serverId, scope.userIds, split.fullFromDay, split.fullToDay, dialect)
    val query =
        buildSql(dialect) {
            if (includePerDayUsers) {
                append("SELECT utc_day, user_id, play_count, watch_duration_sec FROM daily_playback_rollups ")
                appendQuery(where)
            } else {
                append("SELECT utc_day, SUM(play_count)$cast, SUM(watch_duration_sec)$cast FROM daily_playback_rollups ")
                appendQuery(where)
                append(" GROUP BY utc_day")
            }
        }
    query.forEachRow(jdbc, dialect) { rs ->
        if (includePerDayUsers) {
            onRow(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4))
        } else {
            onRow(rs.getLong(1), null, rs.getLong(2), rs.getLong(3))
        }
    }
}

private fun foldPartialDailyBucketsSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    partial: TimeRange,
    includePerDayUsers: Boolean,
    daily: MutableMap<Pair<Long, String?>, LongArray>,
) {
    val cast = dialect.bigintCastSuffix
    val utcDay = rollupUtcDay(partial.fromMs)
    val where = buildHistoryWhereQuery(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), dialect = dialect)
    val query =
        buildSql(dialect) {
            if (includePerDayUsers) {
                append("SELECT user_id, COUNT(*)$cast, COALESCE(SUM(watched_duration_sec)$cast, 0) FROM playback_history ")
                appendQuery(where)
                append(" GROUP BY user_id")
            } else {
                append("SELECT COUNT(*)$cast, COALESCE(SUM(watched_duration_sec)$cast, 0) FROM playback_history ")
                appendQuery(where)
            }
        }
    query.forEachRow(jdbc, dialect) { rs ->
        if (includePerDayUsers) {
            addDailyCounts(daily, utcDay, rs.getString(1), rs.getLong(2), rs.getLong(3))
        } else {
            val plays = rs.getLong(1)
            if (plays > 0L) {
                addDailyCounts(daily, utcDay, null, plays, rs.getLong(2))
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
    val dialect = SqlDialectOps.forConnection(jdbc)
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
            dialect = dialect,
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
            dialect = dialect,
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
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    requestedTypes: List<String>,
    platforms: MutableMap<String, LongArray>,
    clients: MutableMap<String, LongArray>,
    libraries: MutableMap<Pair<String, String?>, LongArray>,
    playerPlatforms: MutableMap<Pair<String, String?>, LongArray>,
) {
    val cast = dialect.bigintCastSuffix
    val where =
        buildWhere(dialect) {
            andMonthlyRollupScope(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth)
            and {
                if (requestedTypes.size == 1) {
                    append("dimension_type = ")
                    param(requestedTypes.single())
                } else {
                    inStrings("dimension_type", requestedTypes)
                }
            }
        }
    val query =
        buildSql(dialect) {
            append(
                """
                SELECT dimension_type,
                       CASE WHEN dimension_type = '$ROLLUP_DIM_LIBRARY' THEN server_id ELSE '' END,
                       dimension_key,
                       SUM(play_count)$cast,
                       SUM(watch_duration_sec)$cast
                FROM monthly_dimension_rollups
                """.trimIndent(),
            )
            append("\n")
            appendQuery(where)
            append(
                """

                GROUP BY dimension_type,
                         CASE WHEN dimension_type = '$ROLLUP_DIM_LIBRARY' THEN server_id ELSE '' END,
                         dimension_key
                """.trimIndent(),
            )
        }
    query.forEachRow(jdbc, dialect) { rs ->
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

private fun foldPartialMonthlyDimensionsSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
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
    val where = buildHistoryWhereQuery(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), SqlColumnPrefix.P, dialect)
    val query =
        buildSql(dialect) {
            append(
                "SELECT p.server_id, m.library_section_key, m.media_type, d.player_platform, d.player_product, d.player_name, " +
                    "p.watched_duration_sec " +
                    "FROM playback_history p " +
                    "JOIN history_media_dim m ON m.id = p.media_dim_id " +
                    "JOIN history_device_dim d ON d.id = p.device_dim_id ",
            )
            appendQuery(where)
        }
    query.forEachRow(jdbc, dialect) { rs ->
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
