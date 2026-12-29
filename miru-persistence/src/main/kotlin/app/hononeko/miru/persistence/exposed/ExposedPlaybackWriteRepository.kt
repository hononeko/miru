package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.PlayRichness
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.DuplicateRemovalSpec
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryUpgrade
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.RollupReconcileSummary
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.buildFinalizedHistoryRecord
import app.hononeko.miru.persistence.model.mergeHistoryCandidate
import app.hononeko.miru.persistence.rollup.RollupHistoryEntry
import app.hononeko.miru.persistence.rollup.RollupMergeEntry
import app.hononeko.miru.persistence.rollup.RollupWriteState
import app.hononeko.miru.persistence.rollup.applyRollupBatchMerge
import app.hononeko.miru.persistence.rollup.applyRollupDeleteForRecords
import app.hononeko.miru.persistence.rollup.applyRollupInsertForRecords
import app.hononeko.miru.persistence.rollup.applyRollupMerge
import app.hononeko.miru.persistence.rollup.prepareRollupWriteInTransaction
import app.hononeko.miru.persistence.rollup.reconcileStatsRollupsChunked
import app.hononeko.miru.persistence.port.runAfterTransactionCommit
import app.hononeko.miru.persistence.table.ActiveSessionsTable
import app.hononeko.miru.persistence.table.HistoryMediaDimTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Statement
import java.sql.Types
import app.hononeko.miru.persistence.repository.PLAYBACK_MILLIS_PER_SECOND
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.canMergeFinalizedCandidate
import app.hononeko.miru.persistence.repository.effectiveMergeWindowSeconds
import app.hononeko.miru.persistence.repository.meetsMinPlayDuration

private const val IMPORT_KEY_QUERY_CHUNK_SIZE = 500

internal fun isSparseUpgradeRowUpdated(
    updateCount: Int,
    rowId: String,
): Boolean {
    check(updateCount != Statement.SUCCESS_NO_INFO) {
        "JDBC driver returned SUCCESS_NO_INFO for sparse upgrade batch row '$rowId'; refusing to risk double-applying rollup deltas"
    }
    return updateCount > 0
}

/**
 * Exposed implementation of [PlaybackWriteRepository] maintaining atomic write-through dimensions,
 * Canonical Media Graph links, and stats rollup deltas inside each write transaction.
 */
class ExposedPlaybackWriteRepository(
    private val database: Database,
    private val readDatabase: Database = database,
    private val dimensionStore: HistoryDimensionStore = HistoryDimensionStore(),
    private val checkpointWal: (suspend () -> Unit)? = null,
) : PlaybackWriteRepository {
    constructor(
        handle: DatabaseHandle,
        dimensionStore: HistoryDimensionStore = HistoryDimensionStore(),
    ) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
        dimensionStore = dimensionStore,
        checkpointWal = { handle.checkpointWalPassive() },
    )

    private suspend fun commitDimensionUpdates(updates: PendingDimensionCacheUpdates) {
        if (!updates.isEmpty) {
            runAfterTransactionCommit { dimensionStore.cacheCommitted(updates) }
        }
    }

    override suspend fun insert(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, PlaybackHistoryRecord> =
        database
            .exposedQuery("playback_history_insert") {
                val rollupState = prepareRollupWriteInTransaction()
                val resolved = dimensionStore.resolveForRecord(record)
                PlaybackHistoryTable.insert {
                    populateInsert(
                        stmt = it,
                        record = record,
                        deviceDimId = resolved.deviceDimId,
                        streamProfileDimId = resolved.streamProfileDimId,
                        mediaDimId = resolved.mediaDimId,
                    )
                }
                applyRollupInsertForRecords(
                    entries =
                        listOf(
                            RollupHistoryEntry(
                                record = record,
                                deviceDimId = resolved.deviceDimId,
                                streamProfileDimId = resolved.streamProfileDimId,
                                mediaEntityId = resolved.mediaEntityId,
                            ),
                        ),
                    writeState = rollupState,
                )
                record to resolved.pendingUpdates
            }.map { (inserted, pending) ->
                commitDimensionUpdates(pending)
                inserted
            }


    override suspend fun insertIfAbsentByImportKey(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean> =
        database
            .exposedQuery("playback_history_insert_if_absent") {
                val rollupState = prepareRollupWriteInTransaction()
                val resolved = dimensionStore.resolveForRecord(record)
                val inserted =
                    PlaybackHistoryTable
                        .insertIgnore {
                            populateInsert(
                                stmt = it,
                                record = record,
                                deviceDimId = resolved.deviceDimId,
                                streamProfileDimId = resolved.streamProfileDimId,
                                mediaDimId = resolved.mediaDimId,
                            )
                        }.insertedCount > 0
                if (inserted) {
                    applyRollupInsertForRecords(
                        entries =
                            listOf(
                                RollupHistoryEntry(
                                    record = record,
                                    deviceDimId = resolved.deviceDimId,
                                    streamProfileDimId = resolved.streamProfileDimId,
                                    mediaEntityId = resolved.mediaEntityId,
                                ),
                            ),
                        writeState = rollupState,
                    )
                }
                inserted to resolved.pendingUpdates
            }.map { (inserted, pending) ->
                commitDimensionUpdates(pending)
                inserted
            }

    override suspend fun insertBatchIfAbsentByImportKey(
        records: List<PlaybackHistoryRecord>,
    ): Either<MiruError.PersistenceError, Int> {
        if (records.isEmpty()) {
            return Either.Right(0)
        }
        return database.exposedQuery("playback_history_insert_batch_if_absent") {
            val rollupState = prepareRollupWriteInTransaction()
            val seenIds = HashSet<String>(records.size)
            val seenImportKeys = HashSet<String>(records.size)
            val seenLiveKeys = HashSet<LiveSessionCompositeKey>()
            val deduped = ArrayList<PlaybackHistoryRecord>(records.size)
            for (record in records) {
                val key = record.externalImportKey
                if (!seenIds.add(record.id)) continue
                if (key != null && !seenImportKeys.add(key)) continue
                val liveKey = record.liveSessionCompositeKey()
                if (liveKey != null && !seenLiveKeys.add(liveKey)) continue
                deduped += record
            }

            val existingImportKeys = HashSet<String>()
            val importKeys = deduped.mapNotNull { it.externalImportKey }
            for (chunk in importKeys.chunked(IMPORT_KEY_QUERY_CHUNK_SIZE)) {
                PlaybackHistoryTable
                    .select(PlaybackHistoryTable.externalImportKey)
                    .where { PlaybackHistoryTable.externalImportKey inList chunk }
                    .forEach { row ->
                        row[PlaybackHistoryTable.externalImportKey]?.let { existingImportKeys.add(it) }
                    }
            }

            val candidatesAfterKeyFilter =
                if (existingImportKeys.isEmpty()) {
                    deduped
                } else {
                    deduped.filter { record ->
                        val key = record.externalImportKey
                        key == null || key !in existingImportKeys
                    }
                }
            if (candidatesAfterKeyFilter.isEmpty()) {
                return@exposedQuery 0 to PendingDimensionCacheUpdates()
            }

            val existingIds = HashSet<String>()
            for (chunk in candidatesAfterKeyFilter.map { it.id }.chunked(IMPORT_KEY_QUERY_CHUNK_SIZE)) {
                PlaybackHistoryTable
                    .select(PlaybackHistoryTable.id)
                    .where { PlaybackHistoryTable.id inList chunk }
                    .forEach { row -> existingIds.add(row[PlaybackHistoryTable.id]) }
            }

            val candidatesAfterIdFilter =
                if (existingIds.isEmpty()) {
                    candidatesAfterKeyFilter
                } else {
                    candidatesAfterKeyFilter.filter { it.id !in existingIds }
                }
            if (candidatesAfterIdFilter.isEmpty()) {
                return@exposedQuery 0 to PendingDimensionCacheUpdates()
            }

            val existingLiveKeys = findExistingLiveSessionKeys(candidatesAfterIdFilter)
            val toInsert =
                if (existingLiveKeys.isEmpty()) {
                    candidatesAfterIdFilter
                } else {
                    candidatesAfterIdFilter.filter { record ->
                        val liveKey = record.liveSessionCompositeKey()
                        liveKey == null || liveKey !in existingLiveKeys
                    }
                }
            if (toInsert.isEmpty()) {
                return@exposedQuery 0 to PendingDimensionCacheUpdates()
            }

            val resolvedBatch = dimensionStore.resolveForRecords(toInsert)
            for (chunk in resolvedBatch.records.chunked(IMPORT_KEY_QUERY_CHUNK_SIZE)) {
                PlaybackHistoryTable.batchInsert(
                    data = chunk,
                    ignore = true,
                    shouldReturnGeneratedValues = false,
                ) { item ->
                    populateInsert(
                        stmt = this,
                        record = item.record,
                        deviceDimId = item.deviceDimId,
                        streamProfileDimId = item.streamProfileDimId,
                        mediaDimId = item.mediaDimId,
                    )
                }
            }
            val persistedIds = findExistingHistoryIds(resolvedBatch.records.map { it.record.id })
            val actuallyInserted = resolvedBatch.records.filter { it.record.id in persistedIds }
            applyRollupInsertForRecords(
                entries =
                    actuallyInserted.map { item ->
                        RollupHistoryEntry(
                            record = item.record,
                            deviceDimId = item.deviceDimId,
                            streamProfileDimId = item.streamProfileDimId,
                            mediaEntityId = item.mediaEntityId,
                        )
                    },
                writeState = rollupState,
            )
            actuallyInserted.size to resolvedBatch.pendingUpdates
        }.map { (insertedCount, pending) ->
            commitDimensionUpdates(pending)
            insertedCount
        }
    }

    override suspend fun findExistingImportKeys(keys: Set<String>): Either<MiruError.PersistenceError, Set<String>> {
        if (keys.isEmpty()) {
            return Either.Right(emptySet())
        }
        return readDatabase.exposedReadQuery("playback_history_find_existing_import_keys") {
            val existing = linkedSetOf<String>()
            for (chunk in keys.chunked(IMPORT_KEY_QUERY_CHUNK_SIZE)) {
                PlaybackHistoryTable
                    .select(PlaybackHistoryTable.externalImportKey)
                    .where { PlaybackHistoryTable.externalImportKey inList chunk }
                    .forEach { row ->
                        row[PlaybackHistoryTable.externalImportKey]?.let { existing.add(it) }
                    }
            }
            existing
        }
    }

    override suspend fun findExistingImportKeysForServer(
        serverId: String,
        keys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> {
        if (keys.isEmpty()) {
            return Either.Right(emptySet())
        }
        return readDatabase.exposedReadQuery("playback_history_find_existing_import_keys_for_server") {
            val existing = linkedSetOf<String>()
            for (chunk in keys.chunked(IMPORT_KEY_QUERY_CHUNK_SIZE)) {
                PlaybackHistoryTable
                    .select(PlaybackHistoryTable.externalImportKey)
                    .where {
                        (PlaybackHistoryTable.serverId eq serverId) and
                            (PlaybackHistoryTable.externalImportKey inList chunk)
                    }.forEach { row ->
                        row[PlaybackHistoryTable.externalImportKey]?.let { existing.add(it) }
                    }
            }
            existing
        }
    }

    override suspend fun hasAnyForServer(serverId: String): Either<MiruError.PersistenceError, Boolean> {
        val trimmedServerId = serverId.trim()
        if (trimmedServerId.isEmpty()) {
            return Either.Right(false)
        }
        return readDatabase.exposedReadQuery("playback_history_has_any_for_server") {
            PlaybackHistoryTable
                .select(PlaybackHistoryTable.id)
                .where { PlaybackHistoryTable.serverId eq trimmedServerId }
                .limit(1)
                .any()
        }
    }

    override suspend fun findLatestMergeCandidate(
        serverId: String,
        userId: String,
        ratingKey: String,
        minStoppedAtMs: Long,
        playerMachineId: String?,
    ): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> =
        readDatabase.exposedReadQuery("playback_history_find_merge_candidate") {
            val baseCondition =
                (PlaybackHistoryTable.serverId eq serverId) and
                    (PlaybackHistoryTable.userId eq userId) and
                    (PlaybackHistoryTable.ratingKey eq ratingKey) and
                    (PlaybackHistoryTable.stoppedAtMs greaterEq minStoppedAtMs)
            val condition =
                if (playerMachineId != null) {
                    val deviceIds = dimensionStore.findDeviceIdsByMachineId(playerMachineId)
                    if (deviceIds.isEmpty()) return@exposedReadQuery null
                    baseCondition and (PlaybackHistoryTable.deviceDimId inList deviceIds)
                } else {
                    baseCondition
                }
            playbackHistoryWithDimensions()
                .selectAll()
                .where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                .limit(1)
                .singleOrNull()
                ?.toPlaybackHistoryRecord()
        }

    override val claimsActiveSessionOnFinalize: Boolean
        get() = true

    override suspend fun finalizeActiveSession(
        request: SessionFinalizationRequest,
        historyIdGenerator: () -> String,
    ): Either<MiruError.PersistenceError, SessionFinalizationOutcome> =
        database.exposedQuery("active_session_finalize") {
            // Acquire the shared rollup rebuild advisory lock BEFORE deleting active_sessions so
            // ExposedMediaServerRepository.delete (which holds the exclusive lock) cannot interleave
            // with cascade DELETE active_sessions, eliminating PostgreSQL AB-BA deadlocks without
            // serializing concurrent normal playback writes.
            val rollupState = prepareRollupWriteInTransaction()
            val record = request.session
            val key = record.key
            val deleted =
                ActiveSessionsTable.deleteWhere {
                    (ActiveSessionsTable.serverId eq key.serverId) and
                        (ActiveSessionsTable.sessionKey eq key.sessionKey) and
                        (ActiveSessionsTable.ratingKey eq key.ratingKey)
                }
            if (deleted == 0) {
                return@exposedQuery SessionFinalizationOutcome.AlreadyFinalized to PendingDimensionCacheUpdates()
            }

            val mergeWindowSec = effectiveMergeWindowSeconds(request)
            if (mergeWindowSec > 0) {
                val minStoppedAtMs = record.startedAtMs - mergeWindowSec.toLong() * PLAYBACK_MILLIS_PER_SECOND
                val playerMachineId = record.player.playerMachineId
                val deviceIds = dimensionStore.findDeviceIdsByMachineId(playerMachineId)
                val playerCond: Op<Boolean>? =
                    if (deviceIds.isEmpty()) {
                        null
                    } else {
                        PlaybackHistoryTable.deviceDimId inList deviceIds
                    }
                val candidateRow =
                    playerCond?.let { cond ->
                        playbackHistoryWithDimensions()
                            .selectAll()
                            .where {
                                (PlaybackHistoryTable.serverId eq key.serverId) and
                                    (PlaybackHistoryTable.userId eq record.userId) and
                                    (PlaybackHistoryTable.ratingKey eq key.ratingKey) and
                                    (PlaybackHistoryTable.stoppedAtMs greaterEq minStoppedAtMs) and
                                    (PlaybackHistoryTable.stoppedAtMs lessEq record.startedAtMs) and
                                    cond
                            }.orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                            .limit(1)
                            .singleOrNull()
                    }
                if (candidateRow != null) {
                    val candidate = candidateRow.toPlaybackHistoryRecord()
                    if (canMergeFinalizedCandidate(candidate, request)) {
                        val previousDeviceDimId = candidateRow[PlaybackHistoryTable.deviceDimId]
                        val previousStreamProfileDimId = candidateRow[PlaybackHistoryTable.streamProfileDimId]
                        val candidateMediaEntityId = candidateRow[HistoryMediaDimTable.mediaEntityId]
                        val (merged, wasPreviouslyWatched) = mergeHistoryCandidate(candidate, request)
                        val resolved = dimensionStore.resolveForMerge(merged)
                        PlaybackHistoryTable.update({ PlaybackHistoryTable.id eq merged.id }) {
                            populateMergeUpdate(
                                stmt = it,
                                record = merged,
                                updateStartedAt = false,
                                deviceDimId = resolved.deviceDimId,
                                streamProfileDimId = resolved.streamProfileDimId,
                            )
                        }
                        applyRollupMerge(
                            previous = candidate,
                            previousDeviceDimId = previousDeviceDimId,
                            previousStreamProfileDimId = previousStreamProfileDimId,
                            merged = merged,
                            mergedDeviceDimId = resolved.deviceDimId,
                            mergedStreamProfileDimId = resolved.streamProfileDimId,
                            mediaEntityId = candidateMediaEntityId,
                            writeState = rollupState,
                        )
                        return@exposedQuery SessionFinalizationOutcome.Merged(merged, wasPreviouslyWatched) to resolved.pendingUpdates
                    }
                }
            }

            if (!meetsMinPlayDuration(request)) {
                return@exposedQuery SessionFinalizationOutcome.BelowMinDuration to PendingDimensionCacheUpdates()
            }

            val historyRecord = buildFinalizedHistoryRecord(request, historyIdGenerator())
            val resolved = dimensionStore.resolveForRecord(historyRecord)
            val insertedCount =
                PlaybackHistoryTable
                    .insertIgnore {
                        populateInsert(
                            stmt = it,
                            record = historyRecord,
                            deviceDimId = resolved.deviceDimId,
                            streamProfileDimId = resolved.streamProfileDimId,
                            mediaDimId = resolved.mediaDimId,
                        )
                    }.insertedCount
            if (insertedCount == 0) {
                SessionFinalizationOutcome.AlreadyFinalized to resolved.pendingUpdates
            } else {
                applyRollupInsertForRecords(
                    entries =
                        listOf(
                            RollupHistoryEntry(
                                record = historyRecord,
                                deviceDimId = resolved.deviceDimId,
                                streamProfileDimId = resolved.streamProfileDimId,
                                mediaEntityId = resolved.mediaEntityId,
                            ),
                        ),
                    writeState = rollupState,
                )
                SessionFinalizationOutcome.Inserted(historyRecord) to resolved.pendingUpdates
            }
        }.map { (outcome, pending) ->
            commitDimensionUpdates(pending)
            outcome
        }

    override suspend fun updateMergedSession(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean> =
        database
            .exposedQuery("playback_history_update_merged") {
                val rollupState = prepareRollupWriteInTransaction()
                val previousRow =
                    playbackHistoryWithDimensions()
                        .selectAll()
                        .where { PlaybackHistoryTable.id eq record.id }
                        .singleOrNull()
                        ?: return@exposedQuery false to PendingDimensionCacheUpdates()
                val previous = previousRow.toPlaybackHistoryRecord()
                val previousDeviceDimId = previousRow[PlaybackHistoryTable.deviceDimId]
                val previousStreamProfileDimId = previousRow[PlaybackHistoryTable.streamProfileDimId]
                val previousMediaEntityId = previousRow[HistoryMediaDimTable.mediaEntityId]
                val resolved = dimensionStore.resolveForMerge(record)
                val updated =
                    PlaybackHistoryTable.update({ PlaybackHistoryTable.id eq record.id }) {
                        populateMergeUpdate(
                            stmt = it,
                            record = record,
                            updateStartedAt = true,
                            deviceDimId = resolved.deviceDimId,
                            streamProfileDimId = resolved.streamProfileDimId,
                        )
                    } > 0
                if (updated) {
                    applyRollupMerge(
                        previous = previous,
                        previousDeviceDimId = previousDeviceDimId,
                        previousStreamProfileDimId = previousStreamProfileDimId,
                        merged = record,
                        mergedDeviceDimId = resolved.deviceDimId,
                        mergedStreamProfileDimId = resolved.streamProfileDimId,
                        mediaEntityId = previousMediaEntityId,
                        writeState = rollupState,
                    )
                }
                updated to resolved.pendingUpdates
            }.map { (updated, pending) ->
                commitDimensionUpdates(pending)
                updated
            }

    override suspend fun upgradeSparseBatch(
        upgrades: List<PlaybackHistoryUpgrade>,
    ): Either<MiruError.PersistenceError, Int> {
        if (upgrades.isEmpty()) return Either.Right(0)
        val dedupedByTarget = dedupeSparseUpgradeTargets(upgrades)
        if (dedupedByTarget.isEmpty()) return Either.Right(0)

        return database
            .exposedQuery("playback_history_upgrade_sparse_batch") {
                val rollupState = prepareRollupWriteInTransaction()
                val existingById = loadExistingHistoryRowsByIds(dedupedByTarget.map { it.targetId })
                if (existingById.isEmpty()) return@exposedQuery 0 to PendingDimensionCacheUpdates()

                val seenIncomingKeys = HashSet<String>(dedupedByTarget.size)
                val eligible =
                    dedupedByTarget.mapNotNull { spec ->
                        val existing = existingById[spec.targetId] ?: return@mapNotNull null
                        val incoming = spec.upgradedRecord
                        val rawIncomingKey = incoming.externalImportKey
                        if (rawIncomingKey != null && rawIncomingKey.isBlank()) {
                            return@mapNotNull null
                        }
                        val ok =
                            PlayRichness.canUpgrade(
                                existingServerId = existing.record.serverId,
                                existingUserId = existing.record.userId,
                                existingExternalImportKey = existing.record.externalImportKey,
                                incomingServerId = incoming.serverId,
                                incomingUserId = incoming.userId,
                                incomingExternalImportKey = rawIncomingKey,
                            )
                        if (!ok) return@mapNotNull null
                        if (rawIncomingKey != null && !seenIncomingKeys.add(rawIncomingKey)) {
                            return@mapNotNull null
                        }
                        existing to incoming
                    }
                if (eligible.isEmpty()) return@exposedQuery 0 to PendingDimensionCacheUpdates()

                val conflictingKeys = findConflictingImportKeys(eligible.mapNotNull { it.second.externalImportKey })
                val ready =
                    eligible.filter { (_, incoming) ->
                        val key = incoming.externalImportKey
                        key == null || key !in conflictingKeys
                    }
                if (ready.isEmpty()) return@exposedQuery 0 to PendingDimensionCacheUpdates()

                executeSparseUpgradeWrites(ready, rollupState)
            }.map { (upgradedCount, pending) ->
                commitDimensionUpdates(pending)
                upgradedCount
            }
    }

    override suspend fun deleteDuplicatesBatch(
        removals: List<DuplicateRemovalSpec>,
    ): Either<MiruError.PersistenceError, Int> {
        if (removals.isEmpty()) return Either.Right(0)
        val uniqueByLoser = LinkedHashMap<String, DuplicateRemovalSpec>(removals.size)
        for (spec in removals) {
            if (spec.loserId.isBlank() || spec.keeperId.isBlank() || spec.loserId == spec.keeperId) continue
            uniqueByLoser.putIfAbsent(spec.loserId, spec)
        }
        if (uniqueByLoser.isEmpty()) return Either.Right(0)

        val candidateLoserIds = uniqueByLoser.keys
        val nonOverlapping = uniqueByLoser.values.filter { it.keeperId !in candidateLoserIds }
        if (nonOverlapping.isEmpty()) return Either.Right(0)

        return database.exposedQuery("playback_history_delete_duplicates_batch") {
            val rollupState = prepareRollupWriteInTransaction()
            val keeperIds = nonOverlapping.mapTo(LinkedHashSet()) { it.keeperId }
            val existingKeeperIds = findExistingHistoryIds(keeperIds)
            val verifiedLoserIds =
                nonOverlapping
                    .filter { it.keeperId in existingKeeperIds }
                    .map { it.loserId }
            if (verifiedLoserIds.isEmpty()) return@exposedQuery 0

            val loadedLosers = loadExistingHistoryRowsByIds(verifiedLoserIds)
            if (loadedLosers.isEmpty()) return@exposedQuery 0

            val jdbc = TransactionManager.current().connection.connection as Connection
            val idsToDelete = loadedLosers.keys.toList()
            val actuallyDeletedIds = HashSet<String>(idsToDelete.size)
            for (chunk in idsToDelete.chunked(IMPORT_KEY_QUERY_CHUNK_SIZE)) {
                val placeholders = chunk.joinToString(",") { "?" }
                jdbc
                    .prepareStatement("DELETE FROM playback_history WHERE id IN ($placeholders) RETURNING id")
                    .use { stmt ->
                        chunk.forEachIndexed { idx, id -> stmt.setString(idx + 1, id) }
                        stmt.executeQuery().use { rs ->
                            while (rs.next()) {
                                actuallyDeletedIds += rs.getString(1)
                            }
                        }
                    }
            }
            if (actuallyDeletedIds.isEmpty()) return@exposedQuery 0
            applyRollupDeleteForRecords(
                entries =
                    actuallyDeletedIds.mapNotNull { id ->
                        loadedLosers[id]?.let { row ->
                            RollupHistoryEntry(
                                record = row.record,
                                deviceDimId = row.deviceDimId,
                                streamProfileDimId = row.streamProfileDimId,
                                mediaEntityId = row.mediaEntityId,
                            )
                        }
                    },
                writeState = rollupState,
            )
            actuallyDeletedIds.size
        }
    }

    private data class LiveSessionCompositeKey(
        val serverId: String,
        val liveSessionKey: String,
        val ratingKey: String,
        val startedAtMs: Long,
    )

    private fun PlaybackHistoryRecord.liveSessionCompositeKey(): LiveSessionCompositeKey? {
        val sessionKey = liveSessionKey ?: return null
        return LiveSessionCompositeKey(
            serverId = serverId,
            liveSessionKey = sessionKey,
            ratingKey = media.ratingKey,
            startedAtMs = startedAtMs,
        )
    }

    private fun findExistingLiveSessionKeys(
        records: List<PlaybackHistoryRecord>,
    ): Set<LiveSessionCompositeKey> {
        val candidateKeys = records.mapNotNull { it.liveSessionCompositeKey() }.toSet()
        if (candidateKeys.isEmpty()) return emptySet()
        val existing = HashSet<LiveSessionCompositeKey>()
        val byServer = candidateKeys.groupBy { it.serverId }
        for ((serverId, serverKeys) in byServer) {
            val sessionKeys = serverKeys.map { it.liveSessionKey }.distinct()
            for (chunk in sessionKeys.chunked(IMPORT_KEY_QUERY_CHUNK_SIZE)) {
                PlaybackHistoryTable
                    .innerJoin(HistoryMediaDimTable)
                    .select(
                        PlaybackHistoryTable.serverId,
                        PlaybackHistoryTable.liveSessionKey,
                        HistoryMediaDimTable.ratingKey,
                        PlaybackHistoryTable.startedAtMs,
                    ).where {
                        (PlaybackHistoryTable.serverId eq serverId) and
                            (PlaybackHistoryTable.liveSessionKey inList chunk)
                    }.forEach { row ->
                        val sessionKey = row[PlaybackHistoryTable.liveSessionKey] ?: return@forEach
                        val key =
                            LiveSessionCompositeKey(
                                serverId = row[PlaybackHistoryTable.serverId],
                                liveSessionKey = sessionKey,
                                ratingKey = row[HistoryMediaDimTable.ratingKey],
                                startedAtMs = row[PlaybackHistoryTable.startedAtMs],
                            )
                        if (key in candidateKeys) {
                            existing += key
                        }
                    }
            }
        }
        return existing
    }

    private data class LoadedHistoryRow(
        val record: PlaybackHistoryRecord,
        val deviceDimId: Int,
        val streamProfileDimId: Int,
        val mediaDimId: Long,
        val mediaEntityId: Long?,
    )

    private fun dedupeSparseUpgradeTargets(upgrades: List<PlaybackHistoryUpgrade>): List<PlaybackHistoryUpgrade> {
        val seenTargets = HashSet<String>(upgrades.size)
        val result = ArrayList<PlaybackHistoryUpgrade>(upgrades.size)
        for (spec in upgrades) {
            if (spec.targetId.isBlank() || !seenTargets.add(spec.targetId)) continue
            result += spec
        }
        return result
    }

    private fun loadExistingHistoryRowsByIds(ids: Collection<String>): Map<String, LoadedHistoryRow> {
        val loaded = LinkedHashMap<String, LoadedHistoryRow>(ids.size)
        for (chunk in ids.chunked(IMPORT_KEY_QUERY_CHUNK_SIZE)) {
            playbackHistoryWithDimensions()
                .selectAll()
                .where { PlaybackHistoryTable.id inList chunk }
                .forEach { row ->
                    val record = row.toPlaybackHistoryRecord()
                    loaded[record.id] =
                        LoadedHistoryRow(
                            record = record,
                            deviceDimId = row[PlaybackHistoryTable.deviceDimId],
                            streamProfileDimId = row[PlaybackHistoryTable.streamProfileDimId],
                            mediaDimId = row[PlaybackHistoryTable.mediaDimId],
                            mediaEntityId = row[HistoryMediaDimTable.mediaEntityId],
                        )
                }
        }
        return loaded
    }

    private fun findExistingHistoryIds(ids: Collection<String>): Set<String> {
        val existing = HashSet<String>(ids.size)
        for (chunk in ids.chunked(IMPORT_KEY_QUERY_CHUNK_SIZE)) {
            PlaybackHistoryTable
                .select(PlaybackHistoryTable.id)
                .where { PlaybackHistoryTable.id inList chunk }
                .forEach { row -> existing += row[PlaybackHistoryTable.id] }
        }
        return existing
    }

    private fun findConflictingImportKeys(keys: Collection<String>): Set<String> {
        if (keys.isEmpty()) return emptySet()
        val existing = HashSet<String>()
        for (chunk in keys.distinct().chunked(IMPORT_KEY_QUERY_CHUNK_SIZE)) {
            PlaybackHistoryTable
                .select(PlaybackHistoryTable.externalImportKey)
                .where { PlaybackHistoryTable.externalImportKey inList chunk }
                .forEach { row -> row[PlaybackHistoryTable.externalImportKey]?.let(existing::add) }
        }
        return existing
    }

    private data class PreparedSparseUpgrade(
        val existing: LoadedHistoryRow,
        val afterRecord: PlaybackHistoryRecord,
        val newDeviceDimId: Int,
        val newProfileDimId: Int,
        val newMediaDimId: Long,
        val newMediaEntityId: Long?,
    )

    private fun executeSparseUpgradeWrites(
        ready: List<Pair<LoadedHistoryRow, PlaybackHistoryRecord>>,
        writeState: RollupWriteState,
    ): Pair<Int, PendingDimensionCacheUpdates> {
        val mergedPlayers = ready.map { (existing, incoming) -> mergeSparseUpgradePlayer(existing.record.player, incoming.player) }
        val deviceKeys = mergedPlayers.map { HistoryDeviceDimKey.fromPlayer(it) }
        val profileKeys =
            ready.map { (existing, incoming) ->
                HistoryStreamProfileDimKey.fromRecord(
                    incoming.copy(media = incoming.media.copy(mediaType = existing.record.media.mediaType)),
                )
            }
        val (deviceIds, pendingDevices) = dimensionStore.resolveDeviceIds(deviceKeys)
        val (profileIds, pendingProfiles) = dimensionStore.resolveStreamProfileIds(profileKeys)

        val mediaUpgrades = LinkedHashMap<Int, Pair<HistoryMediaDimKey, MediaMetadataRecord>>()
        for ((idx, pair) in ready.withIndex()) {
            val (existing, incoming) = pair
            if (needsMediaDimUpgrade(existing.record.media, incoming.media, existing.mediaEntityId)) {
                val mergedMedia = mergeSparseUpgradeMedia(existing.record.media, incoming.media)
                mediaUpgrades[idx] = HistoryMediaDimKey.fromMedia(existing.record.serverId, mergedMedia) to mergedMedia
            }
        }
        val resolvedMediaByFp =
            if (mediaUpgrades.isNotEmpty()) {
                dimensionStore.resolveMediaIdsWithEntities(mediaUpgrades.values)
            } else {
                emptyMap()
            }

        val prepared = ArrayList<PreparedSparseUpgrade>(ready.size)
        for ((idx, pair) in ready.withIndex()) {
            val (existing, incoming) = pair
            val mergedPlayer = mergedPlayers[idx]
            val newDeviceDimId = deviceIds.getValue(deviceKeys[idx].fingerprint)
            val newProfileDimId = profileIds.getValue(profileKeys[idx].fingerprint)
            val upgradedMediaPair = mediaUpgrades[idx]
            val (newMediaDimId, newMediaEntityId, effectiveMedia) =
                if (upgradedMediaPair != null) {
                    val (dimId, entityId) = resolvedMediaByFp.getValue(upgradedMediaPair.first.fingerprint)
                    Triple(dimId, entityId ?: existing.mediaEntityId, upgradedMediaPair.second)
                } else {
                    Triple(existing.mediaDimId, existing.mediaEntityId, existing.record.media)
                }

            val afterRecord =
                existing.record.copy(
                    externalImportKey = incoming.externalImportKey,
                    media = effectiveMedia,
                    viewOffsetMs = incoming.viewOffsetMs,
                    watchedDurationSec = incoming.watchedDurationSec,
                    pausedDurationSec = incoming.pausedDurationSec,
                    completionPercent = incoming.completionPercent,
                    isWatched = incoming.isWatched,
                    streamTech = incoming.streamTech,
                    player = mergedPlayer,
                    startedAtMs = incoming.startedAtMs,
                    stoppedAtMs = incoming.stoppedAtMs,
                    primaryTranscodeCause = incoming.primaryTranscodeCause,
                    transcodeCauses = incoming.transcodeCauses,
                )
            prepared +=
                PreparedSparseUpgrade(
                    existing = existing,
                    afterRecord = afterRecord,
                    newDeviceDimId = newDeviceDimId,
                    newProfileDimId = newProfileDimId,
                    newMediaDimId = newMediaDimId,
                    newMediaEntityId = newMediaEntityId,
                )
        }
        // Deterministic ascending PK sort order prevents AB-BA row-lock deadlocks across concurrent writers.
        if (prepared.size > 1) {
            prepared.sortBy { it.existing.record.id }
        }
        val rollupMerges = runSparseUpgradeBatchSql(prepared)
        applyRollupBatchMerge(rollupMerges, writeState = writeState)
        return rollupMerges.size to PendingDimensionCacheUpdates(devices = pendingDevices, profiles = pendingProfiles)
    }

    private fun runSparseUpgradeBatchSql(prepared: List<PreparedSparseUpgrade>): List<RollupMergeEntry> {
        val tx = TransactionManager.current()
        val jdbc = tx.connection.connection as Connection
        val dialect = SqlDialectOps.forDatabase(tx.db)
        val updateSql =
            """
            UPDATE playback_history
            SET external_import_key = ?,
                view_offset_ms = ?,
                watched_duration_sec = ?,
                paused_duration_sec = ?,
                completion_percent = ?,
                is_watched = ?,
                bandwidth_kbps = ?,
                ip_address = ?,
                location = ?,
                device_dim_id = ?,
                stream_profile_dim_id = ?,
                media_dim_id = ?,
                rating_key = ?,
                started_at_ms = ?,
                stopped_at_ms = ?
            WHERE id = ? AND ${dialect.nullSafeEquals("external_import_key")}
            """.trimIndent()

        val rollupMerges = ArrayList<RollupMergeEntry>(prepared.size)
        jdbc.prepareStatement(updateSql).use { stmt ->
            for (chunk in prepared.chunked(IMPORT_KEY_QUERY_CHUNK_SIZE)) {
                for (item in chunk) {
                    bindSparseUpgradeUpdate(stmt, dialect, item)
                    stmt.addBatch()
                }
                val counts = stmt.executeBatch()
                for ((idx, item) in chunk.withIndex()) {
                    if (isSparseUpgradeRowUpdated(counts[idx], item.existing.record.id)) {
                        rollupMerges +=
                            RollupMergeEntry(
                                previous =
                                    RollupHistoryEntry(
                                        record = item.existing.record,
                                        deviceDimId = item.existing.deviceDimId,
                                        streamProfileDimId = item.existing.streamProfileDimId,
                                        mediaEntityId = item.existing.mediaEntityId,
                                    ),
                                after =
                                    RollupHistoryEntry(
                                        record = item.afterRecord,
                                        deviceDimId = item.newDeviceDimId,
                                        streamProfileDimId = item.newProfileDimId,
                                        mediaEntityId = item.newMediaEntityId,
                                    ),
                            )
                    }
                }
            }
        }
        return rollupMerges
    }

    private fun bindSparseUpgradeUpdate(
        stmt: PreparedStatement,
        dialect: SqlDialectOps,
        item: PreparedSparseUpgrade,
    ) {
        val after = item.afterRecord
        stmt.setNullableString(1, after.externalImportKey)
        stmt.setLong(2, after.viewOffsetMs)
        stmt.setInt(3, after.watchedDurationSec)
        stmt.setInt(4, after.pausedDurationSec)
        stmt.setDouble(5, after.completionPercent)
        dialect.bindBoolean(stmt, 6, after.isWatched)
        stmt.setNullableInt(7, after.streamTech.bandwidthKbps)
        stmt.setNullableString(8, after.player.ipAddress)
        stmt.setNullableString(9, after.player.location)
        stmt.setInt(10, item.newDeviceDimId)
        stmt.setInt(11, item.newProfileDimId)
        stmt.setLong(12, item.newMediaDimId)
        stmt.setString(13, after.media.ratingKey)
        stmt.setLong(14, after.startedAtMs)
        stmt.setLong(15, after.stoppedAtMs)
        stmt.setString(16, item.existing.record.id)
        stmt.setNullableString(17, item.existing.record.externalImportKey)
    }

    private fun needsMediaDimUpgrade(
        existing: MediaMetadataRecord,
        incoming: MediaMetadataRecord,
        existingMediaEntityId: Long?,
    ): Boolean =
        (existing.durationMs == 0L && incoming.durationMs > 0L) ||
            (existing.librarySectionKey.isNullOrBlank() && !incoming.librarySectionKey.isNullOrBlank()) ||
            (existing.parentTitle.isNullOrBlank() && !incoming.parentTitle.isNullOrBlank()) ||
            (existing.grandparentTitle.isNullOrBlank() && !incoming.grandparentTitle.isNullOrBlank()) ||
            (existing.parentIndex == null && incoming.parentIndex != null) ||
            (existing.mediaIndex == null && incoming.mediaIndex != null) ||
            (existing.year == null && incoming.year != null) ||
            (existing.thumbPath.isNullOrBlank() && !incoming.thumbPath.isNullOrBlank()) ||
            (
                existing.ratingKey.startsWith("plex-deleted:") &&
                    incoming.ratingKey.isNotBlank() &&
                    !incoming.ratingKey.startsWith("plex-deleted:")
            ) ||
            (
                existingMediaEntityId == null &&
                    (!incoming.providerGuid.isNullOrBlank() || !incoming.grandparentProviderGuid.isNullOrBlank())
            )

    private fun mergeSparseUpgradeMedia(
        existing: MediaMetadataRecord,
        incoming: MediaMetadataRecord,
    ): MediaMetadataRecord =
        existing.copy(
            ratingKey =
                if (
                    existing.ratingKey.startsWith("plex-deleted:") &&
                    incoming.ratingKey.isNotBlank() &&
                    !incoming.ratingKey.startsWith("plex-deleted:")
                ) {
                    incoming.ratingKey
                } else {
                    existing.ratingKey
                },
            parentTitle = existing.parentTitle?.takeIf { it.isNotBlank() } ?: incoming.parentTitle,
            grandparentTitle = existing.grandparentTitle?.takeIf { it.isNotBlank() } ?: incoming.grandparentTitle,
            parentIndex = existing.parentIndex ?: incoming.parentIndex,
            mediaIndex = existing.mediaIndex ?: incoming.mediaIndex,
            year = existing.year ?: incoming.year,
            thumbPath = existing.thumbPath?.takeIf { it.isNotBlank() } ?: incoming.thumbPath,
            librarySectionKey = existing.librarySectionKey?.takeIf { it.isNotBlank() } ?: incoming.librarySectionKey,
            durationMs = existing.durationMs.takeIf { it > 0L } ?: incoming.durationMs,
            providerGuid = existing.providerGuid ?: incoming.providerGuid,
            grandparentProviderGuid = existing.grandparentProviderGuid ?: incoming.grandparentProviderGuid,
        )

    private fun mergeSparseUpgradePlayer(
        existing: PlayerRecord,
        incoming: PlayerRecord,
    ): PlayerRecord =
        PlayerRecord(
            playerName = incoming.playerName?.takeIf { it.isNotBlank() } ?: existing.playerName,
            playerProduct = incoming.playerProduct?.takeIf { it.isNotBlank() } ?: existing.playerProduct,
            playerPlatform = incoming.playerPlatform?.takeIf { it.isNotBlank() } ?: existing.playerPlatform,
            playerMachineId = incoming.playerMachineId?.takeIf { it.isNotBlank() } ?: existing.playerMachineId,
            ipAddress = incoming.ipAddress?.takeIf { it.isNotBlank() } ?: existing.ipAddress,
            location = incoming.location?.takeIf { it.isNotBlank() } ?: existing.location,
        )


    override suspend fun reconcileStatsRollupsChunked(
        nowMs: Long,
        chunkSize: Int,
        interChunkDelayMs: Long,
    ): Either<MiruError.PersistenceError, RollupReconcileSummary> =
        reconcileStatsRollupsChunked(
            database = database,
            nowMs = nowMs,
            chunkSize = chunkSize,
            interChunkDelayMs = interChunkDelayMs,
            checkpointWal = checkpointWal,
        )


    private fun populateInsert(
        stmt: UpdateBuilder<*>,
        record: PlaybackHistoryRecord,
        deviceDimId: Int,
        streamProfileDimId: Int,
        mediaDimId: Long,
    ) {
        stmt[PlaybackHistoryTable.id] = record.id
        stmt[PlaybackHistoryTable.serverId] = record.serverId
        stmt[PlaybackHistoryTable.userId] = record.userId
        stmt[PlaybackHistoryTable.externalImportKey] = record.externalImportKey
        stmt[PlaybackHistoryTable.liveSessionKey] = record.liveSessionKey
        stmt[PlaybackHistoryTable.ratingKey] = record.media.ratingKey
        stmt[PlaybackHistoryTable.viewOffsetMs] = record.viewOffsetMs
        stmt[PlaybackHistoryTable.watchedDurationSec] = record.watchedDurationSec
        stmt[PlaybackHistoryTable.pausedDurationSec] = record.pausedDurationSec
        stmt[PlaybackHistoryTable.completionPercent] = record.completionPercent
        stmt[PlaybackHistoryTable.isWatched] = record.isWatched
        stmt[PlaybackHistoryTable.bandwidthKbps] = record.streamTech.bandwidthKbps
        stmt[PlaybackHistoryTable.ipAddress] = record.player.ipAddress
        stmt[PlaybackHistoryTable.location] = record.player.location
        stmt[PlaybackHistoryTable.deviceDimId] = deviceDimId
        stmt[PlaybackHistoryTable.streamProfileDimId] = streamProfileDimId
        stmt[PlaybackHistoryTable.mediaDimId] = mediaDimId
        stmt[PlaybackHistoryTable.startedAtMs] = record.startedAtMs
        stmt[PlaybackHistoryTable.stoppedAtMs] = record.stoppedAtMs
    }
}


private fun populateMergeUpdate(
    stmt: UpdateBuilder<*>,
    record: PlaybackHistoryRecord,
    updateStartedAt: Boolean,
    deviceDimId: Int,
    streamProfileDimId: Int,
) {
    stmt[PlaybackHistoryTable.viewOffsetMs] = record.viewOffsetMs
    stmt[PlaybackHistoryTable.watchedDurationSec] = record.watchedDurationSec
    stmt[PlaybackHistoryTable.pausedDurationSec] = record.pausedDurationSec
    stmt[PlaybackHistoryTable.completionPercent] = record.completionPercent
    stmt[PlaybackHistoryTable.isWatched] = record.isWatched
    stmt[PlaybackHistoryTable.bandwidthKbps] = record.streamTech.bandwidthKbps
    stmt[PlaybackHistoryTable.ipAddress] = record.player.ipAddress
    stmt[PlaybackHistoryTable.location] = record.player.location
    stmt[PlaybackHistoryTable.deviceDimId] = deviceDimId
    stmt[PlaybackHistoryTable.streamProfileDimId] = streamProfileDimId
    if (updateStartedAt) {
        stmt[PlaybackHistoryTable.startedAtMs] = record.startedAtMs
    }
    stmt[PlaybackHistoryTable.stoppedAtMs] = record.stoppedAtMs
}

private fun PreparedStatement.setNullableString(
    index: Int,
    value: String?,
) {
    if (value != null) setString(index, value) else setNull(index, Types.VARCHAR)
}

private fun PreparedStatement.setNullableInt(
    index: Int,
    value: Int?,
) {
    if (value != null) setInt(index, value) else setNull(index, Types.INTEGER)
}
