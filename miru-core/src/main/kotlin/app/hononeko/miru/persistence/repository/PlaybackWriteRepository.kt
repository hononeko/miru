package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.DEFAULT_ROLLUP_REBUILD_CHUNK_ROWS
import app.hononeko.miru.persistence.model.DuplicateRemovalSpec
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryUpgrade
import app.hononeko.miru.persistence.model.RollupReconcileSummary
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.buildFinalizedHistoryRecord
import app.hononeko.miru.persistence.model.mergeHistoryCandidate
import arrow.core.Either
import arrow.core.raise.either
import java.util.UUID

const val PLAYBACK_MILLIS_PER_SECOND = 1_000L
private const val TRACK_MIN_PLAY_DURATION_SECONDS = 30
private const val TRACK_COMPLETED_MIN_DURATION_SECONDS = 10

fun canMergeFinalizedCandidate(
    candidate: PlaybackHistoryRecord,
    request: SessionFinalizationRequest,
): Boolean {
    val mediaType = request.session.media.mediaType
    if (MediaPlaybackSemantics.isTrack(mediaType)) {
        // Repeating a finished music track back-to-back is a new play, not a paused-session resume.
        return !candidate.isWatched
    }
    if (MediaPlaybackSemantics.isLiveTv(mediaType)) {
        // Do not merge distinct EPG programs on the same channel; merge brief reconnects on the same program.
        return candidate.media.title.trim().equals(request.session.media.title.trim(), ignoreCase = true)
    }
    return true
}

fun meetsMinPlayDuration(
    mediaType: String,
    watchedDurationSec: Int,
    isWatched: Boolean,
    minPlayDurationSeconds: Int,
): Boolean {
    val minSec = minPlayDurationSeconds.coerceAtLeast(0)
    if (watchedDurationSec >= minSec) return true
    if (!mediaType.equals("track", ignoreCase = true)) return false
    val trackMinSec = minOf(minSec, TRACK_MIN_PLAY_DURATION_SECONDS)
    if (watchedDurationSec >= trackMinSec) return true
    val completedTrackMinSec = minOf(minSec, TRACK_COMPLETED_MIN_DURATION_SECONDS)
    return isWatched && watchedDurationSec >= completedTrackMinSec
}

fun meetsMinPlayDuration(request: SessionFinalizationRequest): Boolean =
    meetsMinPlayDuration(
        mediaType = request.session.media.mediaType,
        watchedDurationSec = request.watchedDurationSec,
        isWatched = request.isWatched,
        minPlayDurationSeconds = request.minPlayDurationSeconds,
    )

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

    /**
     * Fast `LIMIT 1` check for whether [serverId] already has any rows in `playback_history`.
     * Defaults to `true` (safe conservative fallback) so test fakes keep prechecks enabled.
     */
    suspend fun hasAnyForServer(serverId: String): Either<MiruError.PersistenceError, Boolean> = Either.Right(true)


    suspend fun findLatestMergeCandidate(
        serverId: String,
        userId: String,
        ratingKey: String,
        minStoppedAtMs: Long,
        playerMachineId: String? = null,
    ): Either<MiruError.PersistenceError, PlaybackHistoryRecord?>

    suspend fun updateMergedSession(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean>

    /**
     * Atomically upgrades existing same-server sparse native plays (`plex-native:` / `jellyfin-native:`)
     * in place with richer telemetry and replaces `external_import_key`, maintaining all 9 write-through
     * stats rollup tables and `stats_rollup_state` in the same transaction (ADR-005).
     */
    suspend fun upgradeSparseBatch(
        upgrades: List<PlaybackHistoryUpgrade>,
    ): Either<MiruError.PersistenceError, Int> = Either.Right(0)

    /**
     * Atomically removes duplicate plays whose paired `keeperId` still exists in `playback_history`
     * (and is not itself being removed), subtracting write-through deltas from all 9 rollup tables and
     * updating `stats_rollup_state` in the same transaction (ADR-005).
     */
    suspend fun deleteDuplicatesBatch(
        removals: List<DuplicateRemovalSpec>,
    ): Either<MiruError.PersistenceError, Int> = Either.Right(0)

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
                val minStoppedAtMs = record.startedAtMs - request.resumeMergeWindowSeconds * PLAYBACK_MILLIS_PER_SECOND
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
                    updateMergedSession(merged).map {}.bind()
                    return@either SessionFinalizationOutcome.Merged(merged, wasPreviouslyWatched)
                }
            }
            if (!meetsMinPlayDuration(request)) {
                return@either SessionFinalizationOutcome.BelowMinDuration
            }
            val historyRecord = buildFinalizedHistoryRecord(request, historyIdGenerator())
            insert(historyRecord).map {}.bind()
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
        chunkSize: Int = DEFAULT_ROLLUP_REBUILD_CHUNK_ROWS,
        interChunkDelayMs: Long = 0L,
    ): Either<MiruError.PersistenceError, RollupReconcileSummary> = Either.Right(RollupReconcileSummary(rebuilt = false))
}
