package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.exposed.getNullableInt
import app.hononeko.miru.persistence.exposed.getNullableLong
import app.hononeko.miru.persistence.table.DailyDecisionRollupsTable
import app.hononeko.miru.persistence.table.DailyMediaRollupsTable
import app.hononeko.miru.persistence.table.DailyPlaybackRollupsTable
import app.hononeko.miru.persistence.table.HourlyPlaybackRollupsTable
import app.hononeko.miru.persistence.table.MonthlyDecisionRollupsTable
import app.hononeko.miru.persistence.table.MonthlyDimensionRollupsTable
import app.hononeko.miru.persistence.table.MonthlyMediaRollupsTable
import app.hononeko.miru.persistence.table.MonthlyStreamTechRollupsTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.ServerDailyMediaRollupsTable
import app.hononeko.miru.persistence.table.ServerHourlyPlaybackRollupsTable
import app.hononeko.miru.persistence.table.ServerMonthlyMediaRollupsTable
import app.hononeko.miru.persistence.table.StatsRollupStateTable
import app.hononeko.miru.persistence.table.YearlyMediaRollupsTable
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.castTo
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.upsert
import java.sql.Connection
import java.sql.ResultSet

private const val REBUILD_STREAM_FETCH_SIZE = 5_000

internal fun isStatsRollupStateInSync(): Boolean {
    val state =
        StatsRollupStateTable
            .selectAll()
            .where { StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }
            .singleOrNull()
            ?: return false
    if (state[StatsRollupStateTable.rollupVersion] != STATS_ROLLUP_VERSION) return false
    if (state[StatsRollupStateTable.rebuildTargetVersion] != null) return false

    val countExpr = PlaybackHistoryTable.id.count()
    val maxStoppedExpr = PlaybackHistoryTable.stoppedAtMs.max()
    val sumWatchedExpr = PlaybackHistoryTable.watchedDurationSec.castTo(LongColumnType()).sum()
    val historyRow = PlaybackHistoryTable.select(countExpr, maxStoppedExpr, sumWatchedExpr).single()
    val historyCount = historyRow[countExpr]
    val historyMaxStopped = historyRow[maxStoppedExpr]
    val historySumWatched = historyRow[sumWatchedExpr] ?: 0L

    val stateMatchesHistory =
        state[StatsRollupStateTable.historyRowCount] == historyCount &&
            state[StatsRollupStateTable.historyMaxStoppedAtMs] == historyMaxStopped &&
            state[StatsRollupStateTable.historySumWatchedSec] == historySumWatched
    if (!stateMatchesHistory) return false

    val decCountExpr = MonthlyDecisionRollupsTable.playCount.sum()
    val decWatchedExpr = MonthlyDecisionRollupsTable.watchDurationSec.sum()
    val decBpExpr = MonthlyDecisionRollupsTable.completionPercentBp.sum()
    val decRow = MonthlyDecisionRollupsTable.select(decCountExpr, decWatchedExpr, decBpExpr).single()
    val decMatches =
        (decRow[decCountExpr] ?: 0L) == historyCount &&
            (decRow[decWatchedExpr] ?: 0L) == historySumWatched &&
            (decRow[decBpExpr] ?: 0L) == state[StatsRollupStateTable.historySumCompletionBp]
    if (!decMatches) return false

    val dailyCountExpr = DailyPlaybackRollupsTable.playCount.sum()
    val dailyWatchedExpr = DailyPlaybackRollupsTable.watchDurationSec.sum()
    val dailyRow = DailyPlaybackRollupsTable.select(dailyCountExpr, dailyWatchedExpr).single()
    if ((dailyRow[dailyCountExpr] ?: 0L) != historyCount ||
        (dailyRow[dailyWatchedExpr] ?: 0L) != historySumWatched
    ) {
        return false
    }

    if (!areDailyDecisionRollupsInSync(historyCount, historySumWatched, state[StatsRollupStateTable.historySumCompletionBp])) {
        return false
    }

    if (!areHourlyAndStreamTechRollupsInSync(historyCount, historySumWatched)) {
        return false
    }

    if (!areDimensionRollupsInSync(historyCount, historySumWatched)) {
        return false
    }

    return areMediaRollupTablesInSync(historyCount)
}

internal fun areDailyDecisionRollupsInSync(
    historyCount: Long,
    historySumWatched: Long,
    historySumCompletionBp: Long,
): Boolean {
    val ddPlays = DailyDecisionRollupsTable.playCount.sum()
    val ddWatched = DailyDecisionRollupsTable.watchDurationSec.sum()
    val ddBp = DailyDecisionRollupsTable.completionPercentBp.sum()
    val ddExcluded = DailyDecisionRollupsTable.completionExcludedPlays.sum()
    val ddRow = DailyDecisionRollupsTable.select(ddPlays, ddWatched, ddBp, ddExcluded).single()
    val dimExcluded = MonthlyDimensionRollupsTable.playCount.sum()
    val expectedExcluded =
        MonthlyDimensionRollupsTable
            .select(dimExcluded)
            .where { MonthlyDimensionRollupsTable.dimensionType eq ROLLUP_DIM_COMPLETION_EXCLUDED }
            .single()[dimExcluded] ?: 0L
    return (ddRow[ddPlays] ?: 0L) == historyCount &&
        (ddRow[ddWatched] ?: 0L) == historySumWatched &&
        (ddRow[ddBp] ?: 0L) == historySumCompletionBp &&
        (ddRow[ddExcluded] ?: 0L) == expectedExcluded
}

private fun areHourlyAndStreamTechRollupsInSync(
    historyCount: Long,
    historySumWatched: Long,
): Boolean {
    val hrPlays = HourlyPlaybackRollupsTable.playCount.sum()
    val hrWatched = HourlyPlaybackRollupsTable.watchDurationSec.sum()
    val hrRow = HourlyPlaybackRollupsTable.select(hrPlays, hrWatched).single()
    if ((hrRow[hrPlays] ?: 0L) != historyCount || (hrRow[hrWatched] ?: 0L) != historySumWatched) {
        return false
    }

    val shrPlays = ServerHourlyPlaybackRollupsTable.playCount.sum()
    val shrWatched = ServerHourlyPlaybackRollupsTable.watchDurationSec.sum()
    val shrRow = ServerHourlyPlaybackRollupsTable.select(shrPlays, shrWatched).single()
    if ((shrRow[shrPlays] ?: 0L) != historyCount || (shrRow[shrWatched] ?: 0L) != historySumWatched) {
        return false
    }

    val techPlays = MonthlyStreamTechRollupsTable.playCount.sum()
    val techWatched = MonthlyStreamTechRollupsTable.watchDurationSec.sum()
    val techRow = MonthlyStreamTechRollupsTable.select(techPlays, techWatched).single()
    return (techRow[techPlays] ?: 0L) == historyCount &&
        (techRow[techWatched] ?: 0L) == historySumWatched
}

private fun areDimensionRollupsInSync(
    historyCount: Long,
    historySumWatched: Long,
): Boolean {
    val playsSum = MonthlyDimensionRollupsTable.playCount.sum()
    val watchedSum = MonthlyDimensionRollupsTable.watchDurationSec.sum()
    val totalsByType =
        MonthlyDimensionRollupsTable
            .select(MonthlyDimensionRollupsTable.dimensionType, playsSum, watchedSum)
            .groupBy(MonthlyDimensionRollupsTable.dimensionType)
            .associate { row ->
                row[MonthlyDimensionRollupsTable.dimensionType] to
                    ((row[playsSum] ?: 0L) to (row[watchedSum] ?: 0L))
            }
    if (historyCount == 0L) {
        return totalsByType.isEmpty()
    }
    val expected = historyCount to historySumWatched
    return totalsByType[ROLLUP_DIM_PLATFORM] == expected &&
        totalsByType[ROLLUP_DIM_CLIENT] == expected &&
        totalsByType[ROLLUP_DIM_PLAYER_PLATFORM] == expected
}

private data class ExpectedMediaRollupTotals(
    val playCount: Long,
    val watchDurationSec: Long,
    val completedPlays: Long,
)

private fun queryExpectedMediaRollupTotals(historyCount: Long): ExpectedMediaRollupTotals {
    if (historyCount == 0L) {
        return ExpectedMediaRollupTotals(playCount = 0L, watchDurationSec = 0L, completedPlays = 0L)
    }
    val tx = TransactionManager.current()
    val dialect = SqlDialectOps.forDatabase(tx.db)
    val bigintCast = dialect.bigintCastSuffix
    val watchedTrue = dialect.trueLiteral
    val sql =
        """
        SELECT COUNT(*)$bigintCast,
               COALESCE(
                   SUM(
                       CASE
                           WHEN LOWER(TRIM(m.media_type)) IN ('movie', 'episode') THEN ph.watched_duration_sec$bigintCast
                           WHEN ph.watched_duration_sec > 0 THEN ph.watched_duration_sec$bigintCast
                           ELSE 0$bigintCast
                       END
                   )$bigintCast,
                   0$bigintCast
               ),
               COALESCE(
                   SUM(
                       CASE
                           WHEN LOWER(TRIM(m.media_type)) IN ('movie', 'episode') AND ph.is_watched = $watchedTrue THEN 1$bigintCast
                           ELSE 0$bigintCast
                       END
                   )$bigintCast,
                   0$bigintCast
               )
        FROM playback_history ph
        JOIN history_media_dim m ON m.id = ph.media_dim_id
        WHERE LOWER(TRIM(m.media_type)) IN ('movie', 'episode', 'track')
           OR (
                LOWER(TRIM(m.media_type)) = 'live_tv'
                AND COALESCE(NULLIF(TRIM(m.grandparent_title), ''), TRIM(m.title)) <> ''
              )
        """.trimIndent()
    val jdbc = tx.connection.connection as Connection
    return jdbc.prepareStatement(sql).use { stmt ->
        stmt.executeQuery().use { rs ->
            if (!rs.next()) {
                ExpectedMediaRollupTotals(0L, 0L, 0L)
            } else {
                ExpectedMediaRollupTotals(
                    playCount = rs.getLong(1),
                    watchDurationSec = rs.getLong(2),
                    completedPlays = rs.getLong(3),
                )
            }
        }
    }
}

private fun areMediaRollupTablesInSync(historyCount: Long): Boolean {
    val expected = queryExpectedMediaRollupTotals(historyCount)

    val mmPlays = MonthlyMediaRollupsTable.playCount.sum()
    val mmWatched = MonthlyMediaRollupsTable.watchDurationSec.sum()
    val mmCompleted = MonthlyMediaRollupsTable.completedPlays.sum()
    val mmRatioBp = MonthlyMediaRollupsTable.watchRatioBp.sum()
    val mmRow = MonthlyMediaRollupsTable.select(mmPlays, mmWatched, mmCompleted, mmRatioBp).single()
    val mmPlayTotal = mmRow[mmPlays] ?: 0L
    val mmWatchedTotal = mmRow[mmWatched] ?: 0L
    val mmCompletedTotal = mmRow[mmCompleted] ?: 0L
    val mmRatioTotal = mmRow[mmRatioBp] ?: 0L

    val monthlyMatchesHistory =
        mmPlayTotal == expected.playCount &&
            mmWatchedTotal == expected.watchDurationSec &&
            mmCompletedTotal == expected.completedPlays
    if (!monthlyMatchesHistory) return false

    val smPlays = ServerMonthlyMediaRollupsTable.playCount.sum()
    val smWatched = ServerMonthlyMediaRollupsTable.watchDurationSec.sum()
    val smCompleted = ServerMonthlyMediaRollupsTable.completedPlays.sum()
    val smRatioBp = ServerMonthlyMediaRollupsTable.watchRatioBp.sum()
    val smRow = ServerMonthlyMediaRollupsTable.select(smPlays, smWatched, smCompleted, smRatioBp).single()
    val serverMonthlyMatches =
        (smRow[smPlays] ?: 0L) == mmPlayTotal &&
            (smRow[smWatched] ?: 0L) == mmWatchedTotal &&
            (smRow[smCompleted] ?: 0L) == mmCompletedTotal &&
            (smRow[smRatioBp] ?: 0L) == mmRatioTotal
    if (!serverMonthlyMatches) return false

    val ymPlays = YearlyMediaRollupsTable.playCount.sum()
    val ymWatched = YearlyMediaRollupsTable.watchDurationSec.sum()
    val ymCompleted = YearlyMediaRollupsTable.completedPlays.sum()
    val ymRatioBp = YearlyMediaRollupsTable.watchRatioBp.sum()
    val ymRow = YearlyMediaRollupsTable.select(ymPlays, ymWatched, ymCompleted, ymRatioBp).single()
    val yearlyMatches =
        (ymRow[ymPlays] ?: 0L) == mmPlayTotal &&
            (ymRow[ymWatched] ?: 0L) == mmWatchedTotal &&
            (ymRow[ymCompleted] ?: 0L) == mmCompletedTotal &&
            (ymRow[ymRatioBp] ?: 0L) == mmRatioTotal
    if (!yearlyMatches) return false

    return areDailyMediaRollupTablesInSync()
}

internal fun areDailyMediaRollupTablesInSync(): Boolean {
    val dailyMediaTypes = listOf("movie", "episode", "live_tv")
    val mmPlays = MonthlyMediaRollupsTable.playCount.sum()
    val mmWatched = MonthlyMediaRollupsTable.watchDurationSec.sum()
    val mmCompleted = MonthlyMediaRollupsTable.completedPlays.sum()
    val mmRatioBp = MonthlyMediaRollupsTable.watchRatioBp.sum()
    val expectedRow =
        MonthlyMediaRollupsTable
            .select(mmPlays, mmWatched, mmCompleted, mmRatioBp)
            .where { MonthlyMediaRollupsTable.mediaType inList dailyMediaTypes }
            .single()
    val expPlays = expectedRow[mmPlays] ?: 0L
    val expWatched = expectedRow[mmWatched] ?: 0L
    val expCompleted = expectedRow[mmCompleted] ?: 0L
    val expRatio = expectedRow[mmRatioBp] ?: 0L

    val dmPlays = DailyMediaRollupsTable.playCount.sum()
    val dmWatched = DailyMediaRollupsTable.watchDurationSec.sum()
    val dmCompleted = DailyMediaRollupsTable.completedPlays.sum()
    val dmRatioBp = DailyMediaRollupsTable.watchRatioBp.sum()
    val dmRow = DailyMediaRollupsTable.select(dmPlays, dmWatched, dmCompleted, dmRatioBp).single()
    val dailyMatches =
        (dmRow[dmPlays] ?: 0L) == expPlays &&
            (dmRow[dmWatched] ?: 0L) == expWatched &&
            (dmRow[dmCompleted] ?: 0L) == expCompleted &&
            (dmRow[dmRatioBp] ?: 0L) == expRatio
    if (!dailyMatches) {
        return false
    }

    val sdmPlays = ServerDailyMediaRollupsTable.playCount.sum()
    val sdmWatched = ServerDailyMediaRollupsTable.watchDurationSec.sum()
    val sdmCompleted = ServerDailyMediaRollupsTable.completedPlays.sum()
    val sdmRatioBp = ServerDailyMediaRollupsTable.watchRatioBp.sum()
    val sdmRow = ServerDailyMediaRollupsTable.select(sdmPlays, sdmWatched, sdmCompleted, sdmRatioBp).single()
    return (sdmRow[sdmPlays] ?: 0L) == expPlays &&
        (sdmRow[sdmWatched] ?: 0L) == expWatched &&
        (sdmRow[sdmCompleted] ?: 0L) == expCompleted &&
        (sdmRow[sdmRatioBp] ?: 0L) == expRatio
}

internal fun clearAllRollupTables() {
    DailyPlaybackRollupsTable.deleteAll()
    DailyDecisionRollupsTable.deleteAll()
    DailyMediaRollupsTable.deleteAll()
    ServerDailyMediaRollupsTable.deleteAll()
    HourlyPlaybackRollupsTable.deleteAll()
    ServerHourlyPlaybackRollupsTable.deleteAll()
    MonthlyStreamTechRollupsTable.deleteAll()
    MonthlyDecisionRollupsTable.deleteAll()
    MonthlyDimensionRollupsTable.deleteAll()
    MonthlyMediaRollupsTable.deleteAll()
    ServerMonthlyMediaRollupsTable.deleteAll()
    YearlyMediaRollupsTable.deleteAll()
}

fun reconcileStatsRollupsInTransaction(
    nowMs: Long,
    flushThreshold: Int = REBUILD_FLUSH_THRESHOLD,
): Boolean {
    acquireRollupRebuildExclusiveLock()
    if (isStatsRollupStateInSync()) {
        return false
    }

    clearAllRollupTables()

    val batch = StatsRollupDeltaBatch()
    var rebuiltCount = 0L
    var rebuiltMaxStopped: Long? = null
    var rebuiltSumWatched = 0L
    var rebuiltSumCompletionBp = 0L
    var hasFlushed = false

    val jdbc = TransactionManager.current().connection.connection as Connection
    val sql =
        """
        SELECT $ROLLUP_REBUILD_SELECT_COLUMNS
        FROM playback_history ph
        JOIN history_device_dim d ON d.id = ph.device_dim_id
        JOIN history_stream_profile_dim s ON s.id = ph.stream_profile_dim_id
        JOIN history_media_dim m ON m.id = ph.media_dim_id
        """.trimIndent()

    jdbc.prepareStatement(sql).use { stmt ->
        stmt.fetchSize = REBUILD_STREAM_FETCH_SIZE
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val watchedSec = rs.getInt(5)
                val completionPercent = rs.getDouble(6)
                val stoppedAtMs = rs.getLong(8)
                val mediaType = rs.getString(9)
                addRollupRebuildRow(batch = batch, rs = rs, colOffset = 0)
                rebuiltCount++
                val currentMax = rebuiltMaxStopped
                if (currentMax == null || stoppedAtMs > currentMax) {
                    rebuiltMaxStopped = stoppedAtMs
                }
                rebuiltSumWatched += watchedSec.toLong()
                rebuiltSumCompletionBp += effectiveCompletionPercentBp(mediaType, completionPercent)

                if (batch.entryCount >= flushThreshold) {
                    batch.applyToDatabase(insertOnly = !hasFlushed)
                    hasFlushed = true
                    batch.clear()
                }
            }
        }
    }

    if (batch.entryCount > 0) {
        batch.applyToDatabase(insertOnly = !hasFlushed)
        batch.clear()
    }

    StatsRollupStateTable.upsert(StatsRollupStateTable.id) {
        it[id] = STATS_ROLLUP_STATE_ID
        it[rollupVersion] = STATS_ROLLUP_VERSION
        it[historyRowCount] = rebuiltCount
        it[historyMaxStoppedAtMs] = rebuiltMaxStopped
        it[historySumWatchedSec] = rebuiltSumWatched
        it[historySumCompletionBp] = rebuiltSumCompletionBp
        it[reconciledAtMs] = nowMs
        it[rebuildTargetVersion] = null
        it[rebuildCursorStoppedAtMs] = null
        it[rebuildCursorId] = null
        it[rebuildProcessedRows] = 0L
        it[rebuildMaxStoppedAtMs] = null
        it[rebuildSumWatchedSec] = 0L
        it[rebuildSumCompletionBp] = 0L
        it[enrichmentVersion] = CURRENT_ENRICHMENT_VERSION
    }
    return true
}

internal const val ROLLUP_REBUILD_SELECT_COLUMNS: String =
    "ph.server_id, ph.user_id, ph.device_dim_id, ph.stream_profile_dim_id, " +
        "ph.watched_duration_sec, ph.completion_percent, ph.is_watched, ph.stopped_at_ms, " +
        "m.media_type, m.title, m.grandparent_title, m.year, m.library_section_key, " +
        "m.duration_ms, m.media_entity_id, " +
        "s.stream_decision, s.video_decision, s.audio_decision, s.hw_transcode, " +
        "d.player_platform, d.player_product, d.player_name"

internal fun addRollupRebuildRow(
    batch: StatsRollupDeltaBatch,
    rs: ResultSet,
    colOffset: Int,
) {
    batch.addRow(
        serverId = rs.getString(colOffset + 1),
        userId = rs.getString(colOffset + 2),
        deviceDimId = rs.getInt(colOffset + 3),
        streamProfileDimId = rs.getInt(colOffset + 4),
        watchedDurationSec = rs.getInt(colOffset + 5),
        completionPercent = rs.getDouble(colOffset + 6),
        isWatched = rs.getBoolean(colOffset + 7),
        stoppedAtMs = rs.getLong(colOffset + 8),
        mediaType = rs.getString(colOffset + 9),
        title = rs.getString(colOffset + 10),
        grandparentTitle = rs.getString(colOffset + 11),
        year = rs.getNullableInt(colOffset + 12),
        librarySectionKey = rs.getString(colOffset + 13),
        durationMs = rs.getLong(colOffset + 14),
        mediaEntityId = rs.getNullableLong(colOffset + 15),
        streamDecision = rs.getString(colOffset + 16),
        videoDecision = rs.getString(colOffset + 17),
        audioDecision = rs.getString(colOffset + 18),
        hwTranscode = rs.getBoolean(colOffset + 19),
        playerPlatform = rs.getString(colOffset + 20),
        playerProduct = rs.getString(colOffset + 21),
        playerName = rs.getString(colOffset + 22),
        sign = 1,
    )
}
