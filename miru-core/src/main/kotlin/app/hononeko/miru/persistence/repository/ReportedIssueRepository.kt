package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.persistence.model.AdminTrackerStatusDecisionOutcome
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueCorrelatedPlayRecord
import app.hononeko.miru.persistence.model.ReportedIssueEntityMetadata
import app.hononeko.miru.persistence.model.ReportedIssueMediaLookupInput
import app.hononeko.miru.persistence.model.ReportedIssueSourceSettingsRecord
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerFilingRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageDirection
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageRecord
import app.hononeko.miru.persistence.model.TrackerFilingAttemptResult
import app.hononeko.miru.persistence.model.TrackerFindAttemptResult
import app.hononeko.miru.persistence.model.TrackerStatusMutationResult
import arrow.core.Either

/**
 * Provider-agnostic persistence port for unified `reported_issues_cache` and
 * `reported_issue_source_status` tables (MRU-296).
 */
@Suppress("TooManyFunctions")
interface ReportedIssueRepository {
    suspend fun findAll(): Either<MiruError.PersistenceError, List<ReportedIssueCacheRecord>>

    /**
     * Loads a targeted candidate superset for cross-source mirror deduplication of [record]
     * (matching [record]'s own `id`, compatible `mediaType` + shared media IDs, or mirror external IDs).
     */
    suspend fun findMirrorCandidates(
        record: ReportedIssueCacheRecord,
    ): Either<MiruError.PersistenceError, List<ReportedIssueCacheRecord>> = findAll()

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
     * Atomically checks the `(sourceType, sourceInstanceId, filingRef)` fence and either:
     * - returns [TrackerFilingAttemptResult.Settled] when already fenced as `SETTLED` (never clobbering it),
     * - returns [TrackerFilingAttemptResult.Existing] when already filed or matching [candidateIssue]'s external key, or
     * - inserts [candidateIssue] and claims the filing as `FILED`, returning [TrackerFilingAttemptResult.Created].
     */
    suspend fun fileTrackerIssue(
        filing: ReportedIssueTrackerFilingRecord,
        candidateIssue: ReportedIssueCacheRecord,
    ): Either<MiruError.PersistenceError, TrackerFilingAttemptResult> =
        Either.Right(TrackerFilingAttemptResult.Created(candidateIssue, filing.copy(issueId = candidateIssue.id)))

    /**
     * Atomically resolves [filingRef] (or matching tracker-managed [siloIssueId]) or records a
     * `SETTLED` fence if absent. Never returns `Found` when [filingRef] is already `SETTLED`.
     */
    @Suppress("LongParameterList")
    suspend fun settleOrFindTrackerFiling(
        sourceType: String,
        sourceInstanceId: String,
        serverId: String?,
        filingRef: String,
        siloIssueId: String?,
        nowMs: Long,
    ): Either<MiruError.PersistenceError, TrackerFindAttemptResult> =
        Either.Right(
            TrackerFindAttemptResult.NotFound(
                ReportedIssueTrackerFilingRecord(
                    sourceType = sourceType,
                    sourceInstanceId = sourceInstanceId,
                    serverId = serverId,
                    filingRef = filingRef,
                    siloIssueId = siloIssueId,
                    state = app.hononeko.miru.persistence.model.ReportedIssueTrackerFilingState.SETTLED,
                    settledAtMs = nowMs,
                    createdAtMs = nowMs,
                ),
            ),
        )

    /**
     * Targeted timestamp bump for `PostMessage` / reply paths so concurrent status/generation
     * updates on `reported_issues_cache` are never overwritten by a stale full-row snapshot.
     */
    suspend fun touchIssueUpdatedAt(
        issueId: String,
        updatedAtMs: Long,
        syncedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> = Either.Right(true)

    /**
     * Atomically locks [issueId], verifies `trackerManaged == true` and valid state transition to
     * [nextStatus], updates status/resolutionNote/resolvedAtMs/activity, and returns the outcome.
     */
    @Suppress("LongParameterList")
    suspend fun applyAdminTrackerStatusDecision(
        issueId: String,
        nextStatus: CanonicalIssueStatus,
        resolutionNote: String?,
        authorLabel: String,
        activityId: String,
        nowMs: Long,
    ): Either<MiruError.PersistenceError, AdminTrackerStatusDecisionOutcome> =
        Either.Right(AdminTrackerStatusDecisionOutcome.NotFound)

    /**
     * Atomically applies a tracker status change only when [generation] is strictly greater than
     * the persisted `status_generation` (or when `generation == 0`, no generation was accepted yet,
     * and no local admin status mutation has occurred).
     * Returns [TrackerStatusMutationResult] with pre-lock [TrackerStatusMutationResult.previousStatus]
     * and whether the update was applied, or `null` when no issue with [issueId] exists for
     * `(sourceType, sourceInstanceId)`.
     */
    @Suppress("LongParameterList")
    suspend fun applyTrackerStatusGeneration(
        sourceType: String,
        sourceInstanceId: String,
        issueId: String,
        status: CanonicalIssueStatus,
        generation: Long,
        updatedAtMs: Long,
        resolvedAtMs: Long?,
    ): Either<MiruError.PersistenceError, TrackerStatusMutationResult?> = Either.Right(null)

    suspend fun findTrackerMessageBySiloId(
        issueId: String,
        siloMessageId: String,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerMessageRecord?> = Either.Right(null)

    suspend fun insertTrackerMessage(
        message: ReportedIssueTrackerMessageRecord,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerMessageRecord> = Either.Right(message)

    /**
     * Atomically inserts [message], returning `(persisted, true)` on insert or `(existing, false)`
     * when a concurrent delivery already inserted the same `(issueId, siloMessageId)`.
     */
    suspend fun insertOrGetTrackerMessage(
        message: ReportedIssueTrackerMessageRecord,
    ): Either<MiruError.PersistenceError, Pair<ReportedIssueTrackerMessageRecord, Boolean>> =
        insertTrackerMessage(message).map { it to true }

    suspend fun getMaxTrackerMessageCursorId(issueId: String): Either<MiruError.PersistenceError, Long?> = Either.Right(null)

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
