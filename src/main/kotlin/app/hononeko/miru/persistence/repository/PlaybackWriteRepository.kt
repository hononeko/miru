package app.hononeko.miru.persistence.repository

import app.hononeko.miru.analytics.rollup.RollupReconcileSummary
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.buildFinalizedHistoryRecord
import app.hononeko.miru.persistence.model.mergeHistoryCandidate
import app.hononeko.miru.persistence.rollup.DEFAULT_REBUILD_CHUNK_ROWS
import app.hononeko.miru.persistence.rollup.RollupHistoryEntry
import app.hononeko.miru.persistence.rollup.applyRollupInsertForRecords
import app.hononeko.miru.persistence.rollup.applyRollupMerge
import app.hononeko.miru.persistence.rollup.reconcileStatsRollupsChunked
import app.hononeko.miru.persistence.runAfterTransactionCommit
import app.hononeko.miru.persistence.table.ActiveSessionsTable
import app.hononeko.miru.persistence.table.HistoryMediaDimTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import arrow.core.Either
import arrow.core.raise.either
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
import org.jetbrains.exposed.v1.jdbc.update
import java.util.UUID

private const val IMPORT_KEY_QUERY_CHUNK_SIZE = 500
private const val MILLIS_PER_SECOND = 1_000L
private const val TRACK_MIN_PLAY_DURATION_SECONDS = 30
private const val TRACK_COMPLETED_MIN_DURATION_SECONDS = 10

private fun canMergeFinalizedCandidate(
    candidate: PlaybackHistoryRecord,
    request: SessionFinalizationRequest,
): Boolean {
    val isTrack = request.session.media.mediaType.equals("track", ignoreCase = true)
    // Repeating a finished music track back-to-back is a new play, not a paused-session resume.
    return !(isTrack && candidate.isWatched)
}

private fun meetsMinPlayDuration(request: SessionFinalizationRequest): Boolean {
    val minSec = request.minPlayDurationSeconds
    if (request.watchedDurationSec >= minSec) return true
    if (!request.session.media.mediaType.equals("track", ignoreCase = true)) return false
    val trackMinSec = minOf(minSec, TRACK_MIN_PLAY_DURATION_SECONDS)
    if (request.watchedDurationSec >= trackMinSec) return true
    val completedTrackMinSec = minOf(minSec, TRACK_COMPLETED_MIN_DURATION_SECONDS)
    return request.isWatched && request.watchedDurationSec >= completedTrackMinSec
}


/**
 * Slim CQRS write/command port for live session finalization, bulk historical imports, and
 * write-through stats rollup reconciliation.
 */
interface PlaybackWriteRepository {
    suspend fun insert(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, PlaybackHistoryRecord>

    suspend fun insertIfAbsentByImportKey(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean>

    suspend fun insertBatchIfAbsentByImportKey(records: List<PlaybackHistoryRecord>): Either<MiruError.PersistenceError, Int>

    suspend fun findExistingImportKeys(keys: Set<String>): Either<MiruError.PersistenceError, Set<String>>

    suspend fun findExistingImportKeysForServer(
        serverId: String,
        keys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> = findExistingImportKeys(keys)


    suspend fun findLatestMergeCandidate(
        serverId: String,
        userId: String,
        ratingKey: String,
        minStoppedAtMs: Long,
        playerMachineId: String? = null,
    ): Either<MiruError.PersistenceError, PlaybackHistoryRecord?>

    suspend fun updateMergedSession(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean>

    /** Whether [finalizeActiveSession] atomically deletes the active session row in the same transaction. */
    val claimsActiveSessionOnFinalize: Boolean
        get() = false

    suspend fun finalizeActiveSession(
        request: SessionFinalizationRequest,
        historyIdGenerator: () -> String = { UUID.randomUUID().toString() },
    ): Either<MiruError.PersistenceError, SessionFinalizationOutcome> =
        either {
            val record = request.session
            if (request.resumeMergeWindowSeconds > 0) {
                val minStoppedAtMs = record.startedAtMs - request.resumeMergeWindowSeconds * MILLIS_PER_SECOND
                val candidate =
                    findLatestMergeCandidate(
                        serverId = record.serverId,
                        userId = record.userId,
                        ratingKey = record.media.ratingKey,
                        minStoppedAtMs = minStoppedAtMs,
                        playerMachineId = record.player.playerMachineId,
                    ).bind()
                val canMerge =
                    candidate != null &&
                        candidate.stoppedAtMs <= record.startedAtMs &&
                        candidate.player.playerMachineId == record.player.playerMachineId
                if (canMerge && canMergeFinalizedCandidate(candidate, request)) {
                    val (merged, wasPreviouslyWatched) = mergeHistoryCandidate(candidate, request)
                    updateMergedSession(merged).bind()
                    return@either SessionFinalizationOutcome.Merged(merged, wasPreviouslyWatched)
                }
            }
            if (!meetsMinPlayDuration(request)) {
                return@either SessionFinalizationOutcome.BelowMinDuration
            }
            val historyRecord = buildFinalizedHistoryRecord(request, historyIdGenerator())
            insert(historyRecord).bind()
            SessionFinalizationOutcome.Inserted(historyRecord)
        }


    /**
     * Checks whether the pre-aggregated stats rollup tables match `playback_history` and rebuilds them
     * in bounded, crash-resumable chunks when drifted (e.g. version bump or rollback recovery).
     * Returns `true` if a rebuild occurred, `false` if already in sync.
     */
    suspend fun reconcileStatsRollupsIfNeeded(
        nowMs: Long = System.currentTimeMillis(),
    ): Either<MiruError.PersistenceError, Boolean> = reconcileStatsRollupsChunked(nowMs = nowMs).map { it.rebuilt }

    /**
     * Runs bounded, checkpointed rollup reconciliation and enrichment-version maintenance across short
     * per-chunk transactions with optional inter-chunk pacing for background maintenance jobs.
     */
    suspend fun reconcileStatsRollupsChunked(
        nowMs: Long = System.currentTimeMillis(),
        chunkSize: Int = DEFAULT_REBUILD_CHUNK_ROWS,
        interChunkDelayMs: Long = 0L,
    ): Either<MiruError.PersistenceError, RollupReconcileSummary> = Either.Right(RollupReconcileSummary(rebuilt = false))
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
                    listOf(
                        RollupHistoryEntry(
                            record = record,
                            deviceDimId = resolved.deviceDimId,
                            streamProfileDimId = resolved.streamProfileDimId,
                            mediaEntityId = resolved.mediaEntityId,
                        ),
                    ),
                )
                record to resolved.pendingUpdates
            }.map { (inserted, pending) ->
                commitDimensionUpdates(pending)
                inserted
            }


    override suspend fun insertIfAbsentByImportKey(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean> =
        database
            .exposedQuery("playback_history_insert_if_absent") {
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
                        listOf(
                            RollupHistoryEntry(
                                record = record,
                                deviceDimId = resolved.deviceDimId,
                                streamProfileDimId = resolved.streamProfileDimId,
                                mediaEntityId = resolved.mediaEntityId,
                            ),
                        ),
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
            val seenIds = HashSet<String>(records.size)
            val seenImportKeys = HashSet<String>(records.size)
            val deduped = ArrayList<PlaybackHistoryRecord>(records.size)
            for (record in records) {
                val key = record.externalImportKey
                if (!seenIds.add(record.id)) continue
                if (key != null && !seenImportKeys.add(key)) continue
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

            val toInsert =
                if (existingIds.isEmpty()) {
                    candidatesAfterKeyFilter
                } else {
                    candidatesAfterKeyFilter.filter { it.id !in existingIds }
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
            applyRollupInsertForRecords(
                resolvedBatch.records.map { item ->
                    RollupHistoryEntry(
                        record = item.record,
                        deviceDimId = item.deviceDimId,
                        streamProfileDimId = item.streamProfileDimId,
                        mediaEntityId = item.mediaEntityId,
                    )
                },
            )
            toInsert.size to resolvedBatch.pendingUpdates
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

            if (request.resumeMergeWindowSeconds > 0) {
                val minStoppedAtMs = record.startedAtMs - request.resumeMergeWindowSeconds * MILLIS_PER_SECOND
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
                    listOf(
                        RollupHistoryEntry(
                            record = historyRecord,
                            deviceDimId = resolved.deviceDimId,
                            streamProfileDimId = resolved.streamProfileDimId,
                            mediaEntityId = resolved.mediaEntityId,
                        ),
                    ),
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
                    )
                }
                updated to resolved.pendingUpdates
            }.map { (updated, pending) ->
                commitDimensionUpdates(pending)
                updated
            }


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
