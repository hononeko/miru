package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.persistence.PreparedQuery
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.SqlWhereBuilder
import app.hononeko.miru.persistence.buildWhere
import java.sql.PreparedStatement

internal const val MEDIA_DIM_LOOKUP_CHUNK_SIZE = 500
internal const val PERSONAL_VIEWER_KEY = "__personal__"

data class StatsQueryScope(
    val serverId: String?,
    val userIds: Set<String>?,
    val fromMs: Long?,
    val toMs: Long?,
    val toPlayIdExclusive: String? = null,
)

internal data class SqlFilterClause(
    val whereSql: String,
    val params: List<Any>,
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

internal fun buildHourlyRollupSqlFilter(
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

internal fun buildDailyRollupSqlFilter(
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

internal fun buildMonthlyRollupSqlFilter(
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

internal fun buildHistorySqlFilter(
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
    scope.toMs?.let { toMs ->
        clauses += "${colPrefix}stopped_at_ms <= ?"
        params += toMs
        scope.toPlayIdExclusive?.let { toPlayIdExclusive ->
            clauses += "(${colPrefix}stopped_at_ms < ? OR ${colPrefix}id < ?)"
            params += toMs
            params += toPlayIdExclusive
        }
    }
}

internal fun appendUserFilter(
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
    scope.userIds?.let { userIds ->
        when (userIds.size) {
            0 -> andRaw("1 = 0")
            1 ->
                and {
                    append("${colPrefix}user_id = ")
                    param(userIds.single())
                }
            else ->
                and {
                    inStrings("${colPrefix}user_id", userIds.sorted())
                }
        }
    }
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
