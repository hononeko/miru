package app.hononeko.miru.persistence.repository

import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.ExposedAnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.buildStatsCondition
import app.hononeko.miru.analytics.rollup.applyRollupInsertForRecords
import app.hononeko.miru.analytics.rollup.applyRollupMerge
import app.hononeko.miru.analytics.rollup.normalizePlatformKey
import app.hononeko.miru.analytics.rollup.reconcileStatsRollupsInTransaction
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
import app.hononeko.miru.persistence.table.HistoryMediaDimTable
import app.hononeko.miru.persistence.table.HistoryStreamProfileDimTable
import app.hononeko.miru.persistence.table.MediaItemsCacheTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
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
private const val DIM_BACKFILL_BATCH_SIZE = 2_000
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
     * atomically inside one transaction when drifted (e.g. first boot after V25 or rollback recovery).
     * Returns `true` if a rebuild occurred, `false` if already in sync.
     */
    suspend fun reconcileStatsRollupsIfNeeded(
        nowMs: Long = System.currentTimeMillis(),
    ): Either<MiruError.PersistenceError, Boolean> = Either.Right(false)

    /**
     * Populates `normalized_platform` for historical rows that predate V43 so platform-filtered history
     * queries use SQL pushdown instead of streaming and post-filtering the table in Kotlin.
     * Returns the number of rows updated (`0` when already backfilled).
     */
    suspend fun backfillNormalizedPlatformIfNeeded(): Either<MiruError.PersistenceError, Int> = Either.Right(0)

    /**
     * Populates `device_dim_id`, `stream_profile_dim_id`, and `media_dim_id` for historical rows that
     * predate V45/V47 (or were inserted by older pods during a rolling update) so analytics, media
     * lookups, and history filters can use the compact integer covering and filter indexes.
     * Returns the number of rows updated (`0` when already backfilled).
     */
    suspend fun backfillHistoryDimensionsIfNeeded(): Either<MiruError.PersistenceError, Int> = Either.Right(0)
}

@Suppress("TooManyFunctions")
class ExposedPlaybackHistoryRepository(
    private val database: Database,
    private val readDatabase: Database = database,
    private val dimensionStore: HistoryDimensionStore = HistoryDimensionStore(),
    private val analyticsQueries: AnalyticsQueryRepository = ExposedAnalyticsQueryRepository(readDatabase, dimensionStore),
) : PlaybackHistoryRepository,
    AnalyticsQueryRepository by analyticsQueries {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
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
                applyRollupInsertForRecords(listOf(record))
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
            val deviceCondition =
                if (!dimensionStore.hasMissingDimensionRows()) {
                    val deviceIds = dimensionStore.findDeviceIdsByMachineId(trimmedMachineId)
                    if (deviceIds.isEmpty()) return@exposedReadQuery false
                    PlaybackHistoryTable.deviceDimId.isNotNull() and (PlaybackHistoryTable.deviceDimId inList deviceIds)
                } else {
                    PlaybackHistoryTable.playerMachineId eq trimmedMachineId
                }
            PlaybackHistoryTable
                .select(PlaybackHistoryTable.id)
                .where { (PlaybackHistoryTable.userId eq userId) and deviceCondition }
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
                    applyRollupInsertForRecords(listOf(record))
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
            applyRollupInsertForRecords(toInsert)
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
                    if (!dimensionStore.hasMissingDimensionRows()) {
                        val deviceIds = dimensionStore.findDeviceIdsByMachineId(playerMachineId)
                        if (deviceIds.isEmpty()) return@exposedReadQuery null
                        baseCondition and
                            PlaybackHistoryTable.deviceDimId.isNotNull() and
                            (PlaybackHistoryTable.deviceDimId inList deviceIds)
                    } else {
                        baseCondition and (PlaybackHistoryTable.playerMachineId eq playerMachineId)
                    }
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
                val playerCond: Op<Boolean>? =
                    if (!dimensionStore.hasMissingDimensionRows()) {
                        val deviceIds = dimensionStore.findDeviceIdsByMachineId(playerMachineId)
                        if (deviceIds.isEmpty()) {
                            null
                        } else {
                            PlaybackHistoryTable.deviceDimId.isNotNull() and (PlaybackHistoryTable.deviceDimId inList deviceIds)
                        }
                    } else if (playerMachineId != null) {
                        PlaybackHistoryTable.playerMachineId eq playerMachineId
                    } else {
                        PlaybackHistoryTable.playerMachineId.isNull()
                    }
                val candidate =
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
                            ?.toPlaybackHistoryRecord()
                    }

                if (candidate != null && canMergeFinalizedCandidate(candidate, request)) {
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
                    applyRollupMerge(previous = candidate, merged = merged)
                    return@exposedQuery SessionFinalizationOutcome.Merged(merged, wasPreviouslyWatched) to resolved.pendingUpdates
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
                applyRollupInsertForRecords(listOf(historyRecord))
                SessionFinalizationOutcome.Inserted(historyRecord) to resolved.pendingUpdates
            }
        }.map { (outcome, pending) ->
            commitDimensionUpdates(pending)
            outcome
        }

    override suspend fun updateMergedSession(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean> =
        database
            .exposedQuery("playback_history_update_merged") {
                val previous =
                    playbackHistoryWithDimensions()
                        .selectAll()
                        .where { PlaybackHistoryTable.id eq record.id }
                        .singleOrNull()
                        ?.toPlaybackHistoryRecord()
                        ?: return@exposedQuery false to PendingDimensionCacheUpdates()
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
                    applyRollupMerge(previous = previous, merged = record)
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
            val trimmedQuery = filter.q?.trim()?.takeIf { it.isNotEmpty() }
            var mediaSearchIds: List<Long>? = null
            if (trimmedQuery != null && !dimensionStore.hasMissingMediaDimensionRows()) {
                val matched =
                    dimensionStore.findMatchingMediaIdsForSearch(
                        filter = filter,
                        queryText = trimmedQuery,
                        limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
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
            val needsDimFilter =
                parsedFilters.playerSets.isNotEmpty() ||
                    parsedFilters.platformSets.isNotEmpty() ||
                    parsedFilters.transcodeCauseSets.isNotEmpty()
            val hasCompleteDeviceAndProfileDims =
                (needsDimFilter || decisionGroups.isNotEmpty()) && !dimensionStore.hasMissingDimensionRows()
            var decisionProfileIds: List<Int>? = null
            if (decisionGroups.isNotEmpty() && hasCompleteDeviceAndProfileDims) {
                val matched = dimensionStore.findStreamProfileIdsForDecisions(decisionGroups)
                if (matched.isEmpty()) {
                    return@exposedReadQuery HistoryPage(emptyList(), 0L, safeLimit, safeOffset)
                }
                if (matched.size <= MAX_DIM_IN_LIST_SIZE) {
                    decisionProfileIds = matched
                }
            }

            val canUseDimPushdown = needsDimFilter && hasCompleteDeviceAndProfileDims
            val includeSearchPredicate = mediaSearchIds == null
            val includeDecisionPredicate = decisionProfileIds == null
            val rawPlan =
                if (canUseDimPushdown) {
                    resolveDimensionPushdownPlan(filter, parsedFilters, includeSearchPredicate, includeDecisionPredicate)
                } else {
                    val baseCondition =
                        buildFilterCondition(
                            filter = filter,
                            parsedFilters = parsedFilters,
                            includePlayerPredicate = true,
                            includeSearchPredicate = includeSearchPredicate,
                            includeDecisionPredicate = includeDecisionPredicate,
                        )
                    resolveHistoryPushdownPlan(baseCondition, parsedFilters)
                }
            var finalCondition = rawPlan.condition
            if (mediaSearchIds != null && !rawPlan.isEmptyResult) {
                finalCondition =
                    finalCondition and
                    PlaybackHistoryTable.mediaDimId.isNotNull() and
                    (PlaybackHistoryTable.mediaDimId inList mediaSearchIds)
            }
            if (decisionProfileIds != null && !rawPlan.isEmptyResult) {
                finalCondition =
                    finalCondition and
                    PlaybackHistoryTable.streamProfileDimId.isNotNull() and
                    (PlaybackHistoryTable.streamProfileDimId inList decisionProfileIds)
            }
            val plan = rawPlan.copy(condition = finalCondition)
            when {
                plan.isEmptyResult -> HistoryPage(emptyList(), 0L, safeLimit, safeOffset)
                !plan.needsPostFilter ->
                    queryDirectHistoryPage(
                        condition = plan.condition,
                        filter = filter,
                        safeLimit = safeLimit,
                        safeOffset = safeOffset,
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
    ): HistoryPushdownPlan {
        var condition =
            buildFilterCondition(
                filter = filter,
                parsedFilters = parsedFilters,
                includePlayerPredicate = false,
                includeSearchPredicate = includeSearchPredicate,
                includeDecisionPredicate = includeDecisionPredicate,
            )
        var fallbackPlayers = false
        var fallbackPlatforms = false
        var fallbackCauses = false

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
                condition =
                    condition and
                    PlaybackHistoryTable.deviceDimId.isNotNull() and
                    (PlaybackHistoryTable.deviceDimId inList matchingDeviceIds)
            } else {
                fallbackPlayers = parsedFilters.playerSets.isNotEmpty()
                fallbackPlatforms = parsedFilters.platformSets.isNotEmpty()
            }
        }

        if (parsedFilters.transcodeCauseSets.isNotEmpty()) {
            val matchingProfileIds = dimensionStore.findMatchingStreamProfileIds(parsedFilters.transcodeCauseSets)
            if (matchingProfileIds.isEmpty()) {
                return HistoryPushdownPlan(Op.TRUE, needsPlatformPostFilter = false, needsCausePostFilter = false, isEmptyResult = true)
            }
            if (matchingProfileIds.size <= MAX_DIM_IN_LIST_SIZE) {
                condition =
                    condition and
                    PlaybackHistoryTable.streamProfileDimId.isNotNull() and
                    (PlaybackHistoryTable.streamProfileDimId inList matchingProfileIds)
            } else {
                fallbackCauses = true
            }
        }

        if (!fallbackPlayers && !fallbackPlatforms && !fallbackCauses) {
            return HistoryPushdownPlan(
                condition = condition,
                needsPlatformPostFilter = false,
                needsCausePostFilter = false,
            )
        }

        if (fallbackPlayers) {
            for (playerSet in parsedFilters.playerSets) {
                condition = condition and (NormalizedPlayerExpression inList playerSet.toList())
            }
        }
        val legacySubFilters =
            ParsedPostFilters(
                transcodeCauseSets = if (fallbackCauses) parsedFilters.transcodeCauseSets else emptyList(),
                playerSets = emptyList(),
                platformSets = if (fallbackPlatforms) parsedFilters.platformSets else emptyList(),
                isImpossible = false,
            )
        return resolveHistoryPushdownPlan(condition, legacySubFilters)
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

    private fun resolveHistoryPushdownPlan(
        baseCondition: Op<Boolean>,
        parsedFilters: ParsedPostFilters,
    ): HistoryPushdownPlan {
        val probeSource =
            PlaybackHistoryTable.join(
                HistoryMediaDimTable,
                JoinType.LEFT,
                PlaybackHistoryTable.mediaDimId,
                HistoryMediaDimTable.id,
            )
        val hasNullNormalizedPlatform =
            parsedFilters.platformSets.isNotEmpty() &&
                probeSource
                    .select(PlaybackHistoryTable.id)
                    .where { baseCondition and PlaybackHistoryTable.normalizedPlatform.isNull() }
                    .limit(1)
                    .any()
        val hasNullTranscodeCauses =
            parsedFilters.transcodeCauseSets.isNotEmpty() &&
                probeSource
                    .select(PlaybackHistoryTable.id)
                    .where {
                        baseCondition and
                            (PlaybackHistoryTable.streamDecision.lowerCase() neq "direct_play") and
                            (PlaybackHistoryTable.streamDecision.lowerCase() neq "directplay") and
                            PlaybackHistoryTable.transcodeCauses.isNull()
                    }.limit(1)
                    .any()

        var condition = baseCondition
        if (parsedFilters.platformSets.isNotEmpty() && !hasNullNormalizedPlatform) {
            for (platformSet in parsedFilters.platformSets) {
                condition = condition and (PlaybackHistoryTable.normalizedPlatform.lowerCase() inList platformSet.toList())
            }
        }
        if (parsedFilters.transcodeCauseSets.isNotEmpty()) {
            for (causeSet in parsedFilters.transcodeCauseSets) {
                condition =
                    condition and
                    buildTranscodeCauseSqlCondition(
                        causes = causeSet,
                        includeNullFallback = hasNullTranscodeCauses,
                    )
            }
        }

        return HistoryPushdownPlan(
            condition = condition,
            needsPlatformPostFilter = parsedFilters.platformSets.isNotEmpty() && hasNullNormalizedPlatform,
            needsCausePostFilter = parsedFilters.transcodeCauseSets.isNotEmpty() && hasNullTranscodeCauses,
        )
    }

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
    ): HistoryPage {
        val needsMediaJoinForCount =
            filter.mediaType != null ||
                !filter.mediaTypes.isNullOrEmpty() ||
                filter.librarySectionKey != null ||
                !filter.librarySectionKeys.isNullOrEmpty()
        val totalCount =
            if (filter.includeTotal) {
                val countSource =
                    if (needsMediaJoinForCount) {
                        PlaybackHistoryTable.join(
                            HistoryMediaDimTable,
                            JoinType.LEFT,
                            PlaybackHistoryTable.mediaDimId,
                            HistoryMediaDimTable.id,
                        )
                    } else {
                        PlaybackHistoryTable
                    }
                countSource
                    .select(PlaybackHistoryTable.id)
                    .where { condition }
                    .count()
            } else {
                0L
            }
        val items =
            if (safeLimit == 0) {
                emptyList()
            } else {
                applyHistoryOrdering(
                    query = playbackHistoryWithDimensions().selectAll().where { condition },
                    sortBy = filter.sortBy,
                    sortDir = filter.sortDir,
                ).limit(safeLimit)
                    .offset(safeOffset.toLong())
                    .map { it.toPlaybackHistoryRecord() }
            }
        return HistoryPage(
            items = items,
            totalCount = totalCount,
            limit = safeLimit,
            offset = safeOffset,
        )
    }

    private fun queryPostFilteredHistoryPage(
        plan: HistoryPushdownPlan,
        parsedFilters: ParsedPostFilters,
        filter: HistoryFilter,
        safeLimit: Int,
        safeOffset: Int,
    ): HistoryPage {
        val ordered =
            applyHistoryOrdering(
                query = playbackHistoryWithDimensions().selectAll().where { plan.condition },
                sortBy = filter.sortBy,
                sortDir = filter.sortDir,
            ).fetchSize(STATS_STREAM_FETCH_SIZE)

        var totalCount = 0L
        val pageItems = if (safeLimit > 0) ArrayList<PlaybackHistoryRecord>(safeLimit) else mutableListOf()
        val endExclusive = safeOffset.toLong() + safeLimit.toLong()
        for (row in ordered) {
            val record = row.toPlaybackHistoryRecord()
            val matches =
                parsedFilters.matchesPostFilter(
                    record = record,
                    checkCauses = plan.needsCausePostFilter,
                    checkPlatforms = plan.needsPlatformPostFilter,
                )
            if (!matches) continue
            if (totalCount >= safeOffset.toLong() && totalCount < endExclusive) {
                pageItems += record
            }
            totalCount++
            if (!filter.includeTotal && totalCount >= endExclusive) {
                break
            }
        }
        return HistoryPage(
            items = pageItems,
            totalCount = if (filter.includeTotal) totalCount else 0L,
            limit = safeLimit,
            offset = safeOffset,
        )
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
                buildStatsCondition(serverId, userIds, fromMs, null) and (effectiveMediaTypeExpr() inList mediaTypes)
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
            mediaTypes?.let { baseCondition = baseCondition and (effectiveMediaTypeExpr() inList it) }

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
                    val titleCondition: Op<Boolean>? =
                        if (!dimensionStore.hasMissingMediaDimensionRows()) {
                            val mediaIds =
                                dimensionStore.findMediaIdsByExactGrandparentTitle(
                                    serverId = serverId,
                                    grandparentTitle = grandparentTitle,
                                    limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
                                )
                            when {
                                mediaIds.isEmpty() -> null
                                mediaIds.size <= MAX_DIM_IN_LIST_SIZE ->
                                    baseCondition and
                                        PlaybackHistoryTable.mediaDimId.isNotNull() and
                                        (PlaybackHistoryTable.mediaDimId inList mediaIds)
                                else -> baseCondition and (effectiveGrandparentTitleExpr() eq grandparentTitle)
                            }
                        } else {
                            baseCondition and (effectiveGrandparentTitleExpr() eq grandparentTitle)
                        }
                    if (titleCondition != null) {
                        streamUnorderedJoinedMediaPlays(titleCondition, seenIds, onRow)
                    }
                }
            }
        }
    }

    /** Plays from `playback_history` (with media dim) without joining `media_items_cache` or sorting. */
    private fun streamPlainMediaPlays(
        condition: Op<Boolean>,
        onRow: (MediaPlayRow) -> Unit,
    ) {
        PlaybackHistoryTable
            .join(HistoryMediaDimTable, JoinType.LEFT, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
            .select(
                PlaybackHistoryTable.userId,
                PlaybackHistoryTable.mediaType,
                PlaybackHistoryTable.ratingKey,
                PlaybackHistoryTable.title,
                PlaybackHistoryTable.grandparentTitle,
                PlaybackHistoryTable.year,
                PlaybackHistoryTable.thumbPath,
                PlaybackHistoryTable.librarySectionKey,
                PlaybackHistoryTable.watchedDurationSec,
                PlaybackHistoryTable.startedAtMs,
                PlaybackHistoryTable.stoppedAtMs,
                HistoryMediaDimTable.id,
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
            .join(HistoryMediaDimTable, JoinType.LEFT, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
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
                PlaybackHistoryTable.mediaType,
                PlaybackHistoryTable.ratingKey,
                PlaybackHistoryTable.title,
                PlaybackHistoryTable.grandparentTitle,
                PlaybackHistoryTable.year,
                PlaybackHistoryTable.thumbPath,
                PlaybackHistoryTable.librarySectionKey,
                PlaybackHistoryTable.watchedDurationSec,
                PlaybackHistoryTable.startedAtMs,
                PlaybackHistoryTable.stoppedAtMs,
                HistoryMediaDimTable.id,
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
            .join(HistoryMediaDimTable, JoinType.LEFT, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
            .join(
                otherTable = MediaItemsCacheTable,
                joinType = JoinType.LEFT,
                additionalConstraint = {
                    (MediaItemsCacheTable.serverId eq PlaybackHistoryTable.serverId) and
                        (MediaItemsCacheTable.ratingKey eq PlaybackHistoryTable.ratingKey)
                },
            ).select(
                PlaybackHistoryTable.userId,
                PlaybackHistoryTable.mediaType,
                PlaybackHistoryTable.ratingKey,
                PlaybackHistoryTable.title,
                PlaybackHistoryTable.grandparentTitle,
                PlaybackHistoryTable.year,
                PlaybackHistoryTable.thumbPath,
                PlaybackHistoryTable.librarySectionKey,
                PlaybackHistoryTable.watchedDurationSec,
                PlaybackHistoryTable.startedAtMs,
                PlaybackHistoryTable.stoppedAtMs,
                HistoryMediaDimTable.id,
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

    override suspend fun reconcileStatsRollupsIfNeeded(
        nowMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("playback_history_reconcile_stats_rollups") {
            reconcileStatsRollupsInTransaction(nowMs)
        }

    override suspend fun backfillNormalizedPlatformIfNeeded(): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("playback_history_backfill_normalized_platform") {
            val hasNullRows =
                PlaybackHistoryTable
                    .select(PlaybackHistoryTable.id)
                    .where { PlaybackHistoryTable.normalizedPlatform.isNull() }
                    .limit(1)
                    .any()
            if (!hasNullRows) {
                return@exposedQuery 0
            }

            val distinctTuples =
                PlaybackHistoryTable
                    .select(
                        PlaybackHistoryTable.playerPlatform,
                        PlaybackHistoryTable.playerProduct,
                        PlaybackHistoryTable.playerName,
                    ).where { PlaybackHistoryTable.normalizedPlatform.isNull() }
                    .withDistinct()
                    .map { row ->
                        Triple(
                            row[PlaybackHistoryTable.playerPlatform],
                            row[PlaybackHistoryTable.playerProduct],
                            row[PlaybackHistoryTable.playerName],
                        )
                    }

            var updated = 0
            for ((rawPlatform, rawProduct, rawName) in distinctTuples) {
                val resolved =
                    normalizePlatformKey(
                        playerPlatform = rawPlatform,
                        playerProduct = rawProduct,
                        playerName = rawName,
                    )
                val platformCond =
                    if (rawPlatform != null) {
                        PlaybackHistoryTable.playerPlatform eq rawPlatform
                    } else {
                        PlaybackHistoryTable.playerPlatform.isNull()
                    }
                val productCond =
                    if (rawProduct != null) {
                        PlaybackHistoryTable.playerProduct eq rawProduct
                    } else {
                        PlaybackHistoryTable.playerProduct.isNull()
                    }
                val nameCond =
                    if (rawName != null) {
                        PlaybackHistoryTable.playerName eq rawName
                    } else {
                        PlaybackHistoryTable.playerName.isNull()
                    }
                updated +=
                    PlaybackHistoryTable.update({
                        PlaybackHistoryTable.normalizedPlatform.isNull() and platformCond and productCond and nameCond
                    }) {
                        it[PlaybackHistoryTable.normalizedPlatform] = resolved
                    }
            }
            updated
        }

    override suspend fun backfillHistoryDimensionsIfNeeded(): Either<MiruError.PersistenceError, Int> =
        either {
            var totalUpdated = 0
            // Phase A: backfill rows missing device/profile dims (updates all 3 dimension FKs in one pass).
            while (true) {
                val (batchUpdated, pendingUpdates) =
                    database
                        .exposedQuery("playback_history_backfill_dimensions") {
                            val missingRows = loadMissingDimensionBackfillBatch()
                            if (missingRows.isEmpty()) {
                                return@exposedQuery 0 to PendingDimensionCacheUpdates()
                            }
                            val (deviceIds, pendingDevices) =
                                dimensionStore.resolveDeviceIds(missingRows.map { it.deviceKey })
                            val (profileIds, pendingProfiles) =
                                dimensionStore.resolveStreamProfileIds(missingRows.map { it.profileKey })
                            val mediaIds = dimensionStore.resolveMediaIds(missingRows.map { it.mediaKey })
                            val jdbc = connection.connection as Connection
                            jdbc
                                .prepareStatement(
                                    "UPDATE playback_history " +
                                        "SET device_dim_id = ?, stream_profile_dim_id = ?, media_dim_id = ? " +
                                        "WHERE id = ?",
                                ).use { stmt ->
                                    for (row in missingRows) {
                                        stmt.setInt(1, deviceIds.getValue(row.deviceKey.fingerprint))
                                        stmt.setInt(2, profileIds.getValue(row.profileKey.fingerprint))
                                        stmt.setLong(3, mediaIds.getValue(row.mediaKey.fingerprint))
                                        stmt.setString(4, row.id)
                                        stmt.addBatch()
                                    }
                                    stmt.executeBatch()
                                }
                            missingRows.size to
                                PendingDimensionCacheUpdates(
                                    devices = pendingDevices,
                                    profiles = pendingProfiles,
                                )
                        }.bind()
                commitDimensionUpdates(pendingUpdates)
                totalUpdated += batchUpdated
                if (batchUpdated < DIM_BACKFILL_BATCH_SIZE) {
                    break
                }
            }

            // Phase B: backfill rows upgraded from Slice 1 where only media_dim_id is still NULL.
            while (true) {
                val batchUpdated =
                    database
                        .exposedQuery("playback_history_backfill_media_dimensions") {
                            val missingRows = loadMissingMediaDimensionBackfillBatch()
                            if (missingRows.isEmpty()) {
                                return@exposedQuery 0
                            }
                            val mediaIds = dimensionStore.resolveMediaIds(missingRows.map { it.mediaKey })
                            val jdbc = connection.connection as Connection
                            jdbc
                                .prepareStatement("UPDATE playback_history SET media_dim_id = ? WHERE id = ?")
                                .use { stmt ->
                                    for (row in missingRows) {
                                        stmt.setLong(1, mediaIds.getValue(row.mediaKey.fingerprint))
                                        stmt.setString(2, row.id)
                                        stmt.addBatch()
                                    }
                                    stmt.executeBatch()
                                }
                            missingRows.size
                        }.bind()
                totalUpdated += batchUpdated
                if (batchUpdated < DIM_BACKFILL_BATCH_SIZE) {
                    break
                }
            }
            totalUpdated
        }

    private fun loadMissingDimensionBackfillBatch(): List<MissingDimensionBackfillRow> =
        PlaybackHistoryTable
            .select(
                PlaybackHistoryTable.id,
                PlaybackHistoryTable.serverId,
                PlaybackHistoryTable.ratingKey,
                PlaybackHistoryTable.title,
                PlaybackHistoryTable.parentTitle,
                PlaybackHistoryTable.grandparentTitle,
                PlaybackHistoryTable.parentIndex,
                PlaybackHistoryTable.mediaIndex,
                PlaybackHistoryTable.year,
                PlaybackHistoryTable.thumbPath,
                PlaybackHistoryTable.librarySectionKey,
                PlaybackHistoryTable.durationMs,
                PlaybackHistoryTable.playerName,
                PlaybackHistoryTable.playerProduct,
                PlaybackHistoryTable.playerPlatform,
                PlaybackHistoryTable.playerMachineId,
                PlaybackHistoryTable.mediaType,
                PlaybackHistoryTable.streamDecision,
                PlaybackHistoryTable.videoDecision,
                PlaybackHistoryTable.audioDecision,
                PlaybackHistoryTable.hwTranscode,
                PlaybackHistoryTable.videoCodec,
                PlaybackHistoryTable.audioCodec,
                PlaybackHistoryTable.videoResolution,
                PlaybackHistoryTable.transcodeVideoCodec,
                PlaybackHistoryTable.transcodeAudioCodec,
                PlaybackHistoryTable.transcodeVideoResolution,
                PlaybackHistoryTable.container,
                PlaybackHistoryTable.transcodeContainer,
                PlaybackHistoryTable.subtitleDecision,
                PlaybackHistoryTable.subtitleCodec,
                PlaybackHistoryTable.audioChannels,
                PlaybackHistoryTable.transcodeAudioChannels,
                PlaybackHistoryTable.hdrToneMapped,
                PlaybackHistoryTable.serverTranscodeReasons,
                PlaybackHistoryTable.primaryTranscodeCause,
                PlaybackHistoryTable.transcodeCauses,
            ).where {
                PlaybackHistoryTable.deviceDimId.isNull() or PlaybackHistoryTable.streamProfileDimId.isNull()
            }.limit(DIM_BACKFILL_BATCH_SIZE)
            .map { row ->
                MissingDimensionBackfillRow(
                    id = row[PlaybackHistoryTable.id],
                    deviceKey =
                        HistoryDeviceDimKey(
                            playerName = row[PlaybackHistoryTable.playerName],
                            playerProduct = row[PlaybackHistoryTable.playerProduct],
                            playerPlatform = row[PlaybackHistoryTable.playerPlatform],
                            playerMachineId = row[PlaybackHistoryTable.playerMachineId],
                        ),
                    profileKey =
                        HistoryStreamProfileDimKey(
                            mediaType = row[PlaybackHistoryTable.mediaType],
                            streamDecision = row[PlaybackHistoryTable.streamDecision],
                            videoDecision = row[PlaybackHistoryTable.videoDecision],
                            audioDecision = row[PlaybackHistoryTable.audioDecision],
                            hwTranscode = row[PlaybackHistoryTable.hwTranscode],
                            videoCodec = row[PlaybackHistoryTable.videoCodec],
                            audioCodec = row[PlaybackHistoryTable.audioCodec],
                            videoResolution = row[PlaybackHistoryTable.videoResolution],
                            transcodeVideoCodec = row[PlaybackHistoryTable.transcodeVideoCodec],
                            transcodeAudioCodec = row[PlaybackHistoryTable.transcodeAudioCodec],
                            transcodeVideoResolution = row[PlaybackHistoryTable.transcodeVideoResolution],
                            container = row[PlaybackHistoryTable.container],
                            transcodeContainer = row[PlaybackHistoryTable.transcodeContainer],
                            subtitleDecision = row[PlaybackHistoryTable.subtitleDecision],
                            subtitleCodec = row[PlaybackHistoryTable.subtitleCodec],
                            audioChannels = row[PlaybackHistoryTable.audioChannels],
                            transcodeAudioChannels = row[PlaybackHistoryTable.transcodeAudioChannels],
                            hdrToneMapped = row[PlaybackHistoryTable.hdrToneMapped],
                            serverTranscodeReasons = row[PlaybackHistoryTable.serverTranscodeReasons],
                            primaryTranscodeCause = row[PlaybackHistoryTable.primaryTranscodeCause],
                            transcodeCauses = row[PlaybackHistoryTable.transcodeCauses],
                        ),
                    mediaKey = row.toHistoryMediaDimKey(),
                )
            }

    private fun loadMissingMediaDimensionBackfillBatch(): List<MissingMediaDimensionBackfillRow> =
        PlaybackHistoryTable
            .select(
                PlaybackHistoryTable.id,
                PlaybackHistoryTable.serverId,
                PlaybackHistoryTable.ratingKey,
                PlaybackHistoryTable.mediaType,
                PlaybackHistoryTable.title,
                PlaybackHistoryTable.parentTitle,
                PlaybackHistoryTable.grandparentTitle,
                PlaybackHistoryTable.parentIndex,
                PlaybackHistoryTable.mediaIndex,
                PlaybackHistoryTable.year,
                PlaybackHistoryTable.thumbPath,
                PlaybackHistoryTable.librarySectionKey,
                PlaybackHistoryTable.durationMs,
            ).where { PlaybackHistoryTable.mediaDimId.isNull() }
            .limit(DIM_BACKFILL_BATCH_SIZE)
            .map { row ->
                MissingMediaDimensionBackfillRow(
                    id = row[PlaybackHistoryTable.id],
                    mediaKey = row.toHistoryMediaDimKey(),
                )
            }

    private fun org.jetbrains.exposed.v1.core.ResultRow.toHistoryMediaDimKey(): HistoryMediaDimKey =
        HistoryMediaDimKey(
            serverId = this[PlaybackHistoryTable.serverId],
            ratingKey = this[PlaybackHistoryTable.ratingKey],
            mediaType = this[PlaybackHistoryTable.mediaType],
            title = this[PlaybackHistoryTable.title],
            parentTitle = this[PlaybackHistoryTable.parentTitle],
            grandparentTitle = this[PlaybackHistoryTable.grandparentTitle],
            parentIndex = this[PlaybackHistoryTable.parentIndex],
            mediaIndex = this[PlaybackHistoryTable.mediaIndex],
            year = this[PlaybackHistoryTable.year],
            thumbPath = this[PlaybackHistoryTable.thumbPath],
            librarySectionKey = this[PlaybackHistoryTable.librarySectionKey],
            durationMs = this[PlaybackHistoryTable.durationMs],
        )

    /** Titles as the UI lists them: episodes under their show, in season and episode order. */
    private fun displayTitleSortExpressions(): List<Expression<*>> {
        val mediaTypeExpr = effectiveMediaTypeExpr()
        val grandparentExpr = effectiveGrandparentTitleExpr()
        val titleExpr = effectiveTitleExpr()
        val isEpisodeOfShow = (mediaTypeExpr eq "episode") and grandparentExpr.isNotNull()
        return listOf(
            Case()
                .When(isEpisodeOfShow, grandparentExpr.lowerCase())
                .Else(titleExpr.lowerCase()),
            // Coalesced because SQLite and PostgreSQL order NULLs differently
            Coalesce(effectiveParentIndexExpr(), intLiteral(0)),
            Coalesce(effectiveMediaIndexExpr(), intLiteral(0)),
            titleExpr.lowerCase(),
        )
    }

    private fun effectiveMediaTypeExpr(): ExpressionWithColumnType<String> =
        Case()
            .When(PlaybackHistoryTable.mediaDimId.isNotNull(), HistoryMediaDimTable.mediaType)
            .Else(PlaybackHistoryTable.mediaType)

    private fun effectiveTitleExpr(): ExpressionWithColumnType<String> =
        Case()
            .When(PlaybackHistoryTable.mediaDimId.isNotNull(), HistoryMediaDimTable.title)
            .Else(PlaybackHistoryTable.title)

    private fun effectiveGrandparentTitleExpr(): ExpressionWithColumnType<String?> =
        Case()
            .When(PlaybackHistoryTable.mediaDimId.isNotNull(), HistoryMediaDimTable.grandparentTitle)
            .Else(PlaybackHistoryTable.grandparentTitle)

    private fun effectiveLibrarySectionKeyExpr(): ExpressionWithColumnType<String?> =
        Case()
            .When(PlaybackHistoryTable.mediaDimId.isNotNull(), HistoryMediaDimTable.librarySectionKey)
            .Else(PlaybackHistoryTable.librarySectionKey)

    private fun effectiveParentIndexExpr(): ExpressionWithColumnType<Int?> =
        Case()
            .When(PlaybackHistoryTable.mediaDimId.isNotNull(), HistoryMediaDimTable.parentIndex)
            .Else(PlaybackHistoryTable.parentIndex)

    private fun effectiveMediaIndexExpr(): ExpressionWithColumnType<Int?> =
        Case()
            .When(PlaybackHistoryTable.mediaDimId.isNotNull(), HistoryMediaDimTable.mediaIndex)
            .Else(PlaybackHistoryTable.mediaIndex)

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
            (PlaybackHistoryTable.mediaType eq "episode") and
                (PlaybackHistoryTable.grandparentTitle.lowerCase() eq trimmed.lowercase())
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
            var condition: Op<Boolean> =
                if (!dimensionStore.hasMissingMediaDimensionRows()) {
                    val mediaIds =
                        dimensionStore.findMediaIdsByRatingKey(
                            ratingKey = ratingKey,
                            serverId = serverId,
                            limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
                        )
                    if (mediaIds.isEmpty()) {
                        return@exposedReadQuery null
                    }
                    if (mediaIds.size <= MAX_DIM_IN_LIST_SIZE) {
                        PlaybackHistoryTable.mediaDimId.isNotNull() and (PlaybackHistoryTable.mediaDimId inList mediaIds)
                    } else {
                        PlaybackHistoryTable.ratingKey eq ratingKey
                    }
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
            var condition =
                if (mediaDimIdsResolver != null && !dimensionStore.hasMissingMediaDimensionRows()) {
                    val mediaIds = mediaDimIdsResolver()
                    when {
                        mediaIds.isNullOrEmpty() -> return@exposedReadQuery MediaPlaySummaryWithRecent.EMPTY
                        mediaIds.size <= MAX_DIM_IN_LIST_SIZE ->
                            PlaybackHistoryTable.mediaDimId.isNotNull() and (PlaybackHistoryTable.mediaDimId inList mediaIds)
                        else -> predicate()
                    }
                } else {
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

            PlaybackHistoryTable
                .join(
                    HistoryStreamProfileDimTable,
                    JoinType.LEFT,
                    PlaybackHistoryTable.streamProfileDimId,
                    HistoryStreamProfileDimTable.id,
                ).select(
                    PlaybackHistoryTable.id,
                    PlaybackHistoryTable.userId,
                    PlaybackHistoryTable.mediaType,
                    PlaybackHistoryTable.watchedDurationSec,
                    PlaybackHistoryTable.completionPercent,
                    PlaybackHistoryTable.streamDecision,
                    PlaybackHistoryTable.videoDecision,
                    PlaybackHistoryTable.audioDecision,
                    PlaybackHistoryTable.hwTranscode,
                    PlaybackHistoryTable.stoppedAtMs,
                    HistoryStreamProfileDimTable.id,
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

    private fun classifySummaryRowDecision(row: org.jetbrains.exposed.v1.core.ResultRow): EffectiveStreamDecision {
        val hasProfile = row.getOrNull(HistoryStreamProfileDimTable.id) != null
        return classifyStreamDecision(
            streamDecision =
                if (hasProfile) row[HistoryStreamProfileDimTable.streamDecision] else row[PlaybackHistoryTable.streamDecision],
            videoDecision =
                if (hasProfile) row[HistoryStreamProfileDimTable.videoDecision] else row[PlaybackHistoryTable.videoDecision],
            audioDecision =
                if (hasProfile) row[HistoryStreamProfileDimTable.audioDecision] else row[PlaybackHistoryTable.audioDecision],
            hwTranscode =
                if (hasProfile) row[HistoryStreamProfileDimTable.hwTranscode] else row[PlaybackHistoryTable.hwTranscode],
            mediaType =
                if (hasProfile) row[HistoryStreamProfileDimTable.mediaType] else row[PlaybackHistoryTable.mediaType],
        )
    }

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
                seriesTitle?.let { PlaybackHistoryTable.grandparentTitle.lowerCase() eq it.lowercase() },
            ).reduceOrNull { acc, next -> acc or next }
        val childCondition = episodeMatch?.let { (PlaybackHistoryTable.mediaType eq "episode") and it }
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
                seriesTitle?.let { PlaybackHistoryTable.grandparentTitle.lowerCase() eq it.lowercase() },
            ).reduceOrNull { acc, next -> acc or next }

        val seasonFilter =
            criteria.seasonIndex?.let { PlaybackHistoryTable.parentIndex eq it }
                ?: seasonTitle?.let { PlaybackHistoryTable.parentTitle.lowerCase() eq it.lowercase() }

        val childCondition =
            if (seriesMatch != null && seasonFilter != null) {
                (PlaybackHistoryTable.mediaType eq "episode") and seriesMatch and seasonFilter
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
                val albumCond = PlaybackHistoryTable.parentTitle.lowerCase() eq album.lowercase()
                if (artistName != null) {
                    albumCond and (PlaybackHistoryTable.grandparentTitle.lowerCase() eq artistName.lowercase())
                } else {
                    albumCond
                }
            }

        val trackMatch = listOfNotNull(cachedTrackMatch, titleTrackMatch).reduceOrNull { acc, next -> acc or next }
        val childCondition = trackMatch?.let { (PlaybackHistoryTable.mediaType eq "track") and it }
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
                artistName?.let { PlaybackHistoryTable.grandparentTitle.lowerCase() eq it.lowercase() },
            ).reduceOrNull { acc, next -> acc or next }
        val childCondition = trackMatch?.let { (PlaybackHistoryTable.mediaType eq "track") and it }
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
            if (!dimensionStore.hasMissingDimensionRows()) {
                summarizeUserPlaybackBreakdownFromDims(condition)
            } else {
                summarizeUserPlaybackBreakdownLegacy(condition)
            }
        }
    }

    private fun summarizeUserPlaybackBreakdownFromDims(condition: Op<Boolean>): List<UserPlaybackBreakdownRow> {
        val playCountExpr = SqlCountAll
        val watchDurationExpr = PlaybackHistoryTable.watchedDurationSec.castTo(LongColumnType()).sum()
        val sectionKeyExpr = effectiveLibrarySectionKeyExpr()
        val grouped =
            PlaybackHistoryTable
                .join(HistoryMediaDimTable, JoinType.LEFT, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
                .select(
                    PlaybackHistoryTable.serverId,
                    PlaybackHistoryTable.deviceDimId,
                    PlaybackHistoryTable.streamProfileDimId,
                    sectionKeyExpr,
                    playCountExpr,
                    watchDurationExpr,
                ).where {
                    condition and
                        PlaybackHistoryTable.deviceDimId.isNotNull() and
                        PlaybackHistoryTable.streamProfileDimId.isNotNull()
                }.groupBy(
                    PlaybackHistoryTable.serverId,
                    PlaybackHistoryTable.deviceDimId,
                    PlaybackHistoryTable.streamProfileDimId,
                    sectionKeyExpr,
                ).map { row ->
                    UserBreakdownDimAggregate(
                        serverId = row[PlaybackHistoryTable.serverId],
                        deviceDimId = requireNotNull(row[PlaybackHistoryTable.deviceDimId]),
                        streamProfileDimId = requireNotNull(row[PlaybackHistoryTable.streamProfileDimId]),
                        librarySectionKey = row[sectionKeyExpr],
                        playCount = row[playCountExpr],
                        watchDurationSec = row[watchDurationExpr] ?: 0L,
                    )
                }
        if (grouped.isEmpty()) return emptyList()
        val devices = dimensionStore.loadDevicesByIds(grouped.mapTo(HashSet()) { it.deviceDimId })
        val profiles = dimensionStore.loadStreamProfilesByIds(grouped.mapTo(HashSet()) { it.streamProfileDimId })
        return grouped.map { agg ->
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

    private fun summarizeUserPlaybackBreakdownLegacy(condition: Op<Boolean>): List<UserPlaybackBreakdownRow> {
        val playCountExpr = PlaybackHistoryTable.id.count()
        val watchDurationExpr = PlaybackHistoryTable.watchedDurationSec.castTo(LongColumnType()).sum()
        // Grouped by the stored values only: the caller folds blanks, Unknown, platform aliases, and decision
        // casing, because SQL's LOWER() and TRIM() do not match Kotlin's lowercase() and isBlank() on every engine
        return PlaybackHistoryTable
            .select(
                PlaybackHistoryTable.serverId,
                PlaybackHistoryTable.playerProduct,
                PlaybackHistoryTable.playerName,
                PlaybackHistoryTable.playerPlatform,
                PlaybackHistoryTable.mediaType,
                PlaybackHistoryTable.streamDecision,
                PlaybackHistoryTable.videoDecision,
                PlaybackHistoryTable.audioDecision,
                PlaybackHistoryTable.hwTranscode,
                PlaybackHistoryTable.librarySectionKey,
                playCountExpr,
                watchDurationExpr,
            ).where { condition }
            .groupBy(
                PlaybackHistoryTable.serverId,
                PlaybackHistoryTable.playerProduct,
                PlaybackHistoryTable.playerName,
                PlaybackHistoryTable.playerPlatform,
                PlaybackHistoryTable.mediaType,
                PlaybackHistoryTable.streamDecision,
                PlaybackHistoryTable.videoDecision,
                PlaybackHistoryTable.audioDecision,
                PlaybackHistoryTable.hwTranscode,
                PlaybackHistoryTable.librarySectionKey,
            ).map { row ->
                val product = row[PlaybackHistoryTable.playerProduct]
                val playerName = row[PlaybackHistoryTable.playerName]
                UserPlaybackBreakdownRow(
                    clientName = product ?: playerName,
                    playerPlatform = row[PlaybackHistoryTable.playerPlatform],
                    streamDecision = row[PlaybackHistoryTable.streamDecision],
                    hwTranscode = row[PlaybackHistoryTable.hwTranscode],
                    librarySectionKey = row[PlaybackHistoryTable.librarySectionKey],
                    playCount = row[playCountExpr],
                    watchDurationSec = row[watchDurationExpr] ?: 0L,
                    playerProduct = product,
                    playerName = playerName,
                    mediaType = row[PlaybackHistoryTable.mediaType],
                    videoDecision = row[PlaybackHistoryTable.videoDecision],
                    audioDecision = row[PlaybackHistoryTable.audioDecision],
                    serverId = row[PlaybackHistoryTable.serverId],
                )
            }
    }

    override suspend fun summarizeByLibrarySection(
        serverId: String,
    ): Either<MiruError.PersistenceError, Map<String, LibrarySectionPlaySummary>> =
        readDatabase.exposedReadQuery("playback_history_summarize_by_library_section") {
            val sql =
                """
                WITH scoped AS (
                    SELECT
                        CASE WHEN p.media_dim_id IS NOT NULL THEN m.library_section_key
                             ELSE p.library_section_key END AS library_section_key,
                        p.watched_duration_sec,
                        p.started_at_ms,
                        p.stopped_at_ms,
                        p.id,
                        CASE WHEN p.media_dim_id IS NOT NULL THEN m.rating_key ELSE p.rating_key END AS rating_key,
                        CASE WHEN p.media_dim_id IS NOT NULL THEN m.media_type ELSE p.media_type END AS media_type,
                        CASE WHEN p.media_dim_id IS NOT NULL THEN m.title ELSE p.title END AS title,
                        CASE WHEN p.media_dim_id IS NOT NULL THEN m.grandparent_title ELSE p.grandparent_title END AS grandparent_title
                    FROM playback_history p
                    LEFT JOIN history_media_dim m ON m.id = p.media_dim_id
                    WHERE p.server_id = ?
                ),
                filtered AS (
                    SELECT * FROM scoped
                    WHERE library_section_key IS NOT NULL AND library_section_key <> ''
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
        parsedFilters: ParsedPostFilters,
        includePlayerPredicate: Boolean,
        includeSearchPredicate: Boolean,
        includeDecisionPredicate: Boolean,
    ): Op<Boolean> {
        val predicates = mutableListOf<Op<Boolean>>()
        filter.serverId?.let { predicates += PlaybackHistoryTable.serverId eq it }
        filter.userId?.let { predicates += PlaybackHistoryTable.userId eq it }
        filter.userIds?.takeIf { it.isNotEmpty() }?.let { predicates += PlaybackHistoryTable.userId inList it }
        filter.mediaType?.let { predicates += effectiveMediaTypeExpr() eq it }
        filter.librarySectionKey?.let { predicates += effectiveLibrarySectionKeyExpr() eq it }
        if (includeDecisionPredicate) {
            filter.streamDecision?.let { predicates += buildStreamDecisionCondition(it) }
            filter.streamDecisions?.takeIf { it.isNotEmpty() }?.let { decisions ->
                predicates += decisions.map(::buildStreamDecisionCondition).reduce { acc, next -> acc or next }
            }
        }
        filter.fromMs?.let { predicates += PlaybackHistoryTable.stoppedAtMs greaterEq it }
        filter.toMs?.let { predicates += PlaybackHistoryTable.stoppedAtMs lessEq it }
        filter.ratingKeys?.let { predicates += PlaybackHistoryTable.ratingKey inList it }
        filter.librarySectionKeys?.let { predicates += effectiveLibrarySectionKeyExpr() inList it }
        filter.mediaTypes?.let { predicates += effectiveMediaTypeExpr() inList it }
        filter.startedFromMs?.let { predicates += PlaybackHistoryTable.startedAtMs greaterEq it }
        filter.startedBeforeMs?.let { predicates += PlaybackHistoryTable.startedAtMs less it }
        if (includePlayerPredicate) {
            for (playerSet in parsedFilters.playerSets) {
                predicates += NormalizedPlayerExpression inList playerSet.toList()
            }
        }
        if (includeSearchPredicate) {
            filter.q?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                val pattern = LikePattern("%${escapeLikePattern(raw.lowercase())}%", escapeChar = '\\')
                predicates +=
                    (PlaybackHistoryTable.title.lowerCase() like pattern) or
                    (PlaybackHistoryTable.parentTitle.lowerCase() like pattern) or
                    (PlaybackHistoryTable.grandparentTitle.lowerCase() like pattern)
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
                        PlaybackHistoryTable.videoDecision.isNotNull() and
                            (PlaybackHistoryTable.videoDecision.lowerCase() inList DIRECT_STREAM_TRACK_FILTER_VALUES)
                    ) or
                        (PlaybackHistoryTable.videoDecision.isNull() and (PlaybackHistoryTable.mediaType.lowerCase() neq "track"))
                val audioOnlyVideoDirectStream =
                    (PlaybackHistoryTable.streamDecision eq "transcode") and
                        PlaybackHistoryTable.audioDecision.isNotNull() and
                        (PlaybackHistoryTable.audioDecision.lowerCase() eq "transcode") and
                        videoCopiedOrNonTrackNull
                (PlaybackHistoryTable.streamDecision eq "direct_stream") or audioOnlyVideoDirectStream
            }
            "audio_transcode" ->
                (PlaybackHistoryTable.streamDecision eq "transcode") and
                    (PlaybackHistoryTable.mediaType.lowerCase() eq "track") and
                    (
                        PlaybackHistoryTable.videoDecision.isNull() or
                            (PlaybackHistoryTable.videoDecision.lowerCase() neq "transcode")
                    )
            "transcode" -> {
                val notVideoCopyAudioOnly =
                    PlaybackHistoryTable.audioDecision.isNull() or
                        (PlaybackHistoryTable.audioDecision.lowerCase() neq "transcode") or
                        (
                            PlaybackHistoryTable.videoDecision.isNotNull() and
                                (PlaybackHistoryTable.videoDecision.lowerCase() notInList DIRECT_STREAM_TRACK_FILTER_VALUES)
                        ) or
                        (PlaybackHistoryTable.videoDecision.isNull() and (PlaybackHistoryTable.mediaType.lowerCase() eq "track"))
                (PlaybackHistoryTable.streamDecision eq "transcode") and notVideoCopyAudioOnly
            }
            else -> PlaybackHistoryTable.streamDecision eq decision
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
        stmt[PlaybackHistoryTable.mediaType] = record.media.mediaType
        stmt[PlaybackHistoryTable.title] = record.media.title
        stmt[PlaybackHistoryTable.parentTitle] = record.media.parentTitle
        stmt[PlaybackHistoryTable.grandparentTitle] = record.media.grandparentTitle
        stmt[PlaybackHistoryTable.parentIndex] = record.media.parentIndex
        stmt[PlaybackHistoryTable.mediaIndex] = record.media.mediaIndex
        stmt[PlaybackHistoryTable.year] = record.media.year
        stmt[PlaybackHistoryTable.thumbPath] = record.media.thumbPath
        stmt[PlaybackHistoryTable.librarySectionKey] = record.media.librarySectionKey
        stmt[PlaybackHistoryTable.durationMs] = record.media.durationMs
        stmt[PlaybackHistoryTable.viewOffsetMs] = record.viewOffsetMs
        stmt[PlaybackHistoryTable.watchedDurationSec] = record.watchedDurationSec
        stmt[PlaybackHistoryTable.pausedDurationSec] = record.pausedDurationSec
        stmt[PlaybackHistoryTable.completionPercent] = record.completionPercent
        stmt[PlaybackHistoryTable.isWatched] = record.isWatched
        stmt[PlaybackHistoryTable.streamDecision] = record.streamTech.streamDecision
        stmt[PlaybackHistoryTable.videoDecision] = record.streamTech.videoDecision
        stmt[PlaybackHistoryTable.audioDecision] = record.streamTech.audioDecision
        stmt[PlaybackHistoryTable.hwTranscode] = record.streamTech.hwTranscode
        stmt[PlaybackHistoryTable.videoCodec] = record.streamTech.videoCodec
        stmt[PlaybackHistoryTable.audioCodec] = record.streamTech.audioCodec
        stmt[PlaybackHistoryTable.videoResolution] = record.streamTech.videoResolution
        stmt[PlaybackHistoryTable.bandwidthKbps] = record.streamTech.bandwidthKbps
        stmt[PlaybackHistoryTable.transcodeVideoCodec] = record.streamTech.transcodeVideoCodec
        stmt[PlaybackHistoryTable.transcodeAudioCodec] = record.streamTech.transcodeAudioCodec
        stmt[PlaybackHistoryTable.container] = record.streamTech.container
        stmt[PlaybackHistoryTable.transcodeContainer] = record.streamTech.transcodeContainer
        stmt[PlaybackHistoryTable.subtitleDecision] = record.streamTech.subtitleDecision
        stmt[PlaybackHistoryTable.subtitleCodec] = record.streamTech.subtitleCodec
        stmt[PlaybackHistoryTable.transcodeVideoResolution] = record.streamTech.transcodeVideoResolution
        stmt[PlaybackHistoryTable.audioChannels] = record.streamTech.audioChannels
        stmt[PlaybackHistoryTable.transcodeAudioChannels] = record.streamTech.transcodeAudioChannels
        stmt[PlaybackHistoryTable.hdrToneMapped] = record.streamTech.hdrToneMapped
        stmt[PlaybackHistoryTable.serverTranscodeReasons] = record.streamTech.serverTranscodeReasons
        stmt[PlaybackHistoryTable.primaryTranscodeCause] = record.primaryTranscodeCause
        stmt[PlaybackHistoryTable.transcodeCauses] = record.transcodeCauses
        stmt[PlaybackHistoryTable.playerName] = record.player.playerName
        stmt[PlaybackHistoryTable.playerPlatform] = record.player.playerPlatform
        stmt[PlaybackHistoryTable.normalizedPlatform] =
            normalizePlatformKey(
                playerPlatform = record.player.playerPlatform,
                playerProduct = record.player.playerProduct,
                playerName = record.player.playerName,
            )
        stmt[PlaybackHistoryTable.playerProduct] = record.player.playerProduct
        stmt[PlaybackHistoryTable.playerMachineId] = record.player.playerMachineId
        stmt[PlaybackHistoryTable.ipAddress] = record.player.ipAddress
        stmt[PlaybackHistoryTable.location] = record.player.location
        stmt[PlaybackHistoryTable.deviceDimId] = deviceDimId
        stmt[PlaybackHistoryTable.streamProfileDimId] = streamProfileDimId
        stmt[PlaybackHistoryTable.mediaDimId] = mediaDimId
        stmt[PlaybackHistoryTable.startedAtMs] = record.startedAtMs
        stmt[PlaybackHistoryTable.stoppedAtMs] = record.stoppedAtMs
    }
}

private data class MissingDimensionBackfillRow(
    val id: String,
    val deviceKey: HistoryDeviceDimKey,
    val profileKey: HistoryStreamProfileDimKey,
    val mediaKey: HistoryMediaDimKey,
)

private data class MissingMediaDimensionBackfillRow(
    val id: String,
    val mediaKey: HistoryMediaDimKey,
)

private data class UserBreakdownDimAggregate(
    val serverId: String,
    val deviceDimId: Int,
    val streamProfileDimId: Int,
    val librarySectionKey: String?,
    val playCount: Long,
    val watchDurationSec: Long,
)

private object NormalizedPlayerExpression : ExpressionWithColumnType<String>() {
    override val columnType: IColumnType<String> = TextColumnType()

    override fun toQueryBuilder(queryBuilder: QueryBuilder) {
        queryBuilder.append(
            "LOWER(COALESCE(NULLIF(TRIM(playback_history.player_product), ''), " +
                "NULLIF(TRIM(playback_history.player_name), ''), 'Unknown'))",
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

private fun buildTranscodeCauseSqlCondition(
    causes: Set<TranscodeCause>,
    includeNullFallback: Boolean,
): Op<Boolean> {
    val codes = causes.map { it.code }.distinct()
    val secondaryMatch =
        codes
            .map { causeCode ->
                val escaped = escapeLikePattern(causeCode)
                (PlaybackHistoryTable.transcodeCauses eq causeCode) or
                    (PlaybackHistoryTable.transcodeCauses like LikePattern("$escaped,%", escapeChar = '\\')) or
                    (PlaybackHistoryTable.transcodeCauses like LikePattern("%,$escaped", escapeChar = '\\')) or
                    (PlaybackHistoryTable.transcodeCauses like LikePattern("%,$escaped,%", escapeChar = '\\'))
            }.reduce { acc, next -> acc or next }
    val persistedMatch = (PlaybackHistoryTable.primaryTranscodeCause inList codes) or secondaryMatch
    val causeMatch =
        if (includeNullFallback) {
            PlaybackHistoryTable.transcodeCauses.isNull() or persistedMatch
        } else {
            persistedMatch
        }
    return (PlaybackHistoryTable.streamDecision.lowerCase() neq "direct_play") and
        (PlaybackHistoryTable.streamDecision.lowerCase() neq "directplay") and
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
    stmt[PlaybackHistoryTable.streamDecision] = record.streamTech.streamDecision
    stmt[PlaybackHistoryTable.videoDecision] = record.streamTech.videoDecision
    stmt[PlaybackHistoryTable.audioDecision] = record.streamTech.audioDecision
    stmt[PlaybackHistoryTable.hwTranscode] = record.streamTech.hwTranscode
    stmt[PlaybackHistoryTable.videoCodec] = record.streamTech.videoCodec
    stmt[PlaybackHistoryTable.audioCodec] = record.streamTech.audioCodec
    stmt[PlaybackHistoryTable.videoResolution] = record.streamTech.videoResolution
    stmt[PlaybackHistoryTable.bandwidthKbps] = record.streamTech.bandwidthKbps
    stmt[PlaybackHistoryTable.transcodeVideoCodec] = record.streamTech.transcodeVideoCodec
    stmt[PlaybackHistoryTable.transcodeAudioCodec] = record.streamTech.transcodeAudioCodec
    stmt[PlaybackHistoryTable.container] = record.streamTech.container
    stmt[PlaybackHistoryTable.transcodeContainer] = record.streamTech.transcodeContainer
    stmt[PlaybackHistoryTable.subtitleDecision] = record.streamTech.subtitleDecision
    stmt[PlaybackHistoryTable.subtitleCodec] = record.streamTech.subtitleCodec
    stmt[PlaybackHistoryTable.transcodeVideoResolution] = record.streamTech.transcodeVideoResolution
    stmt[PlaybackHistoryTable.audioChannels] = record.streamTech.audioChannels
    stmt[PlaybackHistoryTable.transcodeAudioChannels] = record.streamTech.transcodeAudioChannels
    stmt[PlaybackHistoryTable.hdrToneMapped] = record.streamTech.hdrToneMapped
    stmt[PlaybackHistoryTable.serverTranscodeReasons] = record.streamTech.serverTranscodeReasons
    stmt[PlaybackHistoryTable.primaryTranscodeCause] = record.primaryTranscodeCause
    stmt[PlaybackHistoryTable.transcodeCauses] = record.transcodeCauses
    stmt[PlaybackHistoryTable.playerName] = record.player.playerName
    stmt[PlaybackHistoryTable.playerPlatform] = record.player.playerPlatform
    stmt[PlaybackHistoryTable.normalizedPlatform] =
        normalizePlatformKey(
            playerPlatform = record.player.playerPlatform,
            playerProduct = record.player.playerProduct,
            playerName = record.player.playerName,
        )
    stmt[PlaybackHistoryTable.playerProduct] = record.player.playerProduct
    stmt[PlaybackHistoryTable.playerMachineId] = record.player.playerMachineId
    stmt[PlaybackHistoryTable.ipAddress] = record.player.ipAddress
    stmt[PlaybackHistoryTable.location] = record.player.location
    stmt[PlaybackHistoryTable.deviceDimId] = deviceDimId
    stmt[PlaybackHistoryTable.streamProfileDimId] = streamProfileDimId
    if (updateStartedAt) {
        stmt[PlaybackHistoryTable.startedAtMs] = record.startedAtMs
    }
    stmt[PlaybackHistoryTable.stoppedAtMs] = record.stoppedAtMs
}
