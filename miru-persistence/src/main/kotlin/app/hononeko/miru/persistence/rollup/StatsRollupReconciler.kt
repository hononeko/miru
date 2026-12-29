package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.persistence.model.DEFAULT_ROLLUP_REBUILD_CHUNK_ROWS
import app.hononeko.miru.persistence.model.RollupReconcileSummary
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseTelemetryRegistry
import app.hononeko.miru.persistence.SqliteWriteGateRegistry
import app.hononeko.miru.persistence.jdbcConnection
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import app.hononeko.miru.persistence.model.PlaybackWriteEnricher
import app.hononeko.miru.persistence.table.MonthlyDecisionRollupsTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.StatsRollupStateTable
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.delay
import kotlinx.coroutines.yield
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert

const val CURRENT_ENRICHMENT_VERSION = PlaybackWriteEnricher.CURRENT_ENRICHMENT_VERSION
internal const val DEFAULT_REBUILD_CHUNK_ROWS = DEFAULT_ROLLUP_REBUILD_CHUNK_ROWS
private const val WAL_CHECKPOINT_INTERVAL_CHUNKS = 10
private const val MAX_REBUILD_ATTEMPTS = 2

sealed interface RebuildStartAction {
    data class AlreadyInSync(
        val enrichmentUpdated: Boolean,
    ) : RebuildStartAction

    data object StartedFresh : RebuildStartAction

    data object Resumed : RebuildStartAction
}

sealed interface RebuildChunkOutcome {
    data class MoreChunks(
        val rowsProcessed: Long,
    ) : RebuildChunkOutcome

    data class Completed(
        val rowsProcessed: Long,
        val totalRows: Long,
    ) : RebuildChunkOutcome

    data object Interrupted : RebuildChunkOutcome

    data object NeedsRestart : RebuildChunkOutcome
}

/**
 * Returns `true` when `(stoppedAtMs, id)` falls at or before `(cursorStoppedAtMs, cursorId)` in
 * the DESC keyset scan order `(stopped_at_ms DESC, id ASC)` — i.e. the chunked rebuild has already
 * passed that row's position.
 */
internal fun isCoveredByRebuildCursor(
    stoppedAtMs: Long,
    id: String,
    cursorStoppedAtMs: Long,
    cursorId: String,
): Boolean =
    stoppedAtMs > cursorStoppedAtMs ||
        (stoppedAtMs == cursorStoppedAtMs && id <= cursorId)

suspend fun reconcileStatsRollupsChunked(
    database: Database,
    nowMs: Long = System.currentTimeMillis(),
    chunkSize: Int = DEFAULT_REBUILD_CHUNK_ROWS,
    interChunkDelayMs: Long = 0L,
    checkpointWal: (suspend () -> Unit)? = null,
): Either<MiruError.PersistenceError, RollupReconcileSummary> {
    val startNanos = System.nanoTime()
    val telemetry = DatabaseTelemetryRegistry.forDatabase(database)
    val outcome: Either<MiruError.PersistenceError, RollupReconcileSummary> =
        withBackgroundWritePriority {
            either {
                val safeChunkSize = chunkSize.coerceAtLeast(1)
                var attempt = 0
                while (attempt < MAX_REBUILD_ATTEMPTS) {
                    attempt++
                    val startAction =
                        database
                            .exposedQuery("playback_history_reconcile_begin") {
                                beginOrResumeRollupRebuildInTransaction(nowMs)
                            }.bind()
                    when (startAction) {
                        is RebuildStartAction.AlreadyInSync -> {
                            telemetry?.recordRollupDriftPending(false)
                            return@either RollupReconcileSummary(
                                rebuilt = false,
                                enrichmentUpdated = startAction.enrichmentUpdated,
                            )
                        }
                        RebuildStartAction.StartedFresh,
                        RebuildStartAction.Resumed,
                        -> {
                            telemetry?.recordRollupDriftPending(true)
                            val chunkSummary =
                                runRebuildChunks(
                                    database = database,
                                    nowMs = nowMs,
                                    chunkSize = safeChunkSize,
                                    interChunkDelayMs = interChunkDelayMs,
                                    resumed = startAction == RebuildStartAction.Resumed,
                                    checkpointWal = checkpointWal,
                                ).bind()
                            if (chunkSummary != null) {
                                telemetry?.recordRollupDriftPending(false)
                                return@either chunkSummary
                            }
                        }
                    }
                }
                // Final deterministic fallback if concurrent mutations interrupted chunked retries
                val rebuilt =
                    database
                        .exposedQuery("playback_history_reconcile_fallback") {
                            reconcileStatsRollupsInTransaction(nowMs)
                        }.bind()
                checkpointWal?.invoke()
                telemetry?.recordRollupDriftPending(false)
                RollupReconcileSummary(rebuilt = rebuilt)
            }
        }
    val elapsedNanos = (System.nanoTime() - startNanos).coerceAtLeast(0L)
    outcome.fold(
        ifLeft = {
            telemetry?.recordRollupDriftPending(true)
            telemetry?.recordRollupMaintenance(elapsedNanos, rebuilt = false)
            Unit
        },
        ifRight = { summary ->
            telemetry?.recordRollupMaintenance(elapsedNanos, rebuilt = summary.rebuilt)
            Unit
        },
    )
    return outcome
}

private suspend fun runRebuildChunks(
    database: Database,
    nowMs: Long,
    chunkSize: Int,
    interChunkDelayMs: Long,
    resumed: Boolean,
    checkpointWal: (suspend () -> Unit)?,
): Either<MiruError.PersistenceError, RollupReconcileSummary?> =
    either {
        var chunksProcessed = 0
        var rowsProcessed = 0L
        while (true) {
            val chunkOutcome =
                database
                    .exposedQuery("playback_history_reconcile_chunk") {
                        processRollupRebuildChunkInTransaction(chunkSize = chunkSize, nowMs = nowMs)
                    }.bind()
            when (chunkOutcome) {
                is RebuildChunkOutcome.MoreChunks -> {
                    chunksProcessed++
                    rowsProcessed += chunkOutcome.rowsProcessed
                    if (chunksProcessed % WAL_CHECKPOINT_INTERVAL_CHUNKS == 0) {
                        checkpointWal?.invoke()
                    }
                    SqliteWriteGateRegistry.forDatabase(database)?.yieldIfHighPriorityWaiting()
                    if (interChunkDelayMs > 0L) {
                        delay(interChunkDelayMs)
                    } else {
                        yield()
                    }
                }
                is RebuildChunkOutcome.Completed -> {
                    chunksProcessed++
                    rowsProcessed += chunkOutcome.rowsProcessed
                    checkpointWal?.invoke()
                    return@either RollupReconcileSummary(
                        rebuilt = true,
                        resumed = resumed,
                        chunksProcessed = chunksProcessed,
                        rowsProcessed = chunkOutcome.totalRows,
                    )
                }
                RebuildChunkOutcome.Interrupted,
                RebuildChunkOutcome.NeedsRestart,
                -> return@either null
            }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

fun beginOrResumeRollupRebuildInTransaction(nowMs: Long): RebuildStartAction {
    acquireRollupRebuildExclusiveLock()
    val existingState = loadStatsRollupStateForUpdate()
    if (isStatsRollupStateInSync()) {
        val state = checkNotNull(existingState)
        val needsEnrichmentBump = state[StatsRollupStateTable.enrichmentVersion] < CURRENT_ENRICHMENT_VERSION
        if (needsEnrichmentBump) {
            StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
                it[enrichmentVersion] = CURRENT_ENRICHMENT_VERSION
                it[reconciledAtMs] = nowMs
            }
        }
        return RebuildStartAction.AlreadyInSync(enrichmentUpdated = needsEnrichmentBump)
    }

    if (existingState != null && canResumeRollupRebuild(existingState)) {
        return RebuildStartAction.Resumed
    }

    clearAllRollupTables()
    StatsRollupStateTable.upsert(StatsRollupStateTable.id) {
        it[id] = STATS_ROLLUP_STATE_ID
        it[rollupVersion] = 0
        it[historyRowCount] = 0L
        it[historyMaxStoppedAtMs] = null
        it[historySumWatchedSec] = 0L
        it[historySumCompletionBp] = 0L
        it[reconciledAtMs] = nowMs
        it[rebuildTargetVersion] = STATS_ROLLUP_VERSION
        it[rebuildCursorStoppedAtMs] = null
        it[rebuildCursorId] = null
        it[rebuildProcessedRows] = 0L
        it[rebuildMaxStoppedAtMs] = null
        it[rebuildSumWatchedSec] = 0L
        it[rebuildSumCompletionBp] = 0L
        it[enrichmentVersion] = CURRENT_ENRICHMENT_VERSION
    }
    return RebuildStartAction.StartedFresh
}

private fun canResumeRollupRebuild(state: ResultRow): Boolean {
    if (state[StatsRollupStateTable.rebuildTargetVersion] != STATS_ROLLUP_VERSION) return false
    if (state[StatsRollupStateTable.rebuildCursorStoppedAtMs] == null) return false
    if (state[StatsRollupStateTable.rebuildCursorId] == null) return false

    val latestStoppedAtMs =
        PlaybackHistoryTable
            .select(PlaybackHistoryTable.stoppedAtMs)
            .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
            .limit(1)
            .singleOrNull()
            ?.get(PlaybackHistoryTable.stoppedAtMs)
    if (latestStoppedAtMs != state[StatsRollupStateTable.rebuildMaxStoppedAtMs]) return false

    val processedRows = state[StatsRollupStateTable.rebuildProcessedRows]
    val sumWatchedSec = state[StatsRollupStateTable.rebuildSumWatchedSec]
    val sumCompletionBp = state[StatsRollupStateTable.rebuildSumCompletionBp]

    val decPlays = MonthlyDecisionRollupsTable.playCount.sum()
    val decWatched = MonthlyDecisionRollupsTable.watchDurationSec.sum()
    val decBp = MonthlyDecisionRollupsTable.completionPercentBp.sum()
    val decRow = MonthlyDecisionRollupsTable.select(decPlays, decWatched, decBp).single()
    val monthlyMatches =
        (decRow[decPlays] ?: 0L) == processedRows &&
            (decRow[decWatched] ?: 0L) == sumWatchedSec &&
            (decRow[decBp] ?: 0L) == sumCompletionBp
    if (!monthlyMatches) return false
    if (!areDailyDecisionRollupsInSync(processedRows, sumWatchedSec, sumCompletionBp)) return false
    return areDailyMediaRollupTablesInSync()
}

private data class RollupChunkMetrics(
    val rowCount: Long,
    val maxStoppedAtMs: Long?,
    val sumWatchedSec: Long,
    val sumCompletionBp: Long,
    val lastStoppedAtMs: Long?,
    val lastId: String?,
)

fun processRollupRebuildChunkInTransaction(
    chunkSize: Int,
    nowMs: Long,
): RebuildChunkOutcome {
    acquireRollupRebuildExclusiveLock()
    val state = loadStatsRollupStateForUpdate() ?: return RebuildChunkOutcome.Interrupted
    if (state[StatsRollupStateTable.rebuildTargetVersion] != STATS_ROLLUP_VERSION) {
        return RebuildChunkOutcome.Interrupted
    }

    val cursorStoppedAtMs = state[StatsRollupStateTable.rebuildCursorStoppedAtMs]
    val cursorId = state[StatsRollupStateTable.rebuildCursorId]
    val isFirstChunk = cursorStoppedAtMs == null || cursorId == null
    val batch = StatsRollupDeltaBatch()
    val metrics =
        accumulateRollupRebuildChunk(
            batch = batch,
            cursorStoppedAtMs = cursorStoppedAtMs,
            cursorId = cursorId,
            chunkSize = chunkSize,
        )
    if (batch.entryCount > 0) {
        batch.applyToDatabase(insertOnly = isFirstChunk)
        batch.clear()
    }

    val newProcessed = state[StatsRollupStateTable.rebuildProcessedRows] + metrics.rowCount
    val newMaxStopped = maxNullableLong(state[StatsRollupStateTable.rebuildMaxStoppedAtMs], metrics.maxStoppedAtMs)
    val newSumWatched = state[StatsRollupStateTable.rebuildSumWatchedSec] + metrics.sumWatchedSec
    val newSumCompletionBp = state[StatsRollupStateTable.rebuildSumCompletionBp] + metrics.sumCompletionBp

    if (metrics.rowCount < chunkSize.toLong()) {
        return finalizeRollupRebuildInTransaction(
            nowMs = nowMs,
            chunkRows = metrics.rowCount,
            totalRows = newProcessed,
            maxStoppedAtMs = newMaxStopped,
            sumWatchedSec = newSumWatched,
            sumCompletionBp = newSumCompletionBp,
        )
    }

    StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
        it[rebuildCursorStoppedAtMs] = metrics.lastStoppedAtMs
        it[rebuildCursorId] = metrics.lastId
        it[rebuildProcessedRows] = newProcessed
        it[rebuildMaxStoppedAtMs] = newMaxStopped
        it[rebuildSumWatchedSec] = newSumWatched
        it[rebuildSumCompletionBp] = newSumCompletionBp
    }
    return RebuildChunkOutcome.MoreChunks(rowsProcessed = metrics.rowCount)
}

private fun accumulateRollupRebuildChunk(
    batch: StatsRollupDeltaBatch,
    cursorStoppedAtMs: Long?,
    cursorId: String?,
    chunkSize: Int,
): RollupChunkMetrics {
    val jdbc = TransactionManager.current().jdbcConnection()
    val hasCursor = cursorStoppedAtMs != null && cursorId != null
    val whereSql =
        if (hasCursor) {
            "WHERE ph.stopped_at_ms <= ? AND (ph.stopped_at_ms < ? OR ph.id > ?)"
        } else {
            ""
        }
    val sql =
        """
        SELECT ph.id,
               $ROLLUP_REBUILD_SELECT_COLUMNS
        FROM playback_history ph
        JOIN history_device_dim d ON d.id = ph.device_dim_id
        JOIN history_stream_profile_dim s ON s.id = ph.stream_profile_dim_id
        JOIN history_media_dim m ON m.id = ph.media_dim_id
        $whereSql
        ORDER BY ph.stopped_at_ms DESC, ph.id ASC
        LIMIT ?
        """.trimIndent()

    var chunkRows = 0L
    var chunkMaxStopped: Long? = null
    var chunkSumWatched = 0L
    var chunkSumCompletionBp = 0L
    var lastStoppedAtMs: Long? = null
    var lastId: String? = null
    jdbc.prepareStatement(sql).use { stmt ->
        var idx = 1
        if (hasCursor) {
            stmt.setLong(idx++, cursorStoppedAtMs)
            stmt.setLong(idx++, cursorStoppedAtMs)
            stmt.setString(idx++, cursorId)
        }
        stmt.setInt(idx, chunkSize)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val id = rs.getString(1)
                val watchedSec = rs.getInt(6)
                val completionPercent = rs.getDouble(7)
                val stoppedAtMs = rs.getLong(9)
                val mediaType = rs.getString(10)
                addRollupRebuildRow(batch = batch, rs = rs, colOffset = 1)
                chunkRows++
                chunkMaxStopped = maxNullableLong(chunkMaxStopped, stoppedAtMs)
                chunkSumWatched += watchedSec.toLong()
                chunkSumCompletionBp += effectiveCompletionPercentBp(mediaType, completionPercent)
                lastStoppedAtMs = stoppedAtMs
                lastId = id
            }
        }
    }
    return RollupChunkMetrics(
        rowCount = chunkRows,
        maxStoppedAtMs = chunkMaxStopped,
        sumWatchedSec = chunkSumWatched,
        sumCompletionBp = chunkSumCompletionBp,
        lastStoppedAtMs = lastStoppedAtMs,
        lastId = lastId,
    )
}

private fun finalizeRollupRebuildInTransaction(
    nowMs: Long,
    chunkRows: Long,
    totalRows: Long,
    maxStoppedAtMs: Long?,
    sumWatchedSec: Long,
    sumCompletionBp: Long,
): RebuildChunkOutcome {
    StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
        it[rollupVersion] = STATS_ROLLUP_VERSION
        it[historyRowCount] = totalRows
        it[historyMaxStoppedAtMs] = maxStoppedAtMs
        it[historySumWatchedSec] = sumWatchedSec
        it[historySumCompletionBp] = sumCompletionBp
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
    return if (isStatsRollupStateInSync()) {
        RebuildChunkOutcome.Completed(rowsProcessed = chunkRows, totalRows = totalRows)
    } else {
        RebuildChunkOutcome.NeedsRestart
    }
}

private fun maxNullableLong(
    a: Long?,
    b: Long?,
): Long? =
    when {
        a == null -> b
        b == null -> a
        b > a -> b
        else -> a
    }
