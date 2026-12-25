package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.CanonicalMediaEntityLookupInput
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.ReconcileCandidateRecord
import app.hononeko.miru.persistence.model.SemanticDedupPlayRecord
import app.hononeko.miru.persistence.model.SparseUpgradeCandidateRecord
import arrow.core.Either

/**
 * Narrow read-only CQRS query port dedicated to history importers and post-hoc duplicate reconciliation:
 * semantic deduplication preloading, canonical entity resolution, sparse native play upgrade scanning,
 * streaming reconciliation candidates, and batch preview hydration.
 */
interface ImportHistoryQueryRepository {
    /**
     * Loads compact play windows and canonical `media_entity_id` references for [userIds] (optionally
     * bounded by `stopped_at_ms >= minStoppedAtMs`) to populate an in-memory semantic dedup index.
     */
    suspend fun listSemanticDedupPlays(
        userIds: Set<String>,
        minStoppedAtMs: Long? = null,
    ): Either<MiruError.PersistenceError, List<SemanticDedupPlayRecord>>

    /**
     * Non-mutating batch lookup of existing canonical `media_entity_id` values matching
     * `history_media_dim.media_entity_id` semantics (movie -> movie entity, episode -> show entity,
     * track -> track entity). Unmatched inputs are omitted from the returned map (keyed by input index).
     */
    suspend fun resolveExistingMediaEntityIds(
        inputs: List<CanonicalMediaEntityLookupInput>,
    ): Either<MiruError.PersistenceError, Map<Int, Long>>

    /**
     * Fast partial-indexed count of sparse native plays (`plex-native:` / `jellyfin-native:`) on [serverId].
     */
    suspend fun countSparseNativePlaysByServer(
        serverId: String,
    ): Either<MiruError.PersistenceError, Long>

    /**
     * Loads sparse native upgrade candidates on [serverId] (optionally bounded by `stopped_at_ms >= minStoppedAtMs`)
     * using `idx_playback_history_sparse_native`.
     */
    suspend fun listSparseNativeUpgradeCandidates(
        serverId: String,
        minStoppedAtMs: Long? = null,
    ): Either<MiruError.PersistenceError, List<SparseUpgradeCandidateRecord>>

    /**
     * Streams compact Pass-1 reconciliation candidates for [userIds] (with optional server and UTC time
     * bounds) directly from `readDatabase` using JDBC cursor streaming.
     */
    suspend fun streamReconcileCandidates(
        userIds: Set<String>,
        serverIds: Set<String>? = null,
        sinceMs: Long? = null,
        untilMs: Long? = null,
        onRow: (ReconcileCandidateRecord) -> Unit,
    ): Either<MiruError.PersistenceError, Unit>

    /**
     * Batch-loads full [PlaybackHistoryRecord] details by primary key from `readDatabase` for on-demand
     * reconciliation preview page hydration.
     */
    suspend fun findByIds(
        ids: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, PlaybackHistoryRecord>>
}
