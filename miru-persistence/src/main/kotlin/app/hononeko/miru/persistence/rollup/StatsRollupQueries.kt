package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.persistence.PreparedQuery
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.SqlWhereBuilder
import app.hononeko.miru.persistence.buildWhere

internal const val MEDIA_DIM_LOOKUP_CHUNK_SIZE = 500
internal const val PERSONAL_VIEWER_KEY = "__personal__"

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
