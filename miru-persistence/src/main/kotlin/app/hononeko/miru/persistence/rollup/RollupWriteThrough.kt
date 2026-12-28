package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.table.MonthlyDecisionRollupsTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.StatsRollupStateTable
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection

// Distinct from LEADER_ELECTION_LOCK_KEY ("MIRULEAD") and BRIN_TUNING_LOCK_KEY ("MIRUBRIN"):
// ASCII "MIRURLUP" = 0x4D495255524C5550L
internal const val ROLLUP_REBUILD_LOCK_KEY = 0x4D495255524C5550L

internal data class RollupHistoryEntry(
    val record: PlaybackHistoryRecord,
    val deviceDimId: Int,
    val streamProfileDimId: Int,
    val mediaEntityId: Long? = null,
)

internal data class RollupMergeEntry(
    val previous: RollupHistoryEntry,
    val after: RollupHistoryEntry,
)

internal data class RollupWriteState(
    val state: ResultRow?,
)

/**
 * Acquires the shared transaction-scoped advisory lock on PostgreSQL so normal playback writes
 * run concurrently with each other while staying mutually excluded from chunked rebuilds and
 * cascading server deletes. No-op on SQLite.
 */
internal fun acquireRollupWriteSharedLock() {
    val tx = TransactionManager.current()
    val conn = tx.connection.connection as Connection
    SqlDialectOps.forDatabase(tx.db).acquireAdvisoryXactLockShared(conn, ROLLUP_REBUILD_LOCK_KEY)
}

/**
 * Acquires the exclusive transaction-scoped advisory lock on PostgreSQL for chunked rebuilds,
 * full reconciles, and cascading server deletes. No-op on SQLite.
 */
internal fun acquireRollupRebuildExclusiveLock() {
    val tx = TransactionManager.current()
    val conn = tx.connection.connection as Connection
    SqlDialectOps.forDatabase(tx.db).acquireAdvisoryXactLock(conn, ROLLUP_REBUILD_LOCK_KEY)
}

private fun loadStatsRollupStateNoLock(): ResultRow? =
    StatsRollupStateTable
        .selectAll()
        .where { StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }
        .singleOrNull()

/**
 * Loads the singleton `stats_rollup_state` row with a PostgreSQL `FOR UPDATE` row lock
 * (no-op on SQLite). Used by rebuild/delete exclusive paths, active-rebuild writes, and
 * tail-of-TX delete/merge max-timestamp recomputation.
 */
internal fun loadStatsRollupStateForUpdate(): ResultRow? {
    val base =
        StatsRollupStateTable
            .selectAll()
            .where { StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }
    return SqlDialectOps
        .forDatabase(TransactionManager.current().db)
        .applyForUpdate(base)
        .singleOrNull()
}

/**
 * Prepares a normal playback write transaction on PostgreSQL without taking an upfront global
 * `FOR UPDATE` lock on `stats_rollup_state`:
 * 1. Acquires `pg_advisory_xact_lock_shared(ROLLUP_REBUILD_LOCK_KEY)` so no rebuild chunk or
 *    server delete can start or toggle `rebuild_target_version` during this transaction.
 * 2. Reads `stats_rollup_state` without `FOR UPDATE`.
 * 3. Falls back to upfront `FOR UPDATE` ONLY if `rebuild_target_version IS NOT NULL`.
 */
internal fun prepareRollupWriteInTransaction(): RollupWriteState {
    acquireRollupWriteSharedLock()
    val state = loadStatsRollupStateNoLock()
    val effective =
        if (state != null && state[StatsRollupStateTable.rebuildTargetVersion] != null) {
            loadStatsRollupStateForUpdate()
        } else {
            state
        }
    return RollupWriteState(effective)
}

internal fun applyRollupInsertForRecords(
    entries: List<RollupHistoryEntry>,
    writeState: RollupWriteState? = null,
) {
    if (entries.isEmpty()) return
    val currentState = (writeState ?: prepareRollupWriteInTransaction()).state
    val rebuildInProgress = currentState?.get(StatsRollupStateTable.rebuildTargetVersion) != null
    val effectiveEntries =
        if (rebuildInProgress) {
            val cursorStoppedAtMs = currentState[StatsRollupStateTable.rebuildCursorStoppedAtMs]
            val cursorId = currentState[StatsRollupStateTable.rebuildCursorId]
            if (cursorStoppedAtMs == null || cursorId == null) {
                return
            }
            entries.filter { isCoveredByRebuildCursor(it.record.stoppedAtMs, it.record.id, cursorStoppedAtMs, cursorId) }
        } else {
            entries
        }
    if (effectiveEntries.isEmpty()) return

    val batch = StatsRollupDeltaBatch()
    var maxStoppedAtMs = Long.MIN_VALUE
    var sumWatchedSec = 0L
    var sumCompletionBp = 0L
    for (entry in effectiveEntries) {
        val record = entry.record
        batch.addRecord(
            record = record,
            sign = 1,
            deviceDimId = entry.deviceDimId,
            streamProfileDimId = entry.streamProfileDimId,
            mediaEntityId = entry.mediaEntityId,
        )
        if (record.stoppedAtMs > maxStoppedAtMs) maxStoppedAtMs = record.stoppedAtMs
        sumWatchedSec += record.watchedDurationSec.toLong()
        sumCompletionBp += effectiveCompletionPercentBp(record.media.mediaType, record.completionPercent)
    }
    batch.applyToDatabase()
    if (rebuildInProgress) {
        updateRebuildStateOnInsert(
            current = currentState,
            insertedCount = effectiveEntries.size.toLong(),
            batchMaxStoppedAtMs = maxStoppedAtMs,
            deltaWatchedSec = sumWatchedSec,
            deltaCompletionBp = sumCompletionBp,
        )
    } else if (currentState != null) {
        updateRollupStateOnInsertAtomic(
            insertedCount = effectiveEntries.size.toLong(),
            batchMaxStoppedAtMs = maxStoppedAtMs,
            deltaWatchedSec = sumWatchedSec,
            deltaCompletionBp = sumCompletionBp,
        )
    }
}

@Suppress("LongParameterList")
internal fun applyRollupMerge(
    previous: PlaybackHistoryRecord,
    previousDeviceDimId: Int,
    previousStreamProfileDimId: Int,
    merged: PlaybackHistoryRecord,
    mergedDeviceDimId: Int,
    mergedStreamProfileDimId: Int,
    mediaEntityId: Long? = null,
    writeState: RollupWriteState? = null,
) {
    val after = mergedRollupAfterRecord(previous, merged)
    val currentState = (writeState ?: prepareRollupWriteInTransaction()).state
    if (currentState?.get(StatsRollupStateTable.rebuildTargetVersion) != null) {
        applyRollupMergeDuringRebuild(
            currentState = currentState,
            previous = previous,
            previousDeviceDimId = previousDeviceDimId,
            previousStreamProfileDimId = previousStreamProfileDimId,
            after = after,
            mergedDeviceDimId = mergedDeviceDimId,
            mergedStreamProfileDimId = mergedStreamProfileDimId,
            mediaEntityId = mediaEntityId,
        )
        return
    }
    val batch = StatsRollupDeltaBatch()
    batch.addRecord(
        record = previous,
        sign = -1,
        deviceDimId = previousDeviceDimId,
        streamProfileDimId = previousStreamProfileDimId,
        mediaEntityId = mediaEntityId,
    )
    batch.addRecord(
        record = after,
        sign = 1,
        deviceDimId = mergedDeviceDimId,
        streamProfileDimId = mergedStreamProfileDimId,
        mediaEntityId = mediaEntityId,
    )
    batch.applyToDatabase()
    if (currentState != null) {
        // Tail-of-TX FOR UPDATE before checking currentMax or calling queryGlobalMaxStoppedAtMs()
        // preserves exact history_max_stopped_at_ms parity under PostgreSQL READ COMMITTED.
        val lockedState = loadStatsRollupStateForUpdate() ?: return
        updateRollupStateOnMerge(current = lockedState, previous = previous, after = after)
    }
}

@Suppress("LongParameterList")
private fun applyRollupMergeDuringRebuild(
    currentState: ResultRow,
    previous: PlaybackHistoryRecord,
    previousDeviceDimId: Int,
    previousStreamProfileDimId: Int,
    after: PlaybackHistoryRecord,
    mergedDeviceDimId: Int,
    mergedStreamProfileDimId: Int,
    mediaEntityId: Long? = null,
) {
    val cursorStoppedAtMs = currentState[StatsRollupStateTable.rebuildCursorStoppedAtMs] ?: return
    val cursorId = currentState[StatsRollupStateTable.rebuildCursorId] ?: return
    val prevCovered = isCoveredByRebuildCursor(previous.stoppedAtMs, previous.id, cursorStoppedAtMs, cursorId)
    val afterCovered = isCoveredByRebuildCursor(after.stoppedAtMs, after.id, cursorStoppedAtMs, cursorId)
    if (!prevCovered && !afterCovered) return

    val batch = StatsRollupDeltaBatch()
    var deltaRows = 0L
    var deltaWatched = 0L
    var deltaBp = 0L
    if (prevCovered) {
        batch.addRecord(
            record = previous,
            sign = -1,
            deviceDimId = previousDeviceDimId,
            streamProfileDimId = previousStreamProfileDimId,
            mediaEntityId = mediaEntityId,
        )
        deltaRows -= 1L
        deltaWatched -= previous.watchedDurationSec.toLong()
        deltaBp -= effectiveCompletionPercentBp(previous.media.mediaType, previous.completionPercent)
    }
    if (afterCovered) {
        batch.addRecord(
            record = after,
            sign = 1,
            deviceDimId = mergedDeviceDimId,
            streamProfileDimId = mergedStreamProfileDimId,
            mediaEntityId = mediaEntityId,
        )
        deltaRows += 1L
        deltaWatched += after.watchedDurationSec.toLong()
        deltaBp += effectiveCompletionPercentBp(after.media.mediaType, after.completionPercent)
    }
    batch.applyToDatabase()

    val newProcessed = (currentState[StatsRollupStateTable.rebuildProcessedRows] + deltaRows).coerceAtLeast(0L)
    val currentMax = currentState[StatsRollupStateTable.rebuildMaxStoppedAtMs]
    val newMax =
        when {
            newProcessed == 0L -> null
            afterCovered && (currentMax == null || after.stoppedAtMs >= currentMax) -> after.stoppedAtMs
            prevCovered && previous.stoppedAtMs == currentMax && (!afterCovered || after.stoppedAtMs < previous.stoppedAtMs) ->
                queryMaxStoppedAtMsCoveredByCursor(cursorStoppedAtMs, cursorId)
            else -> currentMax
        }
    StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
        it[rebuildProcessedRows] = newProcessed
        it[rebuildMaxStoppedAtMs] = newMax
        it[rebuildSumWatchedSec] = (currentState[StatsRollupStateTable.rebuildSumWatchedSec] + deltaWatched).coerceAtLeast(0L)
        it[rebuildSumCompletionBp] = (currentState[StatsRollupStateTable.rebuildSumCompletionBp] + deltaBp).coerceAtLeast(0L)
    }
}

internal fun applyRollupBatchMerge(
    entries: List<RollupMergeEntry>,
    writeState: RollupWriteState? = null,
) {
    if (entries.isEmpty()) return
    val currentState = (writeState ?: prepareRollupWriteInTransaction()).state
    if (currentState?.get(StatsRollupStateTable.rebuildTargetVersion) != null) {
        applyRollupBatchMergeDuringRebuild(currentState = currentState, entries = entries)
        return
    }
    val batch = StatsRollupDeltaBatch()
    var deltaWatched = 0L
    var deltaBp = 0L
    var maxAfterStopped = Long.MIN_VALUE
    var maxReducedPrevStopped: Long? = null

    for (entry in entries) {
        val prev = entry.previous
        val after = entry.after
        batch.addRecord(
            record = prev.record,
            sign = -1,
            deviceDimId = prev.deviceDimId,
            streamProfileDimId = prev.streamProfileDimId,
            mediaEntityId = prev.mediaEntityId,
        )
        batch.addRecord(
            record = after.record,
            sign = 1,
            deviceDimId = after.deviceDimId,
            streamProfileDimId = after.streamProfileDimId,
            mediaEntityId = after.mediaEntityId,
        )
        deltaWatched += after.record.watchedDurationSec.toLong() - prev.record.watchedDurationSec.toLong()
        deltaBp +=
            effectiveCompletionPercentBp(after.record.media.mediaType, after.record.completionPercent) -
                effectiveCompletionPercentBp(prev.record.media.mediaType, prev.record.completionPercent)
        if (after.record.stoppedAtMs > maxAfterStopped) {
            maxAfterStopped = after.record.stoppedAtMs
        }
        if (after.record.stoppedAtMs < prev.record.stoppedAtMs) {
            val prevMax = maxReducedPrevStopped
            if (prevMax == null || prev.record.stoppedAtMs > prevMax) {
                maxReducedPrevStopped = prev.record.stoppedAtMs
            }
        }
    }
    batch.applyToDatabase()

    if (currentState != null) {
        // Tail-of-TX FOR UPDATE before checking currentMax or calling queryGlobalMaxStoppedAtMs()
        // preserves exact history_max_stopped_at_ms parity under PostgreSQL READ COMMITTED.
        val lockedState = loadStatsRollupStateForUpdate() ?: return
        val currentMax = lockedState[StatsRollupStateTable.historyMaxStoppedAtMs]
        val lostCurrentMax =
            maxReducedPrevStopped != null &&
                currentMax != null &&
                maxReducedPrevStopped >= currentMax &&
                maxAfterStopped < maxReducedPrevStopped
        val newMax =
            when {
                currentMax == null -> maxAfterStopped
                lostCurrentMax -> queryGlobalMaxStoppedAtMs()
                maxAfterStopped >= currentMax -> maxAfterStopped
                else -> currentMax
            }
        StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
            it[historyMaxStoppedAtMs] = newMax
            it[historySumWatchedSec] = (lockedState[StatsRollupStateTable.historySumWatchedSec] + deltaWatched).coerceAtLeast(0L)
            it[historySumCompletionBp] = (lockedState[StatsRollupStateTable.historySumCompletionBp] + deltaBp).coerceAtLeast(0L)
        }
    }
}

private fun applyRollupBatchMergeDuringRebuild(
    currentState: ResultRow,
    entries: List<RollupMergeEntry>,
) {
    val cursorStoppedAtMs = currentState[StatsRollupStateTable.rebuildCursorStoppedAtMs] ?: return
    val cursorId = currentState[StatsRollupStateTable.rebuildCursorId] ?: return
    val currentMax = currentState[StatsRollupStateTable.rebuildMaxStoppedAtMs]
    val batch = StatsRollupDeltaBatch()
    var deltaRows = 0L
    var deltaWatched = 0L
    var deltaBp = 0L
    var maxAfterCovered: Long? = null
    var needsMaxRecompute = false

    for (entry in entries) {
        val prev = entry.previous
        val after = entry.after
        val prevCovered = isCoveredByRebuildCursor(prev.record.stoppedAtMs, prev.record.id, cursorStoppedAtMs, cursorId)
        val afterCovered = isCoveredByRebuildCursor(after.record.stoppedAtMs, after.record.id, cursorStoppedAtMs, cursorId)
        if (!prevCovered && !afterCovered) continue

        if (prevCovered) {
            batch.addRecord(
                record = prev.record,
                sign = -1,
                deviceDimId = prev.deviceDimId,
                streamProfileDimId = prev.streamProfileDimId,
                mediaEntityId = prev.mediaEntityId,
            )
            deltaRows -= 1L
            deltaWatched -= prev.record.watchedDurationSec.toLong()
            deltaBp -= effectiveCompletionPercentBp(prev.record.media.mediaType, prev.record.completionPercent)
        }
        if (afterCovered) {
            batch.addRecord(
                record = after.record,
                sign = 1,
                deviceDimId = after.deviceDimId,
                streamProfileDimId = after.streamProfileDimId,
                mediaEntityId = after.mediaEntityId,
            )
            deltaRows += 1L
            deltaWatched += after.record.watchedDurationSec.toLong()
            deltaBp += effectiveCompletionPercentBp(after.record.media.mediaType, after.record.completionPercent)
            if (maxAfterCovered == null || after.record.stoppedAtMs > maxAfterCovered) {
                maxAfterCovered = after.record.stoppedAtMs
            }
        }
        val lostCurrentMax =
            prevCovered && currentMax != null && prev.record.stoppedAtMs == currentMax
        val droppedBelowCurrentMax =
            !afterCovered || (currentMax != null && after.record.stoppedAtMs < currentMax)
        if (lostCurrentMax && droppedBelowCurrentMax) {
            needsMaxRecompute = true
        }
    }
    val hasAnyDelta = deltaRows != 0L || deltaWatched != 0L || deltaBp != 0L
    if (batch.entryCount == 0 && !hasAnyDelta) return

    batch.applyToDatabase()
    val newProcessed = (currentState[StatsRollupStateTable.rebuildProcessedRows] + deltaRows).coerceAtLeast(0L)
    val newMax =
        when {
            newProcessed == 0L -> null
            maxAfterCovered != null && (currentMax == null || maxAfterCovered >= currentMax) -> maxAfterCovered
            needsMaxRecompute -> queryMaxStoppedAtMsCoveredByCursor(cursorStoppedAtMs, cursorId)
            else -> currentMax
        }
    StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
        it[rebuildProcessedRows] = newProcessed
        it[rebuildMaxStoppedAtMs] = newMax
        it[rebuildSumWatchedSec] = (currentState[StatsRollupStateTable.rebuildSumWatchedSec] + deltaWatched).coerceAtLeast(0L)
        it[rebuildSumCompletionBp] = (currentState[StatsRollupStateTable.rebuildSumCompletionBp] + deltaBp).coerceAtLeast(0L)
    }
}

internal fun applyRollupDeleteForRecords(
    entries: List<RollupHistoryEntry>,
    writeState: RollupWriteState? = null,
) {
    if (entries.isEmpty()) return
    val currentState = (writeState ?: prepareRollupWriteInTransaction()).state
    val rebuildInProgress = currentState?.get(StatsRollupStateTable.rebuildTargetVersion) != null
    val cursorStoppedAtMs = if (rebuildInProgress) currentState[StatsRollupStateTable.rebuildCursorStoppedAtMs] else null
    val cursorId = if (rebuildInProgress) currentState[StatsRollupStateTable.rebuildCursorId] else null
    val effectiveEntries =
        if (rebuildInProgress) {
            if (cursorStoppedAtMs == null || cursorId == null) return
            entries.filter { isCoveredByRebuildCursor(it.record.stoppedAtMs, it.record.id, cursorStoppedAtMs, cursorId) }
        } else {
            entries
        }
    if (effectiveEntries.isEmpty()) return

    val batch = StatsRollupDeltaBatch()
    var sumWatchedSec = 0L
    var sumCompletionBp = 0L
    var deletedMaxStoppedAtMs = Long.MIN_VALUE

    for (entry in effectiveEntries) {
        val record = entry.record
        batch.addRecord(
            record = record,
            sign = -1,
            deviceDimId = entry.deviceDimId,
            streamProfileDimId = entry.streamProfileDimId,
            mediaEntityId = entry.mediaEntityId,
        )
        sumWatchedSec += record.watchedDurationSec.toLong()
        sumCompletionBp += effectiveCompletionPercentBp(record.media.mediaType, record.completionPercent)
        if (record.stoppedAtMs > deletedMaxStoppedAtMs) {
            deletedMaxStoppedAtMs = record.stoppedAtMs
        }
    }
    batch.applyToDatabase()

    if (rebuildInProgress && cursorStoppedAtMs != null && cursorId != null) {
        val currentMax = currentState[StatsRollupStateTable.rebuildMaxStoppedAtMs]
        val newProcessed = (currentState[StatsRollupStateTable.rebuildProcessedRows] - effectiveEntries.size.toLong()).coerceAtLeast(0L)
        val newMax =
            when {
                newProcessed == 0L -> null
                currentMax == null || deletedMaxStoppedAtMs >= currentMax ->
                    queryMaxStoppedAtMsCoveredByCursor(cursorStoppedAtMs, cursorId)
                else -> currentMax
            }
        StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
            it[rebuildProcessedRows] = newProcessed
            it[rebuildMaxStoppedAtMs] = newMax
            it[rebuildSumWatchedSec] = (currentState[StatsRollupStateTable.rebuildSumWatchedSec] - sumWatchedSec).coerceAtLeast(0L)
            it[rebuildSumCompletionBp] = (currentState[StatsRollupStateTable.rebuildSumCompletionBp] - sumCompletionBp).coerceAtLeast(0L)
        }
    } else if (currentState != null) {
        // Tail-of-TX FOR UPDATE before checking deletedMax >= currentMax or calling queryGlobalMaxStoppedAtMs()
        // prevents PostgreSQL READ COMMITTED deletes from overwriting a concurrently inserted newer max.
        val lockedState = loadStatsRollupStateForUpdate() ?: return
        val currentMax = lockedState[StatsRollupStateTable.historyMaxStoppedAtMs]
        val newCount = (lockedState[StatsRollupStateTable.historyRowCount] - effectiveEntries.size.toLong()).coerceAtLeast(0L)
        val newMax =
            when {
                newCount == 0L -> null
                currentMax == null || deletedMaxStoppedAtMs >= currentMax -> queryGlobalMaxStoppedAtMs()
                else -> currentMax
            }
        StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
            it[historyRowCount] = newCount
            it[historyMaxStoppedAtMs] = newMax
            it[historySumWatchedSec] = (lockedState[StatsRollupStateTable.historySumWatchedSec] - sumWatchedSec).coerceAtLeast(0L)
            it[historySumCompletionBp] = (lockedState[StatsRollupStateTable.historySumCompletionBp] - sumCompletionBp).coerceAtLeast(0L)
        }
    }
}

private fun queryGlobalMaxStoppedAtMs(): Long? {
    val maxExpr = PlaybackHistoryTable.stoppedAtMs.max()
    return PlaybackHistoryTable.select(maxExpr).singleOrNull()?.get(maxExpr)
}

private fun queryMaxStoppedAtMsCoveredByCursor(
    cursorStoppedAtMs: Long,
    cursorId: String,
): Long? {
    val maxExpr = PlaybackHistoryTable.stoppedAtMs.max()
    return PlaybackHistoryTable
        .select(maxExpr)
        .where {
            (PlaybackHistoryTable.stoppedAtMs greater cursorStoppedAtMs) or
                ((PlaybackHistoryTable.stoppedAtMs eq cursorStoppedAtMs) and (PlaybackHistoryTable.id lessEq cursorId))
        }.singleOrNull()
        ?.get(maxExpr)
}

internal data class ServerRollupTotals(
    val playCount: Long,
    val watchDurationSec: Long,
    val completionPercentBp: Long,
)

internal fun snapshotServerRollupTotalsBeforeDelete(serverId: String): ServerRollupTotals? {
    acquireRollupRebuildExclusiveLock()
    val stateExists = loadStatsRollupStateForUpdate() != null
    if (!stateExists) return null
    val playSum = MonthlyDecisionRollupsTable.playCount.sum()
    val watchSum = MonthlyDecisionRollupsTable.watchDurationSec.sum()
    val bpSum = MonthlyDecisionRollupsTable.completionPercentBp.sum()
    val row =
        MonthlyDecisionRollupsTable
            .select(playSum, watchSum, bpSum)
            .where { MonthlyDecisionRollupsTable.serverId eq serverId }
            .singleOrNull()
    return ServerRollupTotals(
        playCount = row?.get(playSum) ?: 0L,
        watchDurationSec = row?.get(watchSum) ?: 0L,
        completionPercentBp = row?.get(bpSum) ?: 0L,
    )
}

internal fun applyRollupStateAfterServerDelete(deletedTotals: ServerRollupTotals?) {
    if (deletedTotals == null) return
    val current = loadStatsRollupStateForUpdate() ?: return
    if (current[StatsRollupStateTable.rebuildTargetVersion] != null) {
        // Server cascade deleted rows while a chunked rebuild was in progress; invalidate checkpoint
        // so the reconciler restarts cleanly from a consistent snapshot.
        StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
            it[rebuildTargetVersion] = null
            it[rebuildCursorStoppedAtMs] = null
            it[rebuildCursorId] = null
            it[rebuildProcessedRows] = 0L
            it[rebuildMaxStoppedAtMs] = null
            it[rebuildSumWatchedSec] = 0L
            it[rebuildSumCompletionBp] = 0L
        }
        return
    }
    val newCount = (current[StatsRollupStateTable.historyRowCount] - deletedTotals.playCount).coerceAtLeast(0L)
    val newWatched = (current[StatsRollupStateTable.historySumWatchedSec] - deletedTotals.watchDurationSec).coerceAtLeast(0L)
    val newCompletionBp = (current[StatsRollupStateTable.historySumCompletionBp] - deletedTotals.completionPercentBp).coerceAtLeast(0L)
    val newMaxStopped =
        if (newCount == 0L) {
            null
        } else {
            val maxExpr = PlaybackHistoryTable.stoppedAtMs.max()
            PlaybackHistoryTable.select(maxExpr).singleOrNull()?.get(maxExpr)
        }
    StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
        it[historyRowCount] = newCount
        it[historyMaxStoppedAtMs] = newMaxStopped
        it[historySumWatchedSec] = newWatched
        it[historySumCompletionBp] = newCompletionBp
    }
}

private fun updateRebuildStateOnInsert(
    current: ResultRow,
    insertedCount: Long,
    batchMaxStoppedAtMs: Long,
    deltaWatchedSec: Long,
    deltaCompletionBp: Long,
) {
    val currentMax = current[StatsRollupStateTable.rebuildMaxStoppedAtMs]
    val newMax = if (currentMax == null || batchMaxStoppedAtMs > currentMax) batchMaxStoppedAtMs else currentMax
    StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
        it[rebuildProcessedRows] = current[StatsRollupStateTable.rebuildProcessedRows] + insertedCount
        it[rebuildMaxStoppedAtMs] = newMax
        it[rebuildSumWatchedSec] = current[StatsRollupStateTable.rebuildSumWatchedSec] + deltaWatchedSec
        it[rebuildSumCompletionBp] = current[StatsRollupStateTable.rebuildSumCompletionBp] + deltaCompletionBp
    }
}

private fun updateRollupStateOnInsertAtomic(
    insertedCount: Long,
    batchMaxStoppedAtMs: Long,
    deltaWatchedSec: Long,
    deltaCompletionBp: Long,
) {
    val jdbc = TransactionManager.current().connection.connection as Connection
    val sql =
        """
        UPDATE stats_rollup_state
        SET history_row_count = history_row_count + ?,
            history_max_stopped_at_ms = CASE
                WHEN history_max_stopped_at_ms IS NULL OR ? > history_max_stopped_at_ms THEN ?
                ELSE history_max_stopped_at_ms
            END,
            history_sum_watched_sec = history_sum_watched_sec + ?,
            history_sum_completion_bp = history_sum_completion_bp + ?
        WHERE id = ? AND rebuild_target_version IS NULL
        """.trimIndent()
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.setLong(1, insertedCount)
        stmt.setLong(2, batchMaxStoppedAtMs)
        stmt.setLong(3, batchMaxStoppedAtMs)
        stmt.setLong(4, deltaWatchedSec)
        stmt.setLong(5, deltaCompletionBp)
        stmt.setInt(6, STATS_ROLLUP_STATE_ID)
        stmt.executeUpdate()
    }
}

private fun updateRollupStateOnMerge(
    current: ResultRow,
    previous: PlaybackHistoryRecord,
    after: PlaybackHistoryRecord,
) {
    val deltaWatched = after.watchedDurationSec.toLong() - previous.watchedDurationSec.toLong()
    val deltaCompletionBp =
        effectiveCompletionPercentBp(after.media.mediaType, after.completionPercent) -
            effectiveCompletionPercentBp(previous.media.mediaType, previous.completionPercent)
    val currentMax = current[StatsRollupStateTable.historyMaxStoppedAtMs]
    val newMax =
        when {
            currentMax == null -> after.stoppedAtMs
            after.stoppedAtMs >= previous.stoppedAtMs ->
                if (after.stoppedAtMs >= currentMax) after.stoppedAtMs else currentMax
            previous.stoppedAtMs >= currentMax -> queryGlobalMaxStoppedAtMs()
            else -> currentMax
        }
    StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
        it[historyMaxStoppedAtMs] = newMax
        it[historySumWatchedSec] = (current[StatsRollupStateTable.historySumWatchedSec] + deltaWatched).coerceAtLeast(0L)
        it[historySumCompletionBp] = (current[StatsRollupStateTable.historySumCompletionBp] + deltaCompletionBp).coerceAtLeast(0L)
    }
}
