package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.persistence.PreparedQuery
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.SqlWhereBuilder
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.buildWhere
import app.hononeko.miru.persistence.model.DailyMediaBucketRow
import java.sql.Connection

internal const val MEDIA_DIM_LOOKUP_CHUNK_SIZE = 500
internal const val PERSONAL_VIEWER_KEY = "__personal__"

/**
 * Returns `true` only when `stats_rollup_state` matches [STATS_ROLLUP_VERSION] with no active
 * chunked rebuild in progress (`rebuild_target_version IS NULL`).
 */
internal fun isRollupStateReady(jdbc: Connection): Boolean {
    val sql =
        "SELECT rollup_version, rebuild_target_version " +
            "FROM stats_rollup_state WHERE id = $STATS_ROLLUP_STATE_ID"
    return jdbc.createStatement().use { stmt ->
        stmt.executeQuery(sql).use { rs ->
            rs.next() &&
                rs.getInt(1) == STATS_ROLLUP_VERSION &&
                rs.getObject(2) == null
        }
    }
}

data class StatsQueryScope(
    val serverId: String?,
    val userIds: Set<String>?,
    val fromMs: Long?,
    val toMs: Long?,
    val toPlayIdExclusive: String? = null,
)

internal data class RankedMediaKey(
    val key: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val completedPlays: Long = 0L,
    val watchRatioBp: Long = 0L,
    val effectiveCompletions: Long = 0L,
    val uniqueViewers: Int? = null,
    val hybridScore: Double = 0.0,
)

internal data class RankedRewatchKey(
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

internal fun <T> selectTopKeysWithTies(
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

internal enum class SqlColumnPrefix(
    val sql: String,
) {
    NONE(""),
    P("p."),
    PH("ph."),
    R("r."),
}

internal fun addDecisionCounts(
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

internal fun addDailyCounts(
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

internal fun <K> addDimensionCounts(
    target: MutableMap<K, LongArray>,
    key: K,
    plays: Long,
    watchSec: Long,
) {
    val arr = target.getOrPut(key) { LongArray(2) }
    arr[0] += plays
    arr[1] += watchSec
}

internal fun <K> addMediaCounts4(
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

internal fun SqlWhereBuilder.andUserFilter(
    userIds: Set<String>?,
    prefix: SqlColumnPrefix = SqlColumnPrefix.NONE,
) {
    val colPrefix = prefix.sql
    userIds?.let { ids ->
        when (ids.size) {
            0 -> andRaw("1 = 0")
            1 ->
                and {
                    append("${colPrefix}user_id = ")
                    param(ids.single())
                }
            else ->
                and {
                    inStrings("${colPrefix}user_id", ids.sorted())
                }
        }
    }
}

internal fun SqlWhereBuilder.andHourlyRollupScope(
    serverId: String?,
    userIds: Set<String>?,
    fromHour: Long?,
    toHour: Long?,
    prefix: SqlColumnPrefix = SqlColumnPrefix.NONE,
) {
    val colPrefix = prefix.sql
    serverId?.let {
        and {
            append("${colPrefix}server_id = ")
            param(it)
        }
    }
    andUserFilter(userIds, prefix)
    fromHour?.let {
        and {
            append("${colPrefix}utc_hour >= ")
            param(it)
        }
    }
    toHour?.let {
        and {
            append("${colPrefix}utc_hour <= ")
            param(it)
        }
    }
}

internal fun SqlWhereBuilder.andDailyRollupScope(
    serverId: String?,
    userIds: Set<String>?,
    fromDay: Long?,
    toDay: Long?,
    prefix: SqlColumnPrefix = SqlColumnPrefix.NONE,
) {
    val colPrefix = prefix.sql
    serverId?.let {
        and {
            append("${colPrefix}server_id = ")
            param(it)
        }
    }
    andUserFilter(userIds, prefix)
    fromDay?.let {
        and {
            append("${colPrefix}utc_day >= ")
            param(it)
        }
    }
    toDay?.let {
        and {
            append("${colPrefix}utc_day <= ")
            param(it)
        }
    }
}

internal fun SqlWhereBuilder.andMonthlyRollupScope(
    serverId: String?,
    userIds: Set<String>?,
    fromMonth: Int?,
    toMonth: Int?,
    prefix: SqlColumnPrefix = SqlColumnPrefix.NONE,
) {
    val colPrefix = prefix.sql
    serverId?.let {
        and {
            append("${colPrefix}server_id = ")
            param(it)
        }
    }
    andUserFilter(userIds, prefix)
    fromMonth?.let {
        and {
            append("${colPrefix}utc_month >= ")
            param(it)
        }
    }
    toMonth?.let {
        and {
            append("${colPrefix}utc_month <= ")
            param(it)
        }
    }
}

internal fun buildHourlyRollupWhereQuery(
    serverId: String?,
    userIds: Set<String>?,
    fromHour: Long?,
    toHour: Long?,
    dialect: SqlDialectOps = SqlDialectOps.SQLITE,
    prefix: SqlColumnPrefix = SqlColumnPrefix.NONE,
): PreparedQuery =
    buildWhere(dialect) {
        andHourlyRollupScope(serverId, userIds, fromHour, toHour, prefix)
    }

internal fun buildDailyRollupWhereQuery(
    serverId: String?,
    userIds: Set<String>?,
    fromDay: Long?,
    toDay: Long?,
    dialect: SqlDialectOps = SqlDialectOps.SQLITE,
    prefix: SqlColumnPrefix = SqlColumnPrefix.NONE,
): PreparedQuery =
    buildWhere(dialect) {
        andDailyRollupScope(serverId, userIds, fromDay, toDay, prefix)
    }

internal fun buildMonthlyRollupWhereQuery(
    serverId: String?,
    userIds: Set<String>?,
    fromMonth: Int?,
    toMonth: Int?,
    dialect: SqlDialectOps = SqlDialectOps.SQLITE,
    prefix: SqlColumnPrefix = SqlColumnPrefix.NONE,
): PreparedQuery =
    buildWhere(dialect) {
        andMonthlyRollupScope(serverId, userIds, fromMonth, toMonth, prefix)
    }

internal fun SqlWhereBuilder.andHistoryScope(
    scope: StatsQueryScope,
    prefix: SqlColumnPrefix = SqlColumnPrefix.NONE,
) {
    val colPrefix = prefix.sql
    scope.serverId?.let { serverId ->
        and {
            append("${colPrefix}server_id = ")
            param(serverId)
        }
    }
    andUserFilter(scope.userIds, prefix)
    scope.fromMs?.let { fromMs ->
        and {
            append("${colPrefix}stopped_at_ms >= ")
            param(fromMs)
        }
    }
    scope.toMs?.let { toMs ->
        and {
            append("${colPrefix}stopped_at_ms <= ")
            param(toMs)
        }
        scope.toPlayIdExclusive?.let { toPlayIdExclusive ->
            and {
                append("(${colPrefix}stopped_at_ms < ")
                param(toMs)
                append(" OR ${colPrefix}id < ")
                param(toPlayIdExclusive)
                append(")")
            }
        }
    }
}

internal fun buildHistoryWhereQuery(
    scope: StatsQueryScope,
    prefix: SqlColumnPrefix = SqlColumnPrefix.NONE,
    dialect: SqlDialectOps = SqlDialectOps.SQLITE,
): PreparedQuery =
    buildWhere(dialect) {
        andHistoryScope(scope, prefix)
    }

private const val DAILY_MEDIA_MAX_PAIR_ID_OFFSET = 20

/**
 * Executes the aggregated daily-media CTE query over `playback_history` joined to `history_media_dim`.
 * When [bucketWidthMs] is non-null, groups by `(stopped_at_ms / bucketWidthMs, server_id, user_id, media_dim_id)`;
 * when `null`, groups by `(server_id, user_id, media_dim_id)` for a single calendar-day window.
 */
internal fun forEachDailyMediaBucketSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    where: PreparedQuery,
    bucketWidthMs: Long?,
    fetchSize: Int,
    onBucket: (DailyMediaBucketRow) -> Unit,
) {
    val bigintCast = dialect.bigintCastSuffix
    val maxPairExpr = dialect.maxLexPairExpr("ph.stopped_at_ms", "ph.id")
    val query =
        buildSql(dialect) {
            append(
                """
                WITH agg AS (
                    SELECT ph.server_id,
                           ph.user_id,
                           ph.media_dim_id,
                           COUNT(*)$bigintCast AS play_count,
                           COALESCE(SUM(ph.watched_duration_sec)$bigintCast, 0) AS watch_duration_sec,
                           MAX(ph.stopped_at_ms) AS max_stopped_at_ms,
                           MAX($maxPairExpr) AS max_pair
                    FROM playback_history ph
                """.trimIndent(),
            )
            append("\n")
            appendQuery(where)
            if (bucketWidthMs != null) {
                append("\n    GROUP BY (ph.stopped_at_ms / ")
                param(bucketWidthMs)
                append("), ph.server_id, ph.user_id, ph.media_dim_id")
            } else {
                append("\n    GROUP BY ph.server_id, ph.user_id, ph.media_dim_id")
            }
            append(
                """

                )
                SELECT a.server_id,
                       a.user_id,
                       a.play_count,
                       a.watch_duration_sec,
                       a.max_stopped_at_ms,
                       a.max_pair,
                       m.media_type,
                       m.rating_key,
                       m.title,
                       m.grandparent_title,
                       m.thumb_path
                FROM agg a
                JOIN history_media_dim m ON m.id = a.media_dim_id
                """.trimIndent(),
            )
        }
    query.forEachRow(jdbc, dialect, fetchSize = fetchSize) { rs ->
        val maxPair = rs.getString(6)
        val maxId =
            if (maxPair != null && maxPair.length >= DAILY_MEDIA_MAX_PAIR_ID_OFFSET) {
                maxPair.substring(DAILY_MEDIA_MAX_PAIR_ID_OFFSET)
            } else {
                ""
            }
        onBucket(
            DailyMediaBucketRow(
                serverId = rs.getString(1),
                userId = rs.getString(2),
                playCount = rs.getLong(3),
                watchDurationSec = rs.getLong(4),
                maxStoppedAtMs = rs.getLong(5),
                maxId = maxId,
                mediaType = rs.getString(7),
                ratingKey = rs.getString(8),
                title = rs.getString(9),
                grandparentTitle = rs.getString(10),
                thumbPath = rs.getString(11),
            ),
        )
    }
}
