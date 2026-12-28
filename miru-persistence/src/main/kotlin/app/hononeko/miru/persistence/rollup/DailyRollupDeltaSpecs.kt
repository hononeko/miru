package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.table.DailyDecisionRollupsTable
import app.hononeko.miru.persistence.table.DailyMediaRollupsTable
import app.hononeko.miru.persistence.table.ServerDailyMediaRollupsTable
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import java.sql.PreparedStatement

internal data class DailyDecisionKey(
    val utcDay: Long,
    val serverId: String,
    val userId: String,
    val streamDecision: String,
    val hwTranscode: Boolean,
) : Comparable<DailyDecisionKey> {
    override fun compareTo(other: DailyDecisionKey): Int {
        var cmp = utcDay.compareTo(other.utcDay)
        if (cmp != 0) return cmp
        cmp = serverId.compareTo(other.serverId)
        if (cmp != 0) return cmp
        cmp = userId.compareTo(other.userId)
        if (cmp != 0) return cmp
        cmp = streamDecision.compareTo(other.streamDecision)
        if (cmp != 0) return cmp
        return hwTranscode.compareTo(other.hwTranscode)
    }
}

internal data class DailyMediaKey(
    val utcDay: Long,
    val serverId: String,
    val userId: String,
    val mediaType: String,
    val mediaKey: String,
) : Comparable<DailyMediaKey> {
    override fun compareTo(other: DailyMediaKey): Int {
        var cmp = utcDay.compareTo(other.utcDay)
        if (cmp != 0) return cmp
        cmp = serverId.compareTo(other.serverId)
        if (cmp != 0) return cmp
        cmp = userId.compareTo(other.userId)
        if (cmp != 0) return cmp
        cmp = mediaType.compareTo(other.mediaType)
        if (cmp != 0) return cmp
        return mediaKey.compareTo(other.mediaKey)
    }
}

internal data class ServerDailyMediaKey(
    val utcDay: Long,
    val serverId: String,
    val mediaType: String,
    val mediaKey: String,
) : Comparable<ServerDailyMediaKey> {
    override fun compareTo(other: ServerDailyMediaKey): Int {
        var cmp = utcDay.compareTo(other.utcDay)
        if (cmp != 0) return cmp
        cmp = serverId.compareTo(other.serverId)
        if (cmp != 0) return cmp
        cmp = mediaType.compareTo(other.mediaType)
        if (cmp != 0) return cmp
        return mediaKey.compareTo(other.mediaKey)
    }
}

internal class DailyDecisionDelta(
    var playCount: Long = 0L,
    var watchDurationSec: Long = 0L,
    var completedPlays: Long = 0L,
    var completionPercentBp: Long = 0L,
    var completionExcludedPlays: Long = 0L,
) {
    fun isZero(): Boolean =
        playCount == 0L &&
            watchDurationSec == 0L &&
            completedPlays == 0L &&
            completionPercentBp == 0L &&
            completionExcludedPlays == 0L
}

internal class DailyMediaRollupDelta(
    var playCount: Long = 0L,
    var watchDurationSec: Long = 0L,
    var completedPlays: Long = 0L,
    var watchRatioBp: Long = 0L,
) {
    fun isZero(): Boolean =
        playCount == 0L && watchDurationSec == 0L && completedPlays == 0L && watchRatioBp == 0L
}

@Suppress("LongParameterList")
private fun <T : Table, K : Comparable<K>> dailyMediaRollupDeltaSpec(
    table: T,
    keys: Array<Column<*>>,
    playCountColumn: Column<Long>,
    watchDurationSecColumn: Column<Long>,
    completedPlaysColumn: Column<Long>,
    watchRatioBpColumn: Column<Long>,
    populateKey: UpdateBuilder<*>.(K) -> Unit,
    bindPkParams: (PreparedStatement, SqlDialectOps, Int, K) -> Unit,
): RollupTableDeltaSpec<T, K, DailyMediaRollupDelta> {
    val wherePk = pkWhereClause(keys)
    return RollupTableDeltaSpec(
        table = table,
        keys = keys,
        playCountColumn = playCountColumn,
        isZero = DailyMediaRollupDelta::isZero,
        playCountDelta = { it.playCount },
        populate = { key, delta ->
            populateKey(key)
            this[playCountColumn] = delta.playCount
            this[watchDurationSecColumn] = delta.watchDurationSec
            this[completedPlaysColumn] = delta.completedPlays
            this[watchRatioBpColumn] = delta.watchRatioBp
        },
        onConflictUpdate = { stmt ->
            stmt[playCountColumn] = playCountColumn + insertValue(playCountColumn)
            stmt[watchDurationSecColumn] = watchDurationSecColumn + insertValue(watchDurationSecColumn)
            stmt[completedPlaysColumn] = completedPlaysColumn + insertValue(completedPlaysColumn)
            stmt[watchRatioBpColumn] = watchRatioBpColumn + insertValue(watchRatioBpColumn)
        },
        nonPositiveUpdateSql =
            "UPDATE ${table.tableName} " +
                "SET ${playCountColumn.name} = ${playCountColumn.name} + ?, " +
                "${watchDurationSecColumn.name} = ${watchDurationSecColumn.name} + ?, " +
                "${completedPlaysColumn.name} = ${completedPlaysColumn.name} + ?, " +
                "${watchRatioBpColumn.name} = ${watchRatioBpColumn.name} + ? " +
                "WHERE $wherePk",
        bindNonPositiveUpdate = { stmt, dialect, key, delta ->
            stmt.setLong(1, delta.playCount)
            stmt.setLong(2, delta.watchDurationSec)
            stmt.setLong(3, delta.completedPlays)
            stmt.setLong(4, delta.watchRatioBp)
            bindPkParams(stmt, dialect, 5, key)
        },
        deleteZeroSql = "DELETE FROM ${table.tableName} WHERE $wherePk AND ${playCountColumn.name} <= 0",
        bindPkParams = bindPkParams,
    )
}

private val DAILY_DECISION_KEYS: Array<Column<*>> =
    arrayOf(
        DailyDecisionRollupsTable.utcDay,
        DailyDecisionRollupsTable.serverId,
        DailyDecisionRollupsTable.userId,
        DailyDecisionRollupsTable.streamDecision,
        DailyDecisionRollupsTable.hwTranscode,
    )

private val DAILY_DECISION_PK_WHERE = pkWhereClause(DAILY_DECISION_KEYS)

internal val DAILY_DECISION_DELTA_SPEC =
    RollupTableDeltaSpec<DailyDecisionRollupsTable, DailyDecisionKey, DailyDecisionDelta>(
        table = DailyDecisionRollupsTable,
        keys = DAILY_DECISION_KEYS,
        playCountColumn = DailyDecisionRollupsTable.playCount,
        isZero = DailyDecisionDelta::isZero,
        playCountDelta = { it.playCount },
        populate = { key, delta ->
            this[DailyDecisionRollupsTable.utcDay] = key.utcDay
            this[DailyDecisionRollupsTable.serverId] = key.serverId
            this[DailyDecisionRollupsTable.userId] = key.userId
            this[DailyDecisionRollupsTable.streamDecision] = key.streamDecision
            this[DailyDecisionRollupsTable.hwTranscode] = key.hwTranscode
            this[DailyDecisionRollupsTable.playCount] = delta.playCount
            this[DailyDecisionRollupsTable.watchDurationSec] = delta.watchDurationSec
            this[DailyDecisionRollupsTable.completedPlays] = delta.completedPlays
            this[DailyDecisionRollupsTable.completionPercentBp] = delta.completionPercentBp
            this[DailyDecisionRollupsTable.completionExcludedPlays] = delta.completionExcludedPlays
        },
        onConflictUpdate = { stmt ->
            stmt[DailyDecisionRollupsTable.playCount] =
                DailyDecisionRollupsTable.playCount + insertValue(DailyDecisionRollupsTable.playCount)
            stmt[DailyDecisionRollupsTable.watchDurationSec] =
                DailyDecisionRollupsTable.watchDurationSec + insertValue(DailyDecisionRollupsTable.watchDurationSec)
            stmt[DailyDecisionRollupsTable.completedPlays] =
                DailyDecisionRollupsTable.completedPlays + insertValue(DailyDecisionRollupsTable.completedPlays)
            stmt[DailyDecisionRollupsTable.completionPercentBp] =
                DailyDecisionRollupsTable.completionPercentBp + insertValue(DailyDecisionRollupsTable.completionPercentBp)
            stmt[DailyDecisionRollupsTable.completionExcludedPlays] =
                DailyDecisionRollupsTable.completionExcludedPlays + insertValue(DailyDecisionRollupsTable.completionExcludedPlays)
        },
        nonPositiveUpdateSql =
            "UPDATE ${DailyDecisionRollupsTable.tableName} " +
                "SET play_count = play_count + ?, " +
                "watch_duration_sec = watch_duration_sec + ?, " +
                "completed_plays = completed_plays + ?, " +
                "completion_percent_bp = completion_percent_bp + ?, " +
                "completion_excluded_plays = completion_excluded_plays + ? " +
                "WHERE $DAILY_DECISION_PK_WHERE",
        bindNonPositiveUpdate = { stmt, dialect, key, delta ->
            stmt.setLong(1, delta.playCount)
            stmt.setLong(2, delta.watchDurationSec)
            stmt.setLong(3, delta.completedPlays)
            stmt.setLong(4, delta.completionPercentBp)
            stmt.setLong(5, delta.completionExcludedPlays)
            stmt.setLong(6, key.utcDay)
            stmt.setString(7, key.serverId)
            stmt.setString(8, key.userId)
            stmt.setString(9, key.streamDecision)
            dialect.bindBoolean(stmt, 10, key.hwTranscode)
        },
        deleteZeroSql =
            "DELETE FROM ${DailyDecisionRollupsTable.tableName} " +
                "WHERE $DAILY_DECISION_PK_WHERE AND play_count <= 0",
        bindPkParams = { stmt, dialect, startIdx, key ->
            stmt.setLong(startIdx, key.utcDay)
            stmt.setString(startIdx + 1, key.serverId)
            stmt.setString(startIdx + 2, key.userId)
            stmt.setString(startIdx + 3, key.streamDecision)
            dialect.bindBoolean(stmt, startIdx + 4, key.hwTranscode)
        },
    )

internal val DAILY_MEDIA_DELTA_SPEC =
    dailyMediaRollupDeltaSpec<DailyMediaRollupsTable, DailyMediaKey>(
        table = DailyMediaRollupsTable,
        keys =
            arrayOf(
                DailyMediaRollupsTable.utcDay,
                DailyMediaRollupsTable.serverId,
                DailyMediaRollupsTable.userId,
                DailyMediaRollupsTable.mediaType,
                DailyMediaRollupsTable.mediaKey,
            ),
        playCountColumn = DailyMediaRollupsTable.playCount,
        watchDurationSecColumn = DailyMediaRollupsTable.watchDurationSec,
        completedPlaysColumn = DailyMediaRollupsTable.completedPlays,
        watchRatioBpColumn = DailyMediaRollupsTable.watchRatioBp,
        populateKey = { key ->
            this[DailyMediaRollupsTable.utcDay] = key.utcDay
            this[DailyMediaRollupsTable.serverId] = key.serverId
            this[DailyMediaRollupsTable.userId] = key.userId
            this[DailyMediaRollupsTable.mediaType] = key.mediaType
            this[DailyMediaRollupsTable.mediaKey] = key.mediaKey
        },
        bindPkParams = { stmt, _, startIdx, key ->
            stmt.setLong(startIdx, key.utcDay)
            stmt.setString(startIdx + 1, key.serverId)
            stmt.setString(startIdx + 2, key.userId)
            stmt.setString(startIdx + 3, key.mediaType)
            stmt.setString(startIdx + 4, key.mediaKey)
        },
    )

internal val SERVER_DAILY_MEDIA_DELTA_SPEC =
    dailyMediaRollupDeltaSpec<ServerDailyMediaRollupsTable, ServerDailyMediaKey>(
        table = ServerDailyMediaRollupsTable,
        keys =
            arrayOf(
                ServerDailyMediaRollupsTable.utcDay,
                ServerDailyMediaRollupsTable.serverId,
                ServerDailyMediaRollupsTable.mediaType,
                ServerDailyMediaRollupsTable.mediaKey,
            ),
        playCountColumn = ServerDailyMediaRollupsTable.playCount,
        watchDurationSecColumn = ServerDailyMediaRollupsTable.watchDurationSec,
        completedPlaysColumn = ServerDailyMediaRollupsTable.completedPlays,
        watchRatioBpColumn = ServerDailyMediaRollupsTable.watchRatioBp,
        populateKey = { key ->
            this[ServerDailyMediaRollupsTable.utcDay] = key.utcDay
            this[ServerDailyMediaRollupsTable.serverId] = key.serverId
            this[ServerDailyMediaRollupsTable.mediaType] = key.mediaType
            this[ServerDailyMediaRollupsTable.mediaKey] = key.mediaKey
        },
        bindPkParams = { stmt, _, startIdx, key ->
            stmt.setLong(startIdx, key.utcDay)
            stmt.setString(startIdx + 1, key.serverId)
            stmt.setString(startIdx + 2, key.mediaType)
            stmt.setString(startIdx + 3, key.mediaKey)
        },
    )
