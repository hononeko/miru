package app.hononeko.miru.persistence.repository

import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.ExposedAnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.buildStatsCondition
import app.hononeko.miru.analytics.rollup.DEFAULT_REBUILD_CHUNK_ROWS
import app.hononeko.miru.analytics.rollup.RollupHistoryEntry
import app.hononeko.miru.analytics.rollup.RollupReconcileSummary
import app.hononeko.miru.analytics.rollup.STATS_ROLLUP_STATE_ID
import app.hononeko.miru.analytics.rollup.STATS_ROLLUP_VERSION
import app.hononeko.miru.analytics.rollup.applyRollupInsertForRecords
import app.hononeko.miru.analytics.rollup.applyRollupMerge
import app.hononeko.miru.analytics.rollup.normalizePlatformKey
import app.hononeko.miru.analytics.rollup.reconcileStatsRollupsChunked
import app.hononeko.miru.analytics.service.TranscodeCause
import app.hononeko.miru.analytics.service.TranscodeCauseClassifier
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.SqlCountAll
import app.hononeko.miru.persistence.escapeLikePattern
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.runAfterTransactionCommit
import app.hononeko.miru.persistence.model.EffectiveStreamDecision
import app.hononeko.miru.persistence.model.HistoryCursor
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.HistoryPage
import app.hononeko.miru.persistence.model.HistorySortDirection
import app.hononeko.miru.persistence.model.HistorySortField
import app.hononeko.miru.persistence.model.LibrarySectionPlaySummary
import app.hononeko.miru.persistence.model.MediaPlayMatchCriteria
import app.hononeko.miru.persistence.model.MediaPlayRow
import app.hononeko.miru.persistence.model.MediaPlaySummary
import app.hononeko.miru.persistence.model.MediaPlaySummaryWithRecent
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.UserPlaybackBreakdownRow
import app.hononeko.miru.persistence.model.UserPlaybackSummary
import app.hononeko.miru.persistence.model.buildFinalizedHistoryRecord
import app.hononeko.miru.persistence.model.classifyStreamDecision
import app.hononeko.miru.persistence.model.mergeHistoryCandidate
import app.hononeko.miru.persistence.table.ActiveSessionsTable
import app.hononeko.miru.persistence.table.AuthAccountMediaUsersTable
import app.hononeko.miru.persistence.table.DailyPlaybackRollupsTable
import app.hononeko.miru.persistence.table.HistoryDeviceDimTable
import app.hononeko.miru.persistence.table.HistoryMediaDimTable
import app.hononeko.miru.persistence.table.HistoryStreamProfileDimTable
import app.hononeko.miru.persistence.table.MediaItemsCacheTable
import app.hononeko.miru.persistence.table.MonthlyDecisionRollupsTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.StatsRollupStateTable
import app.hononeko.miru.persistence.table.UsersTable
import arrow.core.Either
import arrow.core.raise.either
import org.jetbrains.exposed.v1.core.Case
import org.jetbrains.exposed.v1.core.Coalesce
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.LikePattern
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.castTo
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection
import java.util.UUID
import kotlin.math.roundToLong

private const val IMPORT_KEY_QUERY_CHUNK_SIZE = 500
private const val WATCH_TIME_KEY_CHUNK_SIZE = 500
private const val STATS_STREAM_FETCH_SIZE = 500
private const val MAX_DIM_IN_LIST_SIZE = 2_000
private const val COMPLETION_ROUNDING_SCALE = 100.0
private const val MILLIS_PER_SECOND = 1_000L
private const val TRACK_MIN_PLAY_DURATION_SECONDS = 30
private const val TRACK_COMPLETED_MIN_DURATION_SECONDS = 10
private val DIRECT_STREAM_TRACK_FILTER_VALUES = listOf("direct_play", "directplay", "direct_stream", "directstream", "copy")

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

@Suppress("TooManyFunctions")
interface PlaybackHistoryRepository : AnalyticsQueryRepository {
    suspend fun insert(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, PlaybackHistoryRecord>

    suspend fun insertIfAbsentByImportKey(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean>

    suspend fun insertBatchIfAbsentByImportKey(records: List<PlaybackHistoryRecord>): Either<MiruError.PersistenceError, Int>

    suspend fun findExistingImportKeys(keys: Set<String>): Either<MiruError.PersistenceError, Set<String>>

    suspend fun findExistingImportKeysForServer(
        serverId: String,
        keys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> = findExistingImportKeys(keys)

    suspend fun findById(id: String): Either<MiruError.PersistenceError, PlaybackHistoryRecord?>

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

    suspend fun query(filter: HistoryFilter): Either<MiruError.PersistenceError, HistoryPage>

    suspend fun summarizeByUser(
        userIds: Set<String>? = null,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, Map<String, UserPlaybackSummary>>

    suspend fun summarizeByRatingKey(
        ratingKey: String,
        allowedUserIds: Set<String>? = null,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, MediaPlaySummary>

    suspend fun summarizeSeriesByTitle(
        seriesTitle: String,
        allowedUserIds: Set<String>? = null,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, MediaPlaySummary>

    /**
     * Computes aggregate play summary and returns up to [recentLimit] newest matching plays (ordered by
     * `stopped_at_ms DESC, id ASC`) for a leaf item or container (show, season, album, artist).
     */
    suspend fun summarizeAndListRecent(
        criteria: MediaPlayMatchCriteria,
        allowedUserIds: Set<String>? = null,
        serverId: String? = null,
        recentLimit: Int = 5,
    ): Either<MiruError.PersistenceError, MediaPlaySummaryWithRecent> = Either.Right(MediaPlaySummaryWithRecent.EMPTY)

    /**
     * Most recent recorded play matching [ratingKey] (optionally scoped to [serverId] and [allowedUserIds]),
     * used to build archived media details when the item is no longer on the media server.
     */
    suspend fun findLatestByRatingKey(
        ratingKey: String,
        allowedUserIds: Set<String>? = null,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> = Either.Right(null)

    suspend fun listRecentByUser(
        userId: String,
        limit: Int = 10,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryRecord>>

    /** The latest [limit] plays of any of [userIds], newest first, with ties in the order [query] lists them. */
    suspend fun listRecentByUsers(
        userIds: Set<String>,
        serverId: String? = null,
        limit: Int = 10,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryRecord>>

    /** Play counts and watch time of [userIds], one row per combination of the values a user's plays break down by. */
    suspend fun summarizeUserPlaybackBreakdown(
        userIds: Set<String>,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, List<UserPlaybackBreakdownRow>>

    /** Per-library-section play totals and latest play metadata for [serverId], keyed by `library_section_key`. */
    suspend fun summarizeByLibrarySection(
        serverId: String,
    ): Either<MiruError.PersistenceError, Map<String, LibrarySectionPlaySummary>> = Either.Right(emptyMap())

    /** Plays of [mediaTypes] on a server that stopped at or after [fromMs], oldest first. */
    suspend fun forEachMediaPlay(
        serverId: String,
        mediaTypes: Set<String>,
        fromMs: Long,
        userIds: Set<String>? = null,
        onRow: (MediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> = Either.Right(Unit)

    /**
     * Plays on a server that a question about watch time is about, oldest first: those of [userId] when it is given, and
     * those of an item when [itemRatingKey] is. An item's plays are the ones with its rating key and the ones of cached
     * items whose show or artist it is. With [grandparentTitle], also the ones whose show or artist has that title, so that
     * episodes and tracks that are no longer in the library are found too: callers decide which of those are the item's.
     */
    suspend fun forEachWatchTimePlay(
        serverId: String,
        userId: String? = null,
        itemRatingKey: String? = null,
        grandparentTitle: String? = null,
        mediaTypes: Set<String>? = null,
        onRow: (MediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> = Either.Right(Unit)

    /** Whether [userId] has any recorded play in history from [playerMachineId]. */
    suspend fun hasUserSeenDevice(
        userId: String,
        playerMachineId: String,
    ): Either<MiruError.PersistenceError, Boolean> = Either.Right(false)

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

@Suppress("TooManyFunctions")
class ExposedPlaybackHistoryRepository(
    private val database: Database,
    private val readDatabase: Database = database,
    private val dimensionStore: HistoryDimensionStore = HistoryDimensionStore(),
    private val analyticsQueries: AnalyticsQueryRepository = ExposedAnalyticsQueryRepository(readDatabase, dimensionStore),
    private val checkpointWal: (suspend () -> Unit)? = null,
) : PlaybackHistoryRepository,
    AnalyticsQueryRepository by analyticsQueries {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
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

    override suspend fun hasUserSeenDevice(
        userId: String,
        playerMachineId: String,
    ): Either<MiruError.PersistenceError, Boolean> {
        val trimmedMachineId = playerMachineId.trim()
        if (trimmedMachineId.isEmpty()) return Either.Right(false)
        return readDatabase.exposedReadQuery("playback_history_has_user_seen_device") {
            val deviceIds = dimensionStore.findDeviceIdsByMachineId(trimmedMachineId)
            if (deviceIds.isEmpty()) return@exposedReadQuery false
            PlaybackHistoryTable
                .select(PlaybackHistoryTable.id)
                .where { (PlaybackHistoryTable.userId eq userId) and (PlaybackHistoryTable.deviceDimId inList deviceIds) }
                .limit(1)
                .any()
        }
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

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> =
        readDatabase.exposedReadQuery("playback_history_find_by_id") {
            playbackHistoryWithDimensions()
                .selectAll()
                .where { PlaybackHistoryTable.id eq id }
                .singleOrNull()
                ?.toPlaybackHistoryRecord()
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

    private data class HistoryPushdownPlan(
        val condition: Op<Boolean>,
        val needsPlatformPostFilter: Boolean,
        val needsCausePostFilter: Boolean,
        val isEmptyResult: Boolean = false,
        val needsDimJoinForCount: Boolean = false,
    ) {
        val needsPostFilter: Boolean
            get() = needsPlatformPostFilter || needsCausePostFilter
    }

    override suspend fun query(filter: HistoryFilter): Either<MiruError.PersistenceError, HistoryPage> {
        val safeLimit = filter.limit.coerceAtLeast(0)
        val safeOffset = filter.offset.coerceAtLeast(0)
        if (hasEmptyFilterSet(filter)) {
            return Either.Right(HistoryPage(emptyList(), 0L, safeLimit, safeOffset))
        }
        val parsedFilters = ParsedPostFilters.from(filter)
        if (parsedFilters.isImpossible) {
            return Either.Right(HistoryPage(emptyList(), 0L, safeLimit, safeOffset))
        }

        return readDatabase.exposedReadQuery("playback_history_query") {
            val useSqliteFts5 = readDatabase.dialect is SQLiteDialect
            val trimmedQuery = filter.q?.trim()?.takeIf { it.isNotEmpty() }
            var mediaSearchIds: List<Long>? = null
            if (trimmedQuery != null) {
                val matched =
                    dimensionStore.findMatchingMediaIdsForSearch(
                        filter = filter,
                        queryText = trimmedQuery,
                        limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
                        useSqliteFts5 = useSqliteFts5,
                    )
                if (matched.isEmpty()) {
                    return@exposedReadQuery HistoryPage(emptyList(), 0L, safeLimit, safeOffset)
                }
                if (matched.size <= MAX_DIM_IN_LIST_SIZE) {
                    mediaSearchIds = matched
                }
            }

            val decisionGroups =
                buildList {
                    filter.streamDecision?.let { add(setOf(it)) }
                    filter.streamDecisions?.takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            var decisionProfileIds: List<Int>? = null
            if (decisionGroups.isNotEmpty()) {
                val matched = dimensionStore.findStreamProfileIdsForDecisions(decisionGroups)
                if (matched.isEmpty()) {
                    return@exposedReadQuery HistoryPage(emptyList(), 0L, safeLimit, safeOffset)
                }
                if (matched.size <= MAX_DIM_IN_LIST_SIZE) {
                    decisionProfileIds = matched
                }
            }

            val includeSearchPredicate = trimmedQuery != null && mediaSearchIds == null
            val includeDecisionPredicate = decisionGroups.isNotEmpty() && decisionProfileIds == null
            val rawPlan =
                resolveDimensionPushdownPlan(
                    filter = filter,
                    parsedFilters = parsedFilters,
                    includeSearchPredicate = includeSearchPredicate,
                    includeDecisionPredicate = includeDecisionPredicate,
                    useSqliteFts5 = useSqliteFts5,
                )
            var finalCondition = rawPlan.condition
            if (mediaSearchIds != null && !rawPlan.isEmptyResult) {
                finalCondition = finalCondition and (PlaybackHistoryTable.mediaDimId inList mediaSearchIds)
            }
            if (decisionProfileIds != null && !rawPlan.isEmptyResult) {
                finalCondition = finalCondition and (PlaybackHistoryTable.streamProfileDimId inList decisionProfileIds)
            }
            val plan = rawPlan.copy(condition = finalCondition)
            val needsDimJoinForCount =
                includeSearchPredicate ||
                    includeDecisionPredicate ||
                    plan.needsDimJoinForCount ||
                    filter.mediaType != null ||
                    !filter.mediaTypes.isNullOrEmpty() ||
                    filter.librarySectionKey != null ||
                    !filter.librarySectionKeys.isNullOrEmpty()
            when {
                plan.isEmptyResult -> HistoryPage(emptyList(), 0L, safeLimit, safeOffset)
                !plan.needsPostFilter ->
                    queryDirectHistoryPage(
                        condition = plan.condition,
                        filter = filter,
                        safeLimit = safeLimit,
                        safeOffset = safeOffset,
                        needsDimJoinForCount = needsDimJoinForCount,
                    )
                else ->
                    queryPostFilteredHistoryPage(
                        plan = plan,
                        parsedFilters = parsedFilters,
                        filter = filter,
                        safeLimit = safeLimit,
                        safeOffset = safeOffset,
                    )
            }
        }
    }

    private fun resolveDimensionPushdownPlan(
        filter: HistoryFilter,
        parsedFilters: ParsedPostFilters,
        includeSearchPredicate: Boolean,
        includeDecisionPredicate: Boolean,
        useSqliteFts5: Boolean,
    ): HistoryPushdownPlan {
        var condition =
            buildFilterCondition(
                filter = filter,
                includeSearchPredicate = includeSearchPredicate,
                includeDecisionPredicate = includeDecisionPredicate,
                useSqliteFts5 = useSqliteFts5,
            )
        var needsDimJoinForCount = false
        var needsCausePostFilter = false

        if (parsedFilters.playerSets.isNotEmpty() || parsedFilters.platformSets.isNotEmpty()) {
            val matchingDeviceIds =
                dimensionStore.findMatchingDeviceIds(
                    playerSets = parsedFilters.playerSets,
                    platformSets = parsedFilters.platformSets,
                )
            if (matchingDeviceIds.isEmpty()) {
                return HistoryPushdownPlan(Op.TRUE, needsPlatformPostFilter = false, needsCausePostFilter = false, isEmptyResult = true)
            }
            if (matchingDeviceIds.size <= MAX_DIM_IN_LIST_SIZE) {
                condition = condition and (PlaybackHistoryTable.deviceDimId inList matchingDeviceIds)
            } else {
                needsDimJoinForCount = true
                for (playerSet in parsedFilters.playerSets) {
                    condition = condition and (NormalizedDevicePlayerExpression inList playerSet.toList())
                }
                for (platformSet in parsedFilters.platformSets) {
                    condition = condition and (HistoryDeviceDimTable.normalizedPlatform.lowerCase() inList platformSet.toList())
                }
            }
        }

        if (parsedFilters.transcodeCauseSets.isNotEmpty()) {
            val matchingProfileIds = dimensionStore.findMatchingStreamProfileIds(parsedFilters.transcodeCauseSets)
            if (matchingProfileIds.isEmpty()) {
                return HistoryPushdownPlan(Op.TRUE, needsPlatformPostFilter = false, needsCausePostFilter = false, isEmptyResult = true)
            }
            if (matchingProfileIds.size <= MAX_DIM_IN_LIST_SIZE) {
                condition = condition and (PlaybackHistoryTable.streamProfileDimId inList matchingProfileIds)
            } else {
                needsDimJoinForCount = true
                needsCausePostFilter = true
                for (causeSet in parsedFilters.transcodeCauseSets) {
                    condition = condition and buildProfileTranscodeCauseSqlCondition(causeSet)
                }
            }
        }

        return HistoryPushdownPlan(
            condition = condition,
            needsPlatformPostFilter = false,
            needsCausePostFilter = needsCausePostFilter,
            needsDimJoinForCount = needsDimJoinForCount,
        )
    }

    private fun hasEmptyFilterSet(filter: HistoryFilter): Boolean =
        listOfNotNull(
            filter.userIds,
            filter.ratingKeys,
            filter.librarySectionKeys,
            filter.mediaTypes,
            filter.streamDecisions,
            filter.transcodeCauses,
            filter.players,
            filter.platforms,
        ).any { it.isEmpty() }

    private fun applyHistoryOrdering(
        query: Query,
        sortBy: HistorySortField,
        sortDir: HistorySortDirection,
    ): Query {
        val sortOrder =
            when (sortDir) {
                HistorySortDirection.ASC -> SortOrder.ASC
                HistorySortDirection.DESC -> SortOrder.DESC
            }
        val sortExpressions: List<Expression<*>> =
            when (sortBy) {
                HistorySortField.STOPPED_AT -> listOf(PlaybackHistoryTable.stoppedAtMs)
                HistorySortField.STARTED_AT -> listOf(PlaybackHistoryTable.startedAtMs)
                HistorySortField.WATCHED_DURATION -> listOf(PlaybackHistoryTable.watchedDurationSec)
                HistorySortField.COMPLETION_PERCENT -> listOf(PlaybackHistoryTable.completionPercent)
                HistorySortField.TITLE -> displayTitleSortExpressions()
            }
        // Plays that tie, e.g. rewatches or 100% completions, are listed newest first. Repeating the
        // stopped_at_ms key would keep SQLite from reading the default page in index order.
        val primaryOrdered = sortExpressions.fold(query) { acc, expr -> acc.orderBy(expr to sortOrder) }
        val tieBroken =
            if (sortBy == HistorySortField.STOPPED_AT) {
                primaryOrdered
            } else {
                primaryOrdered.orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC)
            }
        return tieBroken.orderBy(PlaybackHistoryTable.id to SortOrder.ASC)
    }

    private fun queryDirectHistoryPage(
        condition: Op<Boolean>,
        filter: HistoryFilter,
        safeLimit: Int,
        safeOffset: Int,
        needsDimJoinForCount: Boolean,
    ): HistoryPage {
        val supportsCursor = filter.sortBy == HistorySortField.STOPPED_AT
        val activeCursor = filter.cursor?.takeIf { supportsCursor }
        val effectiveOffset = if (activeCursor != null) 0 else safeOffset
        val itemsCondition =
            if (activeCursor != null) {
                val cursorCondition = buildCursorCondition(activeCursor, filter.sortDir)
                if (condition == Op.TRUE) cursorCondition else condition and cursorCondition
            } else {
                condition
            }

        val (items, nextCursor) =
            if (safeLimit == 0) {
                emptyList<PlaybackHistoryRecord>() to null
            } else {
                val fetchLimit = if (supportsCursor && safeLimit < Int.MAX_VALUE) safeLimit + 1 else safeLimit
                val fetched =
                    applyHistoryOrdering(
                        query = playbackHistoryWithDimensions().selectAll().where { itemsCondition },
                        sortBy = filter.sortBy,
                        sortDir = filter.sortDir,
                    ).limit(fetchLimit)
                        .offset(effectiveOffset.toLong())
                        .map { it.toPlaybackHistoryRecord() }
                if (supportsCursor && fetched.size > safeLimit) {
                    val pageItems = fetched.subList(0, safeLimit)
                    val lastItem = pageItems.lastOrNull()
                    pageItems to lastItem?.let { HistoryCursor(it.stoppedAtMs, it.id) }
                } else {
                    fetched to null
                }
            }

        val totalCount =
            if (filter.includeTotal) {
                val knownLatestStoppedAtMs =
                    if (isUnfilteredFirstDescPage(condition, activeCursor, effectiveOffset, safeLimit, filter)) {
                        KnownLatestStoppedAt.Known(items.firstOrNull()?.stoppedAtMs)
                    } else {
                        KnownLatestStoppedAt.Unknown
                    }
                tryResolveRollupHistoryCount(filter, knownLatestStoppedAtMs)
                    ?: run {
                        val countSource = if (needsDimJoinForCount) playbackHistoryWithDimensions() else PlaybackHistoryTable
                        countSource
                            .select(PlaybackHistoryTable.id)
                            .where { condition }
                            .count()
                    }
            } else {
                0L
            }

        return HistoryPage(
            items = items,
            totalCount = totalCount,
            limit = safeLimit,
            offset = effectiveOffset,
            nextCursor = nextCursor,
        )
    }

    private fun tryResolveRollupHistoryCount(
        filter: HistoryFilter,
        knownLatestStoppedAt: KnownLatestStoppedAt,
    ): Long? {
        if (!isCountEligibleForRollups(filter)) return null
        val state =
            StatsRollupStateTable
                .selectAll()
                .where { StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }
                .singleOrNull()
                ?: return null
        if (state[StatsRollupStateTable.rollupVersion] != STATS_ROLLUP_VERSION) return null
        if (state[StatsRollupStateTable.rebuildTargetVersion] != null) return null

        val latestStoppedAtMs =
            when (knownLatestStoppedAt) {
                is KnownLatestStoppedAt.Known -> knownLatestStoppedAt.stoppedAtMs
                KnownLatestStoppedAt.Unknown ->
                    PlaybackHistoryTable
                        .select(PlaybackHistoryTable.stoppedAtMs)
                        .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                        .limit(1)
                        .singleOrNull()
                        ?.get(PlaybackHistoryTable.stoppedAtMs)
            }
        if (latestStoppedAtMs != state[StatsRollupStateTable.historyMaxStoppedAtMs]) return null

        val effectiveUserIds = resolveEffectiveRollupCountUserIds(filter)
        if (effectiveUserIds != null && effectiveUserIds.isEmpty()) return 0L
        if (filter.serverId == null && effectiveUserIds == null) {
            return state[StatsRollupStateTable.historyRowCount]
        }
        return sumMonthlyDecisionRollupPlays(serverId = filter.serverId, userIds = effectiveUserIds)
    }

    private fun sumMonthlyDecisionRollupPlays(
        serverId: String?,
        userIds: Set<String>?,
    ): Long {
        val playCountSum = MonthlyDecisionRollupsTable.playCount.sum()
        if (userIds == null) {
            return MonthlyDecisionRollupsTable
                .select(playCountSum)
                .where { MonthlyDecisionRollupsTable.serverId eq requireNotNull(serverId) }
                .singleOrNull()
                ?.get(playCountSum)
                ?: 0L
        }
        var total = 0L
        for (chunk in userIds.chunked(IMPORT_KEY_QUERY_CHUNK_SIZE)) {
            var cond: Op<Boolean> = MonthlyDecisionRollupsTable.userId inList chunk
            if (serverId != null) {
                cond = cond and (MonthlyDecisionRollupsTable.serverId eq serverId)
            }
            total +=
                MonthlyDecisionRollupsTable
                    .select(playCountSum)
                    .where { cond }
                    .singleOrNull()
                    ?.get(playCountSum)
                    ?: 0L
        }
        return total
    }

    private fun queryPostFilteredHistoryPage(
        plan: HistoryPushdownPlan,
        parsedFilters: ParsedPostFilters,
        filter: HistoryFilter,
        safeLimit: Int,
        safeOffset: Int,
    ): HistoryPage {
        val supportsCursor = filter.sortBy == HistorySortField.STOPPED_AT
        val activeCursor = filter.cursor?.takeIf { supportsCursor }
        val effectiveOffset = if (activeCursor != null) 0 else safeOffset
        val pushCursorIntoSql = activeCursor != null && !filter.includeTotal
        val queryCondition =
            if (pushCursorIntoSql) {
                val cursorCond = buildCursorCondition(activeCursor, filter.sortDir)
                if (plan.condition == Op.TRUE) cursorCond else plan.condition and cursorCond
            } else {
                plan.condition
            }
        val ordered =
            applyHistoryOrdering(
                query = playbackHistoryWithDimensions().selectAll().where { queryCondition },
                sortBy = filter.sortBy,
                sortDir = filter.sortDir,
            ).fetchSize(STATS_STREAM_FETCH_SIZE)

        val collector =
            PostFilteredPageCollector(
                safeLimit = safeLimit,
                effectiveOffset = effectiveOffset,
                supportsCursor = supportsCursor,
                activeCursor = if (pushCursorIntoSql) null else activeCursor,
                cursorMode = activeCursor != null,
                sortDir = filter.sortDir,
                includeTotal = filter.includeTotal,
            )
        for (row in ordered) {
            val record = row.toPlaybackHistoryRecord()
            val matches =
                parsedFilters.matchesPostFilter(
                    record = record,
                    checkCauses = plan.needsCausePostFilter,
                    checkPlatforms = plan.needsPlatformPostFilter,
                )
            if (matches && collector.acceptAndCheckStop(record)) {
                break
            }
        }
        return collector.toHistoryPage()
    }

    override suspend fun forEachMediaPlay(
        serverId: String,
        mediaTypes: Set<String>,
        fromMs: Long,
        userIds: Set<String>?,
        onRow: (MediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (mediaTypes.isEmpty() || (userIds != null && userIds.isEmpty())) {
            return Either.Right(Unit)
        }

        return readDatabase.exposedReadQuery("playback_history_stream_media_plays") {
            val condition =
                buildStatsCondition(serverId, userIds, fromMs, null) and (HistoryMediaDimTable.mediaType inList mediaTypes)
            streamMediaPlays(condition, onRow)
        }
    }

    override suspend fun forEachWatchTimePlay(
        serverId: String,
        userId: String?,
        itemRatingKey: String?,
        grandparentTitle: String?,
        mediaTypes: Set<String>?,
        onRow: (MediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (mediaTypes != null && mediaTypes.isEmpty()) {
            return Either.Right(Unit)
        }
        return readDatabase.exposedReadQuery("playback_history_stream_watch_time_plays") {
            var baseCondition: Op<Boolean> = PlaybackHistoryTable.serverId eq serverId
            userId?.let { baseCondition = baseCondition and (PlaybackHistoryTable.userId eq it) }
            mediaTypes?.let { baseCondition = baseCondition and (HistoryMediaDimTable.mediaType inList it) }

            if (itemRatingKey == null) {
                // User/server watch-time stats need neither the library cache join nor sorting.
                streamPlainMediaPlays(baseCondition, onRow)
            } else {
                val childRatingKeys =
                    MediaItemsCacheTable
                        .select(MediaItemsCacheTable.ratingKey)
                        .where {
                            (MediaItemsCacheTable.serverId eq serverId) and
                                (MediaItemsCacheTable.grandparentRatingKey eq itemRatingKey)
                        }.map { it[MediaItemsCacheTable.ratingKey] }
                val targetRatingKeys = LinkedHashSet<String>(childRatingKeys.size + 1)
                targetRatingKeys.add(itemRatingKey)
                targetRatingKeys.addAll(childRatingKeys)

                val seenIds = if (grandparentTitle != null) HashSet<String>() else null
                for (chunk in targetRatingKeys.chunked(WATCH_TIME_KEY_CHUNK_SIZE)) {
                    val keyCondition = baseCondition and (PlaybackHistoryTable.ratingKey inList chunk)
                    streamUnorderedJoinedMediaPlays(keyCondition, seenIds, onRow)
                }
                if (grandparentTitle != null) {
                    val mediaIds =
                        dimensionStore.findMediaIdsByExactGrandparentTitle(
                            serverId = serverId,
                            grandparentTitle = grandparentTitle,
                            limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
                        )
                    val titleCondition: Op<Boolean>? =
                        when {
                            mediaIds.isEmpty() -> null
                            mediaIds.size <= MAX_DIM_IN_LIST_SIZE ->
                                baseCondition and (PlaybackHistoryTable.mediaDimId inList mediaIds)
                            else -> baseCondition and (HistoryMediaDimTable.grandparentTitle eq grandparentTitle)
                        }
                    if (titleCondition != null) {
                        streamUnorderedJoinedMediaPlays(titleCondition, seenIds, onRow)
                    }
                }
            }
        }
    }

    /** Plays from `playback_history` joined with `history_media_dim`, without `media_items_cache` or sorting. */
    private fun streamPlainMediaPlays(
        condition: Op<Boolean>,
        onRow: (MediaPlayRow) -> Unit,
    ) {
        PlaybackHistoryTable
            .join(HistoryMediaDimTable, JoinType.INNER, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
            .select(
                PlaybackHistoryTable.userId,
                PlaybackHistoryTable.watchedDurationSec,
                PlaybackHistoryTable.startedAtMs,
                PlaybackHistoryTable.stoppedAtMs,
                HistoryMediaDimTable.mediaType,
                HistoryMediaDimTable.ratingKey,
                HistoryMediaDimTable.title,
                HistoryMediaDimTable.grandparentTitle,
                HistoryMediaDimTable.year,
                HistoryMediaDimTable.thumbPath,
                HistoryMediaDimTable.librarySectionKey,
            ).where { condition }
            .fetchSize(STATS_STREAM_FETCH_SIZE)
            .forEach { row -> onRow(row.toMediaPlayRow()) }
    }

    /** Plays with their cached library item, without sorting, deduplicating by play id when [seenIds] is provided. */
    private fun streamUnorderedJoinedMediaPlays(
        condition: Op<Boolean>,
        seenIds: MutableSet<String>?,
        onRow: (MediaPlayRow) -> Unit,
    ) {
        PlaybackHistoryTable
            .join(HistoryMediaDimTable, JoinType.INNER, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
            .join(
                otherTable = MediaItemsCacheTable,
                joinType = JoinType.LEFT,
                additionalConstraint = {
                    (MediaItemsCacheTable.serverId eq PlaybackHistoryTable.serverId) and
                        (MediaItemsCacheTable.ratingKey eq PlaybackHistoryTable.ratingKey)
                },
            ).select(
                PlaybackHistoryTable.id,
                PlaybackHistoryTable.userId,
                PlaybackHistoryTable.watchedDurationSec,
                PlaybackHistoryTable.startedAtMs,
                PlaybackHistoryTable.stoppedAtMs,
                HistoryMediaDimTable.mediaType,
                HistoryMediaDimTable.ratingKey,
                HistoryMediaDimTable.title,
                HistoryMediaDimTable.grandparentTitle,
                HistoryMediaDimTable.year,
                HistoryMediaDimTable.thumbPath,
                HistoryMediaDimTable.librarySectionKey,
                MediaItemsCacheTable.sectionKey,
                MediaItemsCacheTable.grandparentRatingKey,
            ).where { condition }
            .fetchSize(STATS_STREAM_FETCH_SIZE)
            .forEach { row ->
                if (seenIds == null || seenIds.add(row[PlaybackHistoryTable.id])) {
                    onRow(row.toMediaPlayRow())
                }
            }
    }

    /** Plays with their cached library item, oldest first. */
    private fun streamMediaPlays(
        condition: Op<Boolean>,
        onRow: (MediaPlayRow) -> Unit,
    ) {
        PlaybackHistoryTable
            .join(HistoryMediaDimTable, JoinType.INNER, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
            .join(
                otherTable = MediaItemsCacheTable,
                joinType = JoinType.LEFT,
                additionalConstraint = {
                    (MediaItemsCacheTable.serverId eq PlaybackHistoryTable.serverId) and
                        (MediaItemsCacheTable.ratingKey eq PlaybackHistoryTable.ratingKey)
                },
            ).select(
                PlaybackHistoryTable.userId,
                PlaybackHistoryTable.watchedDurationSec,
                PlaybackHistoryTable.startedAtMs,
                PlaybackHistoryTable.stoppedAtMs,
                HistoryMediaDimTable.mediaType,
                HistoryMediaDimTable.ratingKey,
                HistoryMediaDimTable.title,
                HistoryMediaDimTable.grandparentTitle,
                HistoryMediaDimTable.year,
                HistoryMediaDimTable.thumbPath,
                HistoryMediaDimTable.librarySectionKey,
                MediaItemsCacheTable.sectionKey,
                MediaItemsCacheTable.grandparentRatingKey,
            ).where { condition }
            .orderBy(PlaybackHistoryTable.startedAtMs to SortOrder.ASC, PlaybackHistoryTable.id to SortOrder.ASC)
            .fetchSize(STATS_STREAM_FETCH_SIZE)
            .forEach { row -> onRow(row.toMediaPlayRow()) }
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

    /** Titles as the UI lists them: episodes under their show, in season and episode order. */
    private fun displayTitleSortExpressions(): List<Expression<*>> {
        val isEpisodeOfShow = (HistoryMediaDimTable.mediaType eq "episode") and HistoryMediaDimTable.grandparentTitle.isNotNull()
        return listOf(
            Case()
                .When(isEpisodeOfShow, HistoryMediaDimTable.grandparentTitle.lowerCase())
                .Else(HistoryMediaDimTable.title.lowerCase()),
            // Coalesced because SQLite and PostgreSQL order NULLs differently
            Coalesce(HistoryMediaDimTable.parentIndex, intLiteral(0)),
            Coalesce(HistoryMediaDimTable.mediaIndex, intLiteral(0)),
            HistoryMediaDimTable.title.lowerCase(),
        )
    }

    override suspend fun summarizeByUser(
        userIds: Set<String>?,
        serverId: String?,
    ): Either<MiruError.PersistenceError, Map<String, UserPlaybackSummary>> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(emptyMap())
        }
        return readDatabase.exposedReadQuery("playback_history_summarize_by_user") {
            val playCountExpr = DailyPlaybackRollupsTable.playCount.sum()
            val watchDurationExpr = DailyPlaybackRollupsTable.watchDurationSec.sum()
            val summaries = linkedMapOf<String, UserPlaybackSummary>()

            fun accumulate(chunk: Collection<String>?) {
                val condition =
                    listOfNotNull(
                        chunk?.let { DailyPlaybackRollupsTable.userId inList it },
                        serverId?.let { DailyPlaybackRollupsTable.serverId eq it },
                    ).reduceOrNull { acc, next -> acc and next }
                val query =
                    DailyPlaybackRollupsTable
                        .select(DailyPlaybackRollupsTable.userId, playCountExpr, watchDurationExpr)
                        .let { base -> if (condition != null) base.where { condition } else base }
                        .groupBy(DailyPlaybackRollupsTable.userId)
                for (row in query) {
                    val uid = row[DailyPlaybackRollupsTable.userId]
                    val plays = row[playCountExpr] ?: 0L
                    val watched = row[watchDurationExpr] ?: 0L
                    if (plays > 0L || watched > 0L) {
                        val existing = summaries[uid]
                        summaries[uid] =
                            if (existing == null) {
                                UserPlaybackSummary(
                                    userId = uid,
                                    totalPlays = plays,
                                    totalWatchDurationSec = watched,
                                )
                            } else {
                                existing.copy(
                                    totalPlays = existing.totalPlays + plays,
                                    totalWatchDurationSec = existing.totalWatchDurationSec + watched,
                                )
                            }
                    }
                }
            }

            if (userIds == null) {
                accumulate(null)
            } else {
                userIds.chunked(IMPORT_KEY_QUERY_CHUNK_SIZE).forEach(::accumulate)
            }
            summaries
        }
    }

    override suspend fun summarizeByRatingKey(
        ratingKey: String,
        allowedUserIds: Set<String>?,
        serverId: String?,
    ): Either<MiruError.PersistenceError, MediaPlaySummary> {
        if (ratingKey.isBlank()) {
            return Either.Right(MediaPlaySummary.EMPTY)
        }
        return summarizeMatching(
            operation = "playback_history_summarize_by_rating_key",
            allowedUserIds = allowedUserIds,
            serverId = serverId,
            recentLimit = 0,
            mediaDimIdsResolver = {
                dimensionStore.findMediaIdsByRatingKey(
                    ratingKey = ratingKey,
                    serverId = serverId,
                    limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
                )
            },
        ) {
            PlaybackHistoryTable.ratingKey eq ratingKey
        }.map { it.summary }
    }

    override suspend fun summarizeSeriesByTitle(
        seriesTitle: String,
        allowedUserIds: Set<String>?,
        serverId: String?,
    ): Either<MiruError.PersistenceError, MediaPlaySummary> {
        val trimmed = seriesTitle.trim()
        if (trimmed.isEmpty()) {
            return Either.Right(MediaPlaySummary.EMPTY)
        }
        return summarizeMatching(
            operation = "playback_history_summarize_series_by_title",
            allowedUserIds = allowedUserIds,
            serverId = serverId,
            recentLimit = 0,
            mediaDimIdsResolver = {
                dimensionStore.findMediaIdsBySeriesTitle(
                    seriesTitle = trimmed,
                    serverId = serverId,
                    limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
                )
            },
        ) {
            (HistoryMediaDimTable.mediaType eq "episode") and
                (HistoryMediaDimTable.grandparentTitle.lowerCase() eq trimmed.lowercase())
        }.map { it.summary }
    }

    override suspend fun summarizeAndListRecent(
        criteria: MediaPlayMatchCriteria,
        allowedUserIds: Set<String>?,
        serverId: String?,
        recentLimit: Int,
    ): Either<MiruError.PersistenceError, MediaPlaySummaryWithRecent> {
        val predicate = buildMediaMatchPredicate(criteria) ?: return Either.Right(MediaPlaySummaryWithRecent.EMPTY)
        return summarizeMatching(
            operation = "playback_history_summarize_and_list_recent",
            allowedUserIds = allowedUserIds,
            serverId = serverId,
            recentLimit = recentLimit,
            mediaDimIdsResolver = {
                dimensionStore.findMediaIdsForCriteria(
                    criteria = criteria,
                    serverId = serverId,
                    limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
                )
            },
        ) { predicate }
    }

    override suspend fun findLatestByRatingKey(
        ratingKey: String,
        allowedUserIds: Set<String>?,
        serverId: String?,
    ): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> {
        if (ratingKey.isBlank() || (allowedUserIds != null && allowedUserIds.isEmpty())) {
            return Either.Right(null)
        }
        return readDatabase.exposedReadQuery("playback_history_find_latest_by_rating_key") {
            val mediaIds =
                dimensionStore.findMediaIdsByRatingKey(
                    ratingKey = ratingKey,
                    serverId = serverId,
                    limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
                )
            if (mediaIds.isEmpty()) {
                return@exposedReadQuery null
            }
            var condition: Op<Boolean> =
                if (mediaIds.size <= MAX_DIM_IN_LIST_SIZE) {
                    PlaybackHistoryTable.mediaDimId inList mediaIds
                } else {
                    PlaybackHistoryTable.ratingKey eq ratingKey
                }
            if (serverId != null) {
                condition = condition and (PlaybackHistoryTable.serverId eq serverId)
            }
            if (allowedUserIds != null) {
                condition = condition and (PlaybackHistoryTable.userId inList allowedUserIds)
            }
            playbackHistoryWithDimensions()
                .selectAll()
                .where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                .limit(1)
                .singleOrNull()
                ?.toPlaybackHistoryRecord()
        }
    }

    private suspend fun summarizeMatching(
        operation: String,
        allowedUserIds: Set<String>?,
        serverId: String? = null,
        recentLimit: Int = 0,
        mediaDimIdsResolver: (() -> List<Long>?)? = null,
        predicate: () -> Op<Boolean>,
    ): Either<MiruError.PersistenceError, MediaPlaySummaryWithRecent> {
        if (allowedUserIds != null && allowedUserIds.isEmpty()) {
            return Either.Right(MediaPlaySummaryWithRecent.EMPTY)
        }
        val safeRecentLimit = recentLimit.coerceAtLeast(0)
        return readDatabase.exposedReadQuery(operation) {
            var joinMediaDim = false
            var condition =
                if (mediaDimIdsResolver != null) {
                    val mediaIds = mediaDimIdsResolver()
                    when {
                        mediaIds.isNullOrEmpty() -> return@exposedReadQuery MediaPlaySummaryWithRecent.EMPTY
                        mediaIds.size <= MAX_DIM_IN_LIST_SIZE -> PlaybackHistoryTable.mediaDimId inList mediaIds
                        else -> {
                            joinMediaDim = true
                            predicate()
                        }
                    }
                } else {
                    joinMediaDim = true
                    predicate()
                }
            if (serverId != null) {
                condition = condition and (PlaybackHistoryTable.serverId eq serverId)
            }
            if (allowedUserIds != null) {
                condition = condition and (PlaybackHistoryTable.userId inList allowedUserIds)
            }

            val uniqueUsers = hashSetOf<String>()
            val recentIds = ArrayList<String>(safeRecentLimit)
            var totalPlays = 0L
            var totalWatchDurationSec = 0L
            var completionSum = 0.0
            var directPlayCount = 0L
            var directStreamCount = 0L
            var transcodeCount = 0L
            var lastUserId: String? = null
            var lastWatchedAtMs: Long? = null

            val baseSource =
                PlaybackHistoryTable.join(
                    HistoryStreamProfileDimTable,
                    JoinType.INNER,
                    PlaybackHistoryTable.streamProfileDimId,
                    HistoryStreamProfileDimTable.id,
                )
            val source =
                if (joinMediaDim) {
                    baseSource.join(HistoryMediaDimTable, JoinType.INNER, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
                } else {
                    baseSource
                }
            source
                .select(
                    PlaybackHistoryTable.id,
                    PlaybackHistoryTable.userId,
                    PlaybackHistoryTable.watchedDurationSec,
                    PlaybackHistoryTable.completionPercent,
                    PlaybackHistoryTable.stoppedAtMs,
                    HistoryStreamProfileDimTable.mediaType,
                    HistoryStreamProfileDimTable.streamDecision,
                    HistoryStreamProfileDimTable.videoDecision,
                    HistoryStreamProfileDimTable.audioDecision,
                    HistoryStreamProfileDimTable.hwTranscode,
                ).where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                .fetchSize(STATS_STREAM_FETCH_SIZE)
                .forEach { row ->
                    val uid = row[PlaybackHistoryTable.userId]
                    if (totalPlays == 0L) {
                        lastUserId = uid
                        lastWatchedAtMs = row[PlaybackHistoryTable.stoppedAtMs]
                    }
                    if (recentIds.size < safeRecentLimit) {
                        recentIds += row[PlaybackHistoryTable.id]
                    }
                    totalPlays++
                    uniqueUsers += uid
                    totalWatchDurationSec += row[PlaybackHistoryTable.watchedDurationSec].toLong()
                    completionSum += row[PlaybackHistoryTable.completionPercent]
                    when (classifySummaryRowDecision(row)) {
                        EffectiveStreamDecision.DIRECT_PLAY -> directPlayCount++
                        EffectiveStreamDecision.DIRECT_STREAM -> directStreamCount++
                        EffectiveStreamDecision.AUDIO_TRANSCODE,
                        EffectiveStreamDecision.HW_TRANSCODE,
                        EffectiveStreamDecision.SW_TRANSCODE,
                        -> transcodeCount++
                        EffectiveStreamDecision.UNKNOWN -> Unit
                    }
                }

            if (totalPlays == 0L) {
                return@exposedReadQuery MediaPlaySummaryWithRecent.EMPTY
            }

            val recentPlays = loadRecentPlaysByIds(recentIds)
            val deduplicatedUsersCount = countDeduplicatedUsers(uniqueUsers)
            val resolvedLastUserId = lastUserId
            val lastWatchedUsername = resolveLastWatchedUsername(resolvedLastUserId)
            val avgCompletionPercent =
                ((completionSum / totalPlays) * COMPLETION_ROUNDING_SCALE).roundToLong() / COMPLETION_ROUNDING_SCALE

            MediaPlaySummaryWithRecent(
                summary =
                    MediaPlaySummary(
                        totalPlays = totalPlays,
                        uniqueUsers = deduplicatedUsersCount,
                        lastWatchedAtMs = lastWatchedAtMs,
                        lastWatchedUserId = resolvedLastUserId,
                        lastWatchedUsername = lastWatchedUsername,
                        avgCompletionPercent = avgCompletionPercent,
                        directPlayCount = directPlayCount,
                        directStreamCount = directStreamCount,
                        transcodeCount = transcodeCount,
                        totalWatchDurationSec = totalWatchDurationSec,
                    ),
                recentPlays = recentPlays,
            )
        }
    }

    private fun classifySummaryRowDecision(row: org.jetbrains.exposed.v1.core.ResultRow): EffectiveStreamDecision =
        classifyStreamDecision(
            streamDecision = row[HistoryStreamProfileDimTable.streamDecision],
            videoDecision = row[HistoryStreamProfileDimTable.videoDecision],
            audioDecision = row[HistoryStreamProfileDimTable.audioDecision],
            hwTranscode = row[HistoryStreamProfileDimTable.hwTranscode],
            mediaType = row[HistoryStreamProfileDimTable.mediaType],
        )

    private fun loadRecentPlaysByIds(recentIds: List<String>): List<PlaybackHistoryRecord> {
        if (recentIds.isEmpty()) return emptyList()
        val byId =
            playbackHistoryWithDimensions()
                .selectAll()
                .where { PlaybackHistoryTable.id inList recentIds }
                .associate { row ->
                    val record = row.toPlaybackHistoryRecord()
                    record.id to record
                }
        return recentIds.mapNotNull { byId[it] }
    }

    private fun countDeduplicatedUsers(uniqueUsers: Set<String>): Int {
        if (uniqueUsers.isEmpty()) return 0
        val linksByMediaUser =
            AuthAccountMediaUsersTable
                .select(AuthAccountMediaUsersTable.mediaUserId, AuthAccountMediaUsersTable.accountId)
                .where { AuthAccountMediaUsersTable.mediaUserId inList uniqueUsers }
                .associate { it[AuthAccountMediaUsersTable.mediaUserId] to it[AuthAccountMediaUsersTable.accountId] }
        return uniqueUsers
            .mapTo(hashSetOf()) { rawUserId -> linksByMediaUser[rawUserId] ?: rawUserId }
            .size
    }

    private fun resolveLastWatchedUsername(lastUserId: String?): String? =
        lastUserId?.let { uid ->
            UsersTable
                .select(UsersTable.alias, UsersTable.displayName, UsersTable.username)
                .where { UsersTable.id eq uid }
                .singleOrNull()
                ?.let { userRow ->
                    userRow[UsersTable.alias]?.takeIf { it.isNotBlank() }
                        ?: userRow[UsersTable.displayName]?.takeIf { it.isNotBlank() }
                        ?: userRow[UsersTable.username]
                }
        }

    private fun buildMediaMatchPredicate(criteria: MediaPlayMatchCriteria): Op<Boolean>? =
        when (criteria) {
            is MediaPlayMatchCriteria.ExactItem ->
                criteria.ratingKey.trim().takeIf { it.isNotEmpty() }?.let { PlaybackHistoryTable.ratingKey eq it }
            is MediaPlayMatchCriteria.Show -> buildShowPredicate(criteria)
            is MediaPlayMatchCriteria.Season -> buildSeasonPredicate(criteria)
            is MediaPlayMatchCriteria.Album -> buildAlbumPredicate(criteria)
            is MediaPlayMatchCriteria.Artist -> buildArtistPredicate(criteria)
        }

    private fun buildShowPredicate(criteria: MediaPlayMatchCriteria.Show): Op<Boolean>? {
        val showKey = criteria.showRatingKey.trim().takeIf { it.isNotEmpty() }
        val seriesTitle = criteria.seriesTitle?.trim()?.takeIf { it.isNotEmpty() }
        val episodeMatch =
            listOfNotNull(
                showKey?.let(::cachedGrandparentMatch),
                seriesTitle?.let { HistoryMediaDimTable.grandparentTitle.lowerCase() eq it.lowercase() },
            ).reduceOrNull { acc, next -> acc or next }
        val childCondition = episodeMatch?.let { (HistoryMediaDimTable.mediaType eq "episode") and it }
        return listOfNotNull(
            showKey?.let { PlaybackHistoryTable.ratingKey eq it },
            childCondition,
        ).reduceOrNull { acc, next -> acc or next }
    }

    private fun buildSeasonPredicate(criteria: MediaPlayMatchCriteria.Season): Op<Boolean>? {
        val seasonKey = criteria.seasonRatingKey.trim().takeIf { it.isNotEmpty() }
        val showKey = criteria.showRatingKey?.trim()?.takeIf { it.isNotEmpty() }
        val seriesTitle = criteria.seriesTitle?.trim()?.takeIf { it.isNotEmpty() }
        val seasonTitle = criteria.seasonTitle?.trim()?.takeIf { it.isNotEmpty() }

        val seriesMatch =
            listOfNotNull(
                showKey?.let(::cachedGrandparentMatch),
                seriesTitle?.let { HistoryMediaDimTable.grandparentTitle.lowerCase() eq it.lowercase() },
            ).reduceOrNull { acc, next -> acc or next }

        val seasonFilter =
            criteria.seasonIndex?.let { HistoryMediaDimTable.parentIndex eq it }
                ?: seasonTitle?.let { HistoryMediaDimTable.parentTitle.lowerCase() eq it.lowercase() }

        val childCondition =
            if (seriesMatch != null && seasonFilter != null) {
                (HistoryMediaDimTable.mediaType eq "episode") and seriesMatch and seasonFilter
            } else {
                null
            }

        return listOfNotNull(
            seasonKey?.let { PlaybackHistoryTable.ratingKey eq it },
            childCondition,
        ).reduceOrNull { acc, next -> acc or next }
    }

    private fun buildAlbumPredicate(criteria: MediaPlayMatchCriteria.Album): Op<Boolean>? {
        val albumKey = criteria.albumRatingKey.trim().takeIf { it.isNotEmpty() }
        val albumTitle = criteria.albumTitle?.trim()?.takeIf { it.isNotEmpty() }
        val artistKey = criteria.artistRatingKey?.trim()?.takeIf { it.isNotEmpty() }
        val artistName = criteria.artistName?.trim()?.takeIf { it.isNotEmpty() }

        val cachedTrackMatch =
            if (albumTitle != null && artistKey != null) {
                exists(
                    MediaItemsCacheTable
                        .select(MediaItemsCacheTable.ratingKey)
                        .where {
                            (MediaItemsCacheTable.serverId eq PlaybackHistoryTable.serverId) and
                                (MediaItemsCacheTable.ratingKey eq PlaybackHistoryTable.ratingKey) and
                                (MediaItemsCacheTable.mediaType eq "track") and
                                (MediaItemsCacheTable.grandparentRatingKey eq artistKey) and
                                (MediaItemsCacheTable.parentTitle.lowerCase() eq albumTitle.lowercase())
                        },
                )
            } else {
                null
            }

        val titleTrackMatch =
            albumTitle?.let { album ->
                val albumCond = HistoryMediaDimTable.parentTitle.lowerCase() eq album.lowercase()
                if (artistName != null) {
                    albumCond and (HistoryMediaDimTable.grandparentTitle.lowerCase() eq artistName.lowercase())
                } else {
                    albumCond
                }
            }

        val trackMatch = listOfNotNull(cachedTrackMatch, titleTrackMatch).reduceOrNull { acc, next -> acc or next }
        val childCondition = trackMatch?.let { (HistoryMediaDimTable.mediaType eq "track") and it }
        return listOfNotNull(
            albumKey?.let { PlaybackHistoryTable.ratingKey eq it },
            childCondition,
        ).reduceOrNull { acc, next -> acc or next }
    }

    private fun buildArtistPredicate(criteria: MediaPlayMatchCriteria.Artist): Op<Boolean>? {
        val artistKey = criteria.artistRatingKey.trim().takeIf { it.isNotEmpty() }
        val artistName = criteria.artistName?.trim()?.takeIf { it.isNotEmpty() }
        val trackMatch =
            listOfNotNull(
                artistKey?.let(::cachedGrandparentMatch),
                artistName?.let { HistoryMediaDimTable.grandparentTitle.lowerCase() eq it.lowercase() },
            ).reduceOrNull { acc, next -> acc or next }
        val childCondition = trackMatch?.let { (HistoryMediaDimTable.mediaType eq "track") and it }
        return listOfNotNull(
            artistKey?.let { PlaybackHistoryTable.ratingKey eq it },
            childCondition,
        ).reduceOrNull { acc, next -> acc or next }
    }

    private fun cachedGrandparentMatch(grandparentKey: String): Op<Boolean> =
        exists(
            MediaItemsCacheTable
                .select(MediaItemsCacheTable.ratingKey)
                .where {
                    (MediaItemsCacheTable.serverId eq PlaybackHistoryTable.serverId) and
                        (MediaItemsCacheTable.ratingKey eq PlaybackHistoryTable.ratingKey) and
                        (MediaItemsCacheTable.grandparentRatingKey eq grandparentKey)
                },
        )

    override suspend fun listRecentByUser(
        userId: String,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryRecord>> =
        readDatabase.exposedReadQuery("playback_history_list_recent_by_user") {
            val safeLimit = limit.coerceAtLeast(0)
            if (safeLimit == 0) {
                emptyList()
            } else {
                playbackHistoryWithDimensions()
                    .selectAll()
                    .where { PlaybackHistoryTable.userId eq userId }
                    .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                    .limit(safeLimit)
                    .map { it.toPlaybackHistoryRecord() }
            }
        }

    override suspend fun listRecentByUsers(
        userIds: Set<String>,
        serverId: String?,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryRecord>> {
        val safeLimit = limit.coerceAtLeast(0)
        if (userIds.isEmpty() || safeLimit == 0) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("playback_history_list_recent_by_users") {
            val condition =
                if (userIds.size == 1) {
                    (PlaybackHistoryTable.userId eq userIds.single()).onServer(serverId)
                } else {
                    // An IN list cannot be read in idx_playback_history_user_stopped order, so the database would sort
                    // every play of every profile. The overall latest plays are among each profile's own latest ones.
                    val candidateIds =
                        userIds.flatMap { userId ->
                            PlaybackHistoryTable
                                .select(PlaybackHistoryTable.id)
                                .where { (PlaybackHistoryTable.userId eq userId).onServer(serverId) }
                                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                                .limit(safeLimit)
                                .map { it[PlaybackHistoryTable.id] }
                        }
                    if (candidateIds.isEmpty()) return@exposedReadQuery emptyList()
                    PlaybackHistoryTable.id inList candidateIds
                }
            // Ordered by the database, not merged here, so ties fall in its collation as they always have
            playbackHistoryWithDimensions()
                .selectAll()
                .where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                .limit(safeLimit)
                .map { it.toPlaybackHistoryRecord() }
        }
    }

    override suspend fun summarizeUserPlaybackBreakdown(
        userIds: Set<String>,
        serverId: String?,
    ): Either<MiruError.PersistenceError, List<UserPlaybackBreakdownRow>> {
        if (userIds.isEmpty()) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("playback_history_summarize_user_breakdown") {
            val condition = (PlaybackHistoryTable.userId inList userIds).onServer(serverId)
            val playCountExpr = SqlCountAll
            val watchDurationExpr = PlaybackHistoryTable.watchedDurationSec.castTo(LongColumnType()).sum()
            val grouped =
                PlaybackHistoryTable
                    .join(HistoryMediaDimTable, JoinType.INNER, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
                    .select(
                        PlaybackHistoryTable.serverId,
                        PlaybackHistoryTable.deviceDimId,
                        PlaybackHistoryTable.streamProfileDimId,
                        HistoryMediaDimTable.librarySectionKey,
                        playCountExpr,
                        watchDurationExpr,
                    ).where { condition }
                    .groupBy(
                        PlaybackHistoryTable.serverId,
                        PlaybackHistoryTable.deviceDimId,
                        PlaybackHistoryTable.streamProfileDimId,
                        HistoryMediaDimTable.librarySectionKey,
                    ).map { row ->
                        UserBreakdownDimAggregate(
                            serverId = row[PlaybackHistoryTable.serverId],
                            deviceDimId = row[PlaybackHistoryTable.deviceDimId],
                            streamProfileDimId = row[PlaybackHistoryTable.streamProfileDimId],
                            librarySectionKey = row[HistoryMediaDimTable.librarySectionKey],
                            playCount = row[playCountExpr],
                            watchDurationSec = row[watchDurationExpr] ?: 0L,
                        )
                    }
            if (grouped.isEmpty()) return@exposedReadQuery emptyList()
            val devices = dimensionStore.loadDevicesByIds(grouped.mapTo(HashSet()) { it.deviceDimId })
            val profiles = dimensionStore.loadStreamProfilesByIds(grouped.mapTo(HashSet()) { it.streamProfileDimId })
            grouped.map { agg ->
                val device = devices.getValue(agg.deviceDimId)
                val profile = profiles.getValue(agg.streamProfileDimId).key
                UserPlaybackBreakdownRow(
                    clientName = device.playerProduct ?: device.playerName,
                    playerPlatform = device.playerPlatform,
                    streamDecision = profile.streamDecision,
                    hwTranscode = profile.hwTranscode,
                    librarySectionKey = agg.librarySectionKey,
                    playCount = agg.playCount,
                    watchDurationSec = agg.watchDurationSec,
                    playerProduct = device.playerProduct,
                    playerName = device.playerName,
                    mediaType = profile.mediaType,
                    videoDecision = profile.videoDecision,
                    audioDecision = profile.audioDecision,
                    serverId = agg.serverId,
                )
            }
        }
    }

    override suspend fun summarizeByLibrarySection(
        serverId: String,
    ): Either<MiruError.PersistenceError, Map<String, LibrarySectionPlaySummary>> =
        readDatabase.exposedReadQuery("playback_history_summarize_by_library_section") {
            val sql =
                """
                WITH filtered AS (
                    SELECT
                        m.library_section_key,
                        p.watched_duration_sec,
                        p.started_at_ms,
                        p.stopped_at_ms,
                        p.id,
                        m.rating_key,
                        m.media_type,
                        m.title,
                        m.grandparent_title
                    FROM playback_history p
                    JOIN history_media_dim m ON m.id = p.media_dim_id
                    WHERE p.server_id = ?
                      AND m.library_section_key IS NOT NULL
                      AND m.library_section_key <> ''
                ),
                agg AS (
                    SELECT
                        library_section_key,
                        COUNT(*) AS plays,
                        COALESCE(SUM(watched_duration_sec), 0) AS duration_sec
                    FROM filtered
                    GROUP BY library_section_key
                ),
                latest AS (
                    SELECT
                        library_section_key,
                        started_at_ms,
                        rating_key,
                        media_type,
                        title,
                        grandparent_title,
                        ROW_NUMBER() OVER (
                            PARTITION BY library_section_key
                            ORDER BY started_at_ms DESC, stopped_at_ms DESC, id DESC
                        ) AS rn
                    FROM filtered
                )
                SELECT
                    a.library_section_key,
                    a.plays,
                    a.duration_sec,
                    l.started_at_ms,
                    l.rating_key,
                    l.media_type,
                    l.title,
                    l.grandparent_title
                FROM agg a
                JOIN latest l ON l.library_section_key = a.library_section_key AND l.rn = 1
                """.trimIndent()
            val args = listOf(TextColumnType() to serverId)
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                val result = LinkedHashMap<String, LibrarySectionPlaySummary>()
                while (rs.next()) {
                    val sectionKey = rs.getString("library_section_key")
                    result[sectionKey] =
                        LibrarySectionPlaySummary(
                            sectionKey = sectionKey,
                            plays = rs.getLong("plays"),
                            durationSec = rs.getLong("duration_sec"),
                            lastStartedAtMs = rs.getLong("started_at_ms"),
                            lastRatingKey = rs.getString("rating_key"),
                            lastMediaType = rs.getString("media_type"),
                            lastTitle = rs.getString("title"),
                            lastGrandparentTitle = rs.getString("grandparent_title"),
                        )
                }
                result
            }.orEmpty()
        }

    private fun Op<Boolean>.onServer(serverId: String?): Op<Boolean> =
        if (serverId != null) this and (PlaybackHistoryTable.serverId eq serverId) else this

    private fun buildFilterCondition(
        filter: HistoryFilter,
        includeSearchPredicate: Boolean,
        includeDecisionPredicate: Boolean,
        useSqliteFts5: Boolean,
    ): Op<Boolean> {
        val predicates = mutableListOf<Op<Boolean>>()
        filter.serverId?.let { predicates += PlaybackHistoryTable.serverId eq it }
        filter.userId?.let { predicates += PlaybackHistoryTable.userId eq it }
        filter.userIds?.takeIf { it.isNotEmpty() }?.let { predicates += PlaybackHistoryTable.userId inList it }
        filter.mediaType?.let { predicates += HistoryMediaDimTable.mediaType eq it }
        filter.librarySectionKey?.let { predicates += HistoryMediaDimTable.librarySectionKey eq it }
        if (includeDecisionPredicate) {
            filter.streamDecision?.let { predicates += buildStreamDecisionCondition(it) }
            filter.streamDecisions?.takeIf { it.isNotEmpty() }?.let { decisions ->
                predicates += decisions.map(::buildStreamDecisionCondition).reduce { acc, next -> acc or next }
            }
        }
        filter.fromMs?.let { predicates += PlaybackHistoryTable.stoppedAtMs greaterEq it }
        filter.toMs?.let { predicates += PlaybackHistoryTable.stoppedAtMs lessEq it }
        filter.ratingKeys?.let { predicates += PlaybackHistoryTable.ratingKey inList it }
        filter.librarySectionKeys?.let { predicates += HistoryMediaDimTable.librarySectionKey inList it }
        filter.mediaTypes?.let { predicates += HistoryMediaDimTable.mediaType inList it }
        filter.startedFromMs?.let { predicates += PlaybackHistoryTable.startedAtMs greaterEq it }
        filter.startedBeforeMs?.let { predicates += PlaybackHistoryTable.startedAtMs less it }
        if (includeSearchPredicate) {
            filter.q?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                predicates += buildMediaDimSearchCondition(queryText = raw, useSqliteFts5 = useSqliteFts5)
            }
        }

        return if (predicates.isEmpty()) {
            Op.TRUE
        } else {
            predicates.reduce { acc, next -> acc and next }
        }
    }

    private fun buildStreamDecisionCondition(decision: String): Op<Boolean> =
        when (decision.trim().lowercase()) {
            "direct_stream" -> {
                val videoCopiedOrNonTrackNull =
                    (
                        HistoryStreamProfileDimTable.videoDecision.isNotNull() and
                            (HistoryStreamProfileDimTable.videoDecision.lowerCase() inList DIRECT_STREAM_TRACK_FILTER_VALUES)
                    ) or
                        (
                            HistoryStreamProfileDimTable.videoDecision.isNull() and
                                (HistoryStreamProfileDimTable.mediaType.lowerCase() neq "track")
                        )
                val audioOnlyVideoDirectStream =
                    (HistoryStreamProfileDimTable.streamDecision eq "transcode") and
                        HistoryStreamProfileDimTable.audioDecision.isNotNull() and
                        (HistoryStreamProfileDimTable.audioDecision.lowerCase() eq "transcode") and
                        videoCopiedOrNonTrackNull
                (HistoryStreamProfileDimTable.streamDecision eq "direct_stream") or audioOnlyVideoDirectStream
            }
            "audio_transcode" ->
                (HistoryStreamProfileDimTable.streamDecision eq "transcode") and
                    (HistoryStreamProfileDimTable.mediaType.lowerCase() eq "track") and
                    (
                        HistoryStreamProfileDimTable.videoDecision.isNull() or
                            (HistoryStreamProfileDimTable.videoDecision.lowerCase() neq "transcode")
                    )
            "transcode" -> {
                val notVideoCopyAudioOnly =
                    HistoryStreamProfileDimTable.audioDecision.isNull() or
                        (HistoryStreamProfileDimTable.audioDecision.lowerCase() neq "transcode") or
                        (
                            HistoryStreamProfileDimTable.videoDecision.isNotNull() and
                                (HistoryStreamProfileDimTable.videoDecision.lowerCase() notInList DIRECT_STREAM_TRACK_FILTER_VALUES)
                        ) or
                        (
                            HistoryStreamProfileDimTable.videoDecision.isNull() and
                                (HistoryStreamProfileDimTable.mediaType.lowerCase() eq "track")
                        )
                (HistoryStreamProfileDimTable.streamDecision eq "transcode") and notVideoCopyAudioOnly
            }
            else -> HistoryStreamProfileDimTable.streamDecision eq decision
        }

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

private fun isUnfilteredFirstDescPage(
    condition: Op<Boolean>,
    activeCursor: HistoryCursor?,
    effectiveOffset: Int,
    safeLimit: Int,
    filter: HistoryFilter,
): Boolean {
    val isFirstDefaultSlice = condition == Op.TRUE && activeCursor == null && effectiveOffset == 0
    val isDescStoppedOrder =
        safeLimit > 0 &&
            filter.sortBy == HistorySortField.STOPPED_AT &&
            filter.sortDir == HistorySortDirection.DESC
    return isFirstDefaultSlice && isDescStoppedOrder
}

internal class PostFilteredPageCollector(
    private val safeLimit: Int,
    private val effectiveOffset: Int,
    private val supportsCursor: Boolean,
    private val activeCursor: HistoryCursor?,
    private val cursorMode: Boolean,
    private val sortDir: HistorySortDirection,
    private val includeTotal: Boolean,
) {
    private val pageItems = if (safeLimit > 0) ArrayList<PlaybackHistoryRecord>(safeLimit) else mutableListOf()
    private val endExclusive = effectiveOffset.toLong() + safeLimit.toLong()
    private var totalCount = 0L
    private var hasMore = false

    fun acceptAndCheckStop(record: PlaybackHistoryRecord): Boolean {
        val pastCursor = activeCursor == null || matchesCursor(record, activeCursor, sortDir)
        if (pastCursor && safeLimit > 0) {
            recordVisibleItem(record)
        }
        totalCount++
        return canStopEarly()
    }

    private fun recordVisibleItem(record: PlaybackHistoryRecord) {
        if (cursorMode) {
            if (pageItems.size < safeLimit) {
                pageItems += record
            } else {
                hasMore = true
            }
            return
        }
        if (totalCount >= effectiveOffset.toLong() && totalCount < endExclusive) {
            pageItems += record
        } else if (supportsCursor && totalCount == endExclusive) {
            hasMore = true
        }
    }

    private fun canStopEarly(): Boolean {
        if (includeTotal) return false
        if (cursorMode) return safeLimit == 0 || hasMore
        return hasMore || (!supportsCursor && totalCount >= endExclusive)
    }

    fun toHistoryPage(): HistoryPage {
        val nextCursor =
            if (supportsCursor && hasMore) {
                pageItems.lastOrNull()?.let { HistoryCursor(it.stoppedAtMs, it.id) }
            } else {
                null
            }
        return HistoryPage(
            items = pageItems,
            totalCount = if (includeTotal) totalCount else 0L,
            limit = safeLimit,
            offset = effectiveOffset,
            nextCursor = nextCursor,
        )
    }
}

private sealed interface KnownLatestStoppedAt {
    data object Unknown : KnownLatestStoppedAt

    data class Known(
        val stoppedAtMs: Long?,
    ) : KnownLatestStoppedAt
}

private fun isCountEligibleForRollups(filter: HistoryFilter): Boolean {
    val hasMediaOrTimeFilters =
        filter.mediaType != null ||
            !filter.mediaTypes.isNullOrEmpty() ||
            filter.librarySectionKey != null ||
            !filter.librarySectionKeys.isNullOrEmpty() ||
            filter.fromMs != null ||
            filter.toMs != null ||
            filter.startedFromMs != null ||
            filter.startedBeforeMs != null ||
            !filter.ratingKeys.isNullOrEmpty() ||
            !filter.q.isNullOrBlank()
    val hasStreamOrDeviceFilters =
        filter.streamDecision != null ||
            !filter.streamDecisions.isNullOrEmpty() ||
            filter.transcodeCause != null ||
            !filter.transcodeCauses.isNullOrEmpty() ||
            filter.player != null ||
            !filter.players.isNullOrEmpty() ||
            filter.platform != null ||
            !filter.platforms.isNullOrEmpty()
    return !hasMediaOrTimeFilters && !hasStreamOrDeviceFilters
}

private fun resolveEffectiveRollupCountUserIds(filter: HistoryFilter): Set<String>? {
    val single = filter.userId
    val many = filter.userIds
    return when {
        single != null && many != null -> if (single in many) setOf(single) else emptySet()
        single != null -> setOf(single)
        else -> many
    }
}

private fun buildCursorCondition(
    cursor: HistoryCursor,
    sortDir: HistorySortDirection,
): Op<Boolean> =
    when (sortDir) {
        HistorySortDirection.DESC ->
            (PlaybackHistoryTable.stoppedAtMs lessEq cursor.stoppedAtMs) and
                (
                    (PlaybackHistoryTable.stoppedAtMs less cursor.stoppedAtMs) or
                        (PlaybackHistoryTable.id greater cursor.id)
                )
        HistorySortDirection.ASC ->
            (PlaybackHistoryTable.stoppedAtMs greaterEq cursor.stoppedAtMs) and
                (
                    (PlaybackHistoryTable.stoppedAtMs greater cursor.stoppedAtMs) or
                        (PlaybackHistoryTable.id greater cursor.id)
                )
    }

internal fun matchesCursor(
    record: PlaybackHistoryRecord,
    cursor: HistoryCursor,
    sortDir: HistorySortDirection,
): Boolean =
    when (sortDir) {
        HistorySortDirection.DESC ->
            record.stoppedAtMs < cursor.stoppedAtMs ||
                (record.stoppedAtMs == cursor.stoppedAtMs && record.id > cursor.id)
        HistorySortDirection.ASC ->
            record.stoppedAtMs > cursor.stoppedAtMs ||
                (record.stoppedAtMs == cursor.stoppedAtMs && record.id > cursor.id)
    }

private data class UserBreakdownDimAggregate(
    val serverId: String,
    val deviceDimId: Int,
    val streamProfileDimId: Int,
    val librarySectionKey: String?,
    val playCount: Long,
    val watchDurationSec: Long,
)

private object NormalizedDevicePlayerExpression : ExpressionWithColumnType<String>() {
    override val columnType: IColumnType<String> = TextColumnType()

    override fun toQueryBuilder(queryBuilder: QueryBuilder) {
        queryBuilder.append(
            "LOWER(COALESCE(NULLIF(TRIM(history_device_dim.player_product), ''), " +
                "NULLIF(TRIM(history_device_dim.player_name), ''), 'Unknown'))",
        )
    }
}

private class ParsedPostFilters(
    val transcodeCauseSets: List<Set<TranscodeCause>>,
    val playerSets: List<Set<String>>,
    val platformSets: List<Set<String>>,
    val isImpossible: Boolean,
) {
    fun matchesPostFilter(
        record: PlaybackHistoryRecord,
        checkCauses: Boolean,
        checkPlatforms: Boolean,
    ): Boolean {
        if (checkCauses && transcodeCauseSets.isNotEmpty()) {
            val actual =
                if (!record.transcodeCauses.isNullOrBlank()) {
                    TranscodeCauseClassifier.parsePersistedCauses(record.transcodeCauses)
                } else {
                    TranscodeCauseClassifier.classify(record.streamTech, record.media.mediaType).causes
                }
            for (expected in transcodeCauseSets) {
                if (actual.none { it in expected }) return false
            }
        }
        if (checkPlatforms && platformSets.isNotEmpty()) {
            val actualPlatform =
                normalizePlatformKey(
                    playerPlatform = record.player.playerPlatform,
                    playerProduct = record.player.playerProduct,
                    playerName = record.player.playerName,
                ).lowercase()
            for (expected in platformSets) {
                if (actualPlatform !in expected) return false
            }
        }
        return true
    }

    companion object {
        fun from(filter: HistoryFilter): ParsedPostFilters {
            var impossible = false
            val causeSets = mutableListOf<Set<TranscodeCause>>()
            for (raw in listOfNotNull(filter.transcodeCause?.let(::listOf), filter.transcodeCauses)) {
                val trimmed = raw.mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
                if (trimmed.isEmpty()) continue
                val parsed = trimmed.mapNotNull { TranscodeCause.fromCode(it) }.toSet()
                if (parsed.isEmpty()) {
                    impossible = true
                } else {
                    causeSets += parsed
                }
            }
            val playerSets =
                listOfNotNull(filter.player?.let(::listOf), filter.players)
                    .map { raw -> raw.mapNotNull { it.trim().lowercase().takeIf { s -> s.isNotEmpty() } }.toSet() }
                    .filter { it.isNotEmpty() }
            val platformSets =
                listOfNotNull(filter.platform?.let(::listOf), filter.platforms)
                    .map { raw -> raw.mapNotNull { it.trim().lowercase().takeIf { s -> s.isNotEmpty() } }.toSet() }
                    .filter { it.isNotEmpty() }
            return ParsedPostFilters(
                transcodeCauseSets = causeSets,
                playerSets = playerSets,
                platformSets = platformSets,
                isImpossible = impossible,
            )
        }
    }
}

private fun buildProfileTranscodeCauseSqlCondition(causes: Set<TranscodeCause>): Op<Boolean> {
    val codes = causes.map { it.code }.distinct()
    val secondaryMatch =
        codes
            .map { causeCode ->
                val escaped = escapeLikePattern(causeCode)
                (HistoryStreamProfileDimTable.transcodeCauses eq causeCode) or
                    (HistoryStreamProfileDimTable.transcodeCauses like LikePattern("$escaped,%", escapeChar = '\\')) or
                    (HistoryStreamProfileDimTable.transcodeCauses like LikePattern("%,$escaped", escapeChar = '\\')) or
                    (HistoryStreamProfileDimTable.transcodeCauses like LikePattern("%,$escaped,%", escapeChar = '\\'))
            }.reduce { acc, next -> acc or next }
    val persistedMatch = (HistoryStreamProfileDimTable.primaryTranscodeCause inList codes) or secondaryMatch
    val causeMatch = HistoryStreamProfileDimTable.transcodeCauses.isNull() or persistedMatch
    return (HistoryStreamProfileDimTable.streamDecision.lowerCase() neq "direct_play") and
        (HistoryStreamProfileDimTable.streamDecision.lowerCase() neq "directplay") and
        causeMatch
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
