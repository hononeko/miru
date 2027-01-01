package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueCorrelatedPlayRecord
import app.hononeko.miru.persistence.model.ReportedIssueEntityMetadata
import app.hononeko.miru.persistence.model.ReportedIssueMediaLookupInput
import app.hononeko.miru.persistence.model.ReportedIssueSourceSettingsRecord
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerFilingRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageDirection
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageRecord
import arrow.core.Either

/**
 * Provider-agnostic persistence port for unified `reported_issues_cache` and
 * `reported_issue_source_status` tables (MRU-296).
 */
@Suppress("TooManyFunctions")
interface ReportedIssueRepository {
    suspend fun findAll(): Either<MiruError.PersistenceError, List<ReportedIssueCacheRecord>>

    suspend fun findById(id: String): Either<MiruError.PersistenceError, ReportedIssueCacheRecord?>

    suspend fun findByExternalKey(
        sourceType: String,
        sourceInstanceId: String,
        externalIssueId: String,
    ): Either<MiruError.PersistenceError, ReportedIssueCacheRecord?>

    /**
     * Upserts all [records] keyed by `(sourceType, sourceInstanceId, externalIssueId)`,
     * preserving existing `id` and `firstSeenAtMs` values across syncs.
     */
    suspend fun upsertBatch(records: Collection<ReportedIssueCacheRecord>): Either<MiruError.PersistenceError, Int>

    /**
     * Upserts a single [record] keyed by `(sourceType, sourceInstanceId, externalIssueId)`,
     * returning the effective persisted record (with preserved `id` and `firstSeenAtMs`).
     */
    suspend fun upsertOne(record: ReportedIssueCacheRecord): Either<MiruError.PersistenceError, ReportedIssueCacheRecord>

    suspend fun deleteById(id: String): Either<MiruError.PersistenceError, Boolean>

    suspend fun pruneNotInForSource(
        sourceType: String,
        sourceInstanceId: String,
        activeExternalIds: Set<String>,
    ): Either<MiruError.PersistenceError, Int>

    suspend fun deleteBySourceType(sourceType: String): Either<MiruError.PersistenceError, Int>

    suspend fun count(): Either<MiruError.PersistenceError, Long>

    suspend fun countBySourceType(sourceType: String): Either<MiruError.PersistenceError, Long> = Either.Right(0L)

    suspend fun countBySource(): Either<MiruError.PersistenceError, Map<Pair<String, String>, Long>> =
        Either.Right(emptyMap())

    suspend fun findAllSourceStatuses(): Either<MiruError.PersistenceError, List<ReportedIssueSourceStatusRecord>>

    suspend fun findSourceStatus(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, ReportedIssueSourceStatusRecord?>

    suspend fun upsertSourceStatus(
        status: ReportedIssueSourceStatusRecord,
    ): Either<MiruError.PersistenceError, ReportedIssueSourceStatusRecord>

    suspend fun deleteSourceStatus(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean>

    suspend fun deleteSourceStatusesByType(sourceType: String): Either<MiruError.PersistenceError, Int>

    suspend fun findAllSourceSettings(): Either<MiruError.PersistenceError, List<ReportedIssueSourceSettingsRecord>> =
        Either.Right(emptyList())

    suspend fun findSourceSettings(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, ReportedIssueSourceSettingsRecord?> = Either.Right(null)

    suspend fun upsertSourceSettings(
        settings: ReportedIssueSourceSettingsRecord,
    ): Either<MiruError.PersistenceError, ReportedIssueSourceSettingsRecord> = Either.Right(settings)

    suspend fun deleteSourceSettings(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean> = Either.Right(false)

    suspend fun clearBaselineRequired(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean> = Either.Right(false)

    /**
     * Batch-loads lightweight title, year, live server/ratingKey, and thumbPath from `media_entities`
     * for [entityIds] with zero N+1 upstream calls.
     */
    suspend fun resolveMediaMetadataForEntities(
        entityIds: Collection<Long>,
    ): Either<MiruError.PersistenceError, Map<Long, ReportedIssueEntityMetadata>>

    /**
     * Finds `playback_history` plays correlated to [issue] by exact `playback_session_id` and/or
     * by the matched reporter (`issue.miruUserId` + [linkedMediaUserIds]) on the same
     * `media_entity_id` within a bounded window prior to `issue.reportedAtMs`.
     */
    suspend fun findCorrelatedPlays(
        issue: ReportedIssueCacheRecord,
        linkedMediaUserIds: Set<String> = emptySet(),
        limit: Int = DEFAULT_CORRELATED_PLAYS_LIMIT,
    ): Either<MiruError.PersistenceError, List<ReportedIssueCorrelatedPlayRecord>>

    /**
     * Finds cached `OPEN` reported issues associated with a media item (or parent show for
     * seasons/episodes).
     */
    suspend fun findOpenIssuesForMedia(
        input: ReportedIssueMediaLookupInput,
    ): Either<MiruError.PersistenceError, List<ReportedIssueCacheRecord>>

    // --- Native issue_tracker.v1 filing, monotonic generation, and message relay ports (MRU-380) ---

    suspend fun findByIdsForSource(
        sourceType: String,
        sourceInstanceId: String,
        ids: Collection<String>,
    ): Either<MiruError.PersistenceError, List<ReportedIssueCacheRecord>> = Either.Right(emptyList())

    suspend fun findByFilingRef(
        sourceType: String,
        sourceInstanceId: String,
        filingRef: String,
    ): Either<MiruError.PersistenceError, ReportedIssueCacheRecord?> = Either.Right(null)

    suspend fun findTrackerFiling(
        sourceType: String,
        sourceInstanceId: String,
        filingRef: String,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerFilingRecord?> = Either.Right(null)

    suspend fun upsertTrackerFiling(
        filing: ReportedIssueTrackerFilingRecord,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerFilingRecord> = Either.Right(filing)

    /**
     * Atomically applies a tracker status change only when [generation] is strictly greater than
     * the persisted `status_generation` (or when `generation == 0` and no generation was accepted yet).
     * Returns the resulting persisted record (unchanged if [generation] is stale/already accepted),
     * or `null` when no issue with [issueId] exists for `(sourceType, sourceInstanceId)`.
     */
    suspend fun applyTrackerStatusGeneration(
        sourceType: String,
        sourceInstanceId: String,
        issueId: String,
        status: CanonicalIssueStatus,
        generation: Long,
        updatedAtMs: Long,
        resolvedAtMs: Long?,
    ): Either<MiruError.PersistenceError, ReportedIssueCacheRecord?> = Either.Right(null)

    suspend fun findTrackerMessageBySiloId(
        issueId: String,
        siloMessageId: String,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerMessageRecord?> = Either.Right(null)

    suspend fun insertTrackerMessage(
        message: ReportedIssueTrackerMessageRecord,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerMessageRecord> = Either.Right(message)

    suspend fun findTrackerMessagesAfterCursor(
        issueId: String,
        afterCursorId: Long,
        limit: Int,
        direction: ReportedIssueTrackerMessageDirection? = null,
    ): Either<MiruError.PersistenceError, List<ReportedIssueTrackerMessageRecord>> = Either.Right(emptyList())

    suspend fun findTrackerMessagesForIssue(
        issueId: String,
    ): Either<MiruError.PersistenceError, List<ReportedIssueTrackerMessageRecord>> = Either.Right(emptyList())

    companion object {
        const val DEFAULT_CORRELATED_PLAYS_LIMIT = 10
    }
}
