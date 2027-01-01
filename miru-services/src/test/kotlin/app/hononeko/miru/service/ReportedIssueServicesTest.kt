package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalActorRef
import app.hononeko.miru.canonical.CanonicalExternalIds
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.canonical.CanonicalMirrorRef
import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.canonical.CanonicalUnconfiguredSource
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.issues.CanonicalIssueActivity
import app.hononeko.miru.issues.CanonicalIssueCapabilities
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueFile
import app.hononeko.miru.issues.CanonicalIssuePlaybackContext
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueReport
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.issues.CanonicalIssueSourceStatus
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.issues.CanonicalIssueTarget
import app.hononeko.miru.issues.CanonicalMediaIssue
import app.hononeko.miru.issues.CanonicalMediaIssueDetail
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.persistence.model.AdminTrackerStatusDecisionOutcome
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueCorrelatedPlayRecord
import app.hononeko.miru.persistence.model.ReportedIssueEntityMetadata
import app.hononeko.miru.persistence.model.ReportedIssueMediaLookupInput
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerFilingRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerFilingState
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageDirection
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageRecord
import app.hononeko.miru.persistence.model.TrackerFilingAttemptResult
import app.hononeko.miru.persistence.model.TrackerFindAttemptResult
import app.hononeko.miru.persistence.model.TrackerStatusMutationResult
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.ReportedIssueRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.webhook.RecordingWebhookEmitter
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

internal class InMemoryReportedIssueRepository(
    private val entityMeta: Map<Long, ReportedIssueEntityMetadata> = emptyMap(),
    private val correlatedPlays: List<ReportedIssueCorrelatedPlayRecord> = emptyList(),
) : ReportedIssueRepository {
    val records = LinkedHashMap<String, ReportedIssueCacheRecord>()
    val statuses = LinkedHashMap<Pair<String, String>, ReportedIssueSourceStatusRecord>()
    val filings = LinkedHashMap<Triple<String, String, String>, ReportedIssueTrackerFilingRecord>()
    val trackerMessages = mutableListOf<ReportedIssueTrackerMessageRecord>()
    private var nextCursor = 1L
    var lastCorrelatedIssue: ReportedIssueCacheRecord? = null

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<ReportedIssueCacheRecord>> =
        records.values.sortedByDescending { it.reportedAtMs }.right()

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, ReportedIssueCacheRecord?> =
        records[id].right()

    override suspend fun findByExternalKey(
        sourceType: String,
        sourceInstanceId: String,
        externalIssueId: String,
    ): Either<MiruError.PersistenceError, ReportedIssueCacheRecord?> =
        records.values
            .firstOrNull {
                it.sourceType.equals(sourceType, ignoreCase = true) &&
                    it.sourceInstanceId == sourceInstanceId &&
                    it.externalIssueId == externalIssueId
            }.right()

    override suspend fun upsertBatch(records: Collection<ReportedIssueCacheRecord>): Either<MiruError.PersistenceError, Int> {
        records.forEach { upsertOne(it) }
        return records.size.right()
    }

    override suspend fun upsertOne(record: ReportedIssueCacheRecord): Either<MiruError.PersistenceError, ReportedIssueCacheRecord> {
        val normType = record.sourceType.trim().lowercase(Locale.ROOT)
        val existing =
            records.values.firstOrNull {
                it.sourceType.equals(normType, ignoreCase = true) &&
                    it.sourceInstanceId == record.sourceInstanceId &&
                    it.externalIssueId == record.externalIssueId
            }
        val effective =
            if (existing != null) {
                if (existing.trackerManaged) {
                    record.copy(
                        id = existing.id,
                        sourceType = normType,
                        firstSeenAtMs = existing.firstSeenAtMs,
                        status = existing.status,
                        resolvedAtMs = existing.resolvedAtMs,
                        resolutionNote = existing.resolutionNote,
                        statusGeneration = maxOf(existing.statusGeneration, record.statusGeneration),
                        filingRef = existing.filingRef ?: record.filingRef,
                        trackerManaged = true,
                        updatedAtMs = maxOf(existing.updatedAtMs, record.updatedAtMs),
                        syncedAtMs = maxOf(existing.syncedAtMs, record.syncedAtMs),
                    )
                } else {
                    record.copy(id = existing.id, sourceType = normType, firstSeenAtMs = existing.firstSeenAtMs)
                }
            } else {
                record.copy(sourceType = normType)
            }
        records[effective.id] = effective
        return effective.right()
    }

    override suspend fun deleteById(id: String): Either<MiruError.PersistenceError, Boolean> =
        (records.remove(id) != null).right()

    override suspend fun pruneNotInForSource(
        sourceType: String,
        sourceInstanceId: String,
        activeExternalIds: Set<String>,
    ): Either<MiruError.PersistenceError, Int> {
        val normType = sourceType.trim().lowercase(Locale.ROOT)
        val toRemove =
            records.values
                .filter {
                    it.sourceType.equals(normType, ignoreCase = true) &&
                        it.sourceInstanceId == sourceInstanceId &&
                        !it.trackerManaged &&
                        it.externalIssueId !in activeExternalIds
                }.map { it.id }
        toRemove.forEach { records.remove(it) }
        return toRemove.size.right()
    }

    override suspend fun deleteBySourceType(sourceType: String): Either<MiruError.PersistenceError, Int> {
        val normType = sourceType.trim().lowercase(Locale.ROOT)
        val toRemove = records.values.filter { it.sourceType.equals(normType, ignoreCase = true) }.map { it.id }
        toRemove.forEach { records.remove(it) }
        return toRemove.size.right()
    }

    override suspend fun count(): Either<MiruError.PersistenceError, Long> = records.size.toLong().right()

    override suspend fun findAllSourceStatuses(): Either<MiruError.PersistenceError, List<ReportedIssueSourceStatusRecord>> =
        statuses.values.toList().right()

    override suspend fun findSourceStatus(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, ReportedIssueSourceStatusRecord?> =
        statuses[sourceType.trim().lowercase(Locale.ROOT) to sourceInstanceId].right()

    override suspend fun upsertSourceStatus(
        status: ReportedIssueSourceStatusRecord,
    ): Either<MiruError.PersistenceError, ReportedIssueSourceStatusRecord> {
        val normalized = status.copy(sourceType = status.sourceType.trim().lowercase(Locale.ROOT))
        statuses[normalized.sourceType to normalized.sourceInstanceId] = normalized
        return normalized.right()
    }

    override suspend fun deleteSourceStatus(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean> =
        (statuses.remove(sourceType.trim().lowercase(Locale.ROOT) to sourceInstanceId) != null).right()

    override suspend fun deleteSourceStatusesByType(sourceType: String): Either<MiruError.PersistenceError, Int> {
        val normType = sourceType.trim().lowercase(Locale.ROOT)
        val keys = statuses.keys.filter { it.first == normType }
        keys.forEach { statuses.remove(it) }
        return keys.size.right()
    }

    override suspend fun resolveMediaMetadataForEntities(
        entityIds: Collection<Long>,
    ): Either<MiruError.PersistenceError, Map<Long, ReportedIssueEntityMetadata>> =
        entityMeta.filterKeys { it in entityIds }.right()

    override suspend fun findCorrelatedPlays(
        issue: ReportedIssueCacheRecord,
        linkedMediaUserIds: Set<String>,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<ReportedIssueCorrelatedPlayRecord>> {
        lastCorrelatedIssue = issue
        return correlatedPlays.take(limit).right()
    }

    override suspend fun findOpenIssuesForMedia(
        input: ReportedIssueMediaLookupInput,
    ): Either<MiruError.PersistenceError, List<ReportedIssueCacheRecord>> {
        val activeSources = input.activeSources
        val trackerOnlySources = input.trackerOnlySources
        return records.values
            .filter { issue ->
                val key = issue.sourceType.lowercase(Locale.ROOT) to issue.sourceInstanceId
                val inScope =
                    (activeSources == null && trackerOnlySources.isEmpty()) ||
                        (activeSources != null && key in activeSources) ||
                        (key in trackerOnlySources && issue.trackerManaged)
                (input.includeNonOpen || issue.status == CanonicalIssueStatus.OPEN) &&
                    inScope &&
                    (
                        (input.liveTmdbId != null && issue.tmdbId == input.liveTmdbId) ||
                            (input.rootRatingKey != null && issue.sourceContentId == input.rootRatingKey)
                    )
            }.right()
    }

    override suspend fun findByIdsForSource(
        sourceType: String,
        sourceInstanceId: String,
        ids: Collection<String>,
    ): Either<MiruError.PersistenceError, List<ReportedIssueCacheRecord>> {
        val normType = sourceType.trim().lowercase(Locale.ROOT)
        val wanted = ids.toSet()
        return records.values
            .filter { it.sourceType == normType && it.sourceInstanceId == sourceInstanceId && it.id in wanted }
            .right()
    }

    override suspend fun findByFilingRef(
        sourceType: String,
        sourceInstanceId: String,
        filingRef: String,
    ): Either<MiruError.PersistenceError, ReportedIssueCacheRecord?> {
        val normType = sourceType.trim().lowercase(Locale.ROOT)
        return records.values
            .firstOrNull {
                it.sourceType == normType && it.sourceInstanceId == sourceInstanceId && it.filingRef == filingRef
            }.right()
    }

    override suspend fun findTrackerFiling(
        sourceType: String,
        sourceInstanceId: String,
        filingRef: String,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerFilingRecord?> {
        val normType = sourceType.trim().lowercase(Locale.ROOT)
        return filings[Triple(normType, sourceInstanceId, filingRef)].right()
    }

    override suspend fun upsertTrackerFiling(
        filing: ReportedIssueTrackerFilingRecord,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerFilingRecord> {
        val normType = filing.sourceType.trim().lowercase(Locale.ROOT)
        val normalized = filing.copy(sourceType = normType)
        filings[Triple(normType, filing.sourceInstanceId, filing.filingRef)] = normalized
        return normalized.right()
    }

    override suspend fun fileTrackerIssue(
        filing: ReportedIssueTrackerFilingRecord,
        candidateIssue: ReportedIssueCacheRecord,
    ): Either<MiruError.PersistenceError, TrackerFilingAttemptResult> {
        val normType = filing.sourceType.trim().lowercase(Locale.ROOT)
        val key = Triple(normType, filing.sourceInstanceId, filing.filingRef)
        val existingFiling = filings[key]
        if (existingFiling != null) {
            if (existingFiling.state == ReportedIssueTrackerFilingState.SETTLED) {
                return TrackerFilingAttemptResult.Settled(existingFiling).right()
            }
            val linked =
                existingFiling.issueId?.let { records[it] }
                    ?: records.values.firstOrNull {
                        it.sourceType == normType &&
                            it.sourceInstanceId == filing.sourceInstanceId &&
                            (it.filingRef == filing.filingRef || it.externalIssueId == candidateIssue.externalIssueId)
                    }
            if (linked != null) {
                return TrackerFilingAttemptResult.Existing(linked, existingFiling.copy(issueId = linked.id)).right()
            }
        }
        val existingByExt =
            records.values.firstOrNull {
                it.sourceType == normType &&
                    it.sourceInstanceId == filing.sourceInstanceId &&
                    it.externalIssueId == candidateIssue.externalIssueId
            }
        if (existingByExt != null) {
            val updated =
                existingByExt.copy(
                    filingRef = existingByExt.filingRef ?: filing.filingRef,
                    trackerManaged = true,
                    syncedAtMs = candidateIssue.syncedAtMs,
                )
            records[updated.id] = updated
            val savedFiling =
                filing.copy(
                    sourceType = normType,
                    issueId = updated.id,
                    state = ReportedIssueTrackerFilingState.FILED,
                    settledAtMs = null,
                )
            filings[key] = savedFiling
            return TrackerFilingAttemptResult.Existing(updated, savedFiling).right()
        }
        val saved = upsertOne(candidateIssue.copy(sourceType = normType)).fold({ return Either.Left(it) }, { it })
        val savedFiling =
            filing.copy(
                sourceType = normType,
                issueId = saved.id,
                state = ReportedIssueTrackerFilingState.FILED,
                settledAtMs = null,
            )
        filings[key] = savedFiling
        return TrackerFilingAttemptResult.Created(saved, savedFiling).right()
    }

    override suspend fun settleOrFindTrackerFiling(
        sourceType: String,
        sourceInstanceId: String,
        serverId: String?,
        filingRef: String,
        siloIssueId: String?,
        nowMs: Long,
    ): Either<MiruError.PersistenceError, TrackerFindAttemptResult> {
        val normType = sourceType.trim().lowercase(Locale.ROOT)
        val key = Triple(normType, sourceInstanceId, filingRef)
        val existingFiling = filings[key]
        if (existingFiling != null) {
            if (existingFiling.state == ReportedIssueTrackerFilingState.SETTLED) {
                return TrackerFindAttemptResult.NotFound(existingFiling).right()
            }
            val found =
                existingFiling.issueId?.let { records[it] }
                    ?: records.values.firstOrNull {
                        it.sourceType == normType && it.sourceInstanceId == sourceInstanceId && it.filingRef == filingRef
                    }
            return if (found != null) {
                TrackerFindAttemptResult.Found(found, existingFiling.copy(issueId = found.id)).right()
            } else {
                TrackerFindAttemptResult.NotFound(existingFiling).right()
            }
        }
        val byRef =
            records.values.firstOrNull {
                it.sourceType == normType && it.sourceInstanceId == sourceInstanceId && it.filingRef == filingRef
            }
        if (byRef != null) {
            val filed =
                ReportedIssueTrackerFilingRecord(
                    sourceType = normType,
                    sourceInstanceId = sourceInstanceId,
                    serverId = serverId,
                    filingRef = filingRef,
                    issueId = byRef.id,
                    siloIssueId = byRef.externalIssueId,
                    state = ReportedIssueTrackerFilingState.FILED,
                    settledAtMs = null,
                    createdAtMs = nowMs,
                )
            filings[key] = filed
            return TrackerFindAttemptResult.Found(byRef, filed).right()
        }
        val settled =
            ReportedIssueTrackerFilingRecord(
                sourceType = normType,
                sourceInstanceId = sourceInstanceId,
                serverId = serverId,
                filingRef = filingRef,
                issueId = null,
                siloIssueId = siloIssueId,
                state = ReportedIssueTrackerFilingState.SETTLED,
                settledAtMs = nowMs,
                createdAtMs = nowMs,
            )
        filings[key] = settled
        return TrackerFindAttemptResult.NotFound(settled).right()
    }

    override suspend fun touchIssueUpdatedAt(
        issueId: String,
        updatedAtMs: Long,
        syncedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> {
        val existing = records[issueId] ?: return false.right()
        records[issueId] =
            existing.copy(
                updatedAtMs = maxOf(existing.updatedAtMs, updatedAtMs),
                syncedAtMs = syncedAtMs,
            )
        return true.right()
    }

    override suspend fun applyAdminTrackerStatusDecision(
        issueId: String,
        nextStatus: CanonicalIssueStatus,
        resolutionNote: String?,
        authorLabel: String,
        activityId: String,
        nowMs: Long,
    ): Either<MiruError.PersistenceError, AdminTrackerStatusDecisionOutcome> {
        val existing = records[issueId] ?: return AdminTrackerStatusDecisionOutcome.NotFound.right()
        if (!existing.trackerManaged) return AdminTrackerStatusDecisionOutcome.NotTrackerManaged.right()
        val validTransition =
            when (nextStatus) {
                CanonicalIssueStatus.RESOLVED, CanonicalIssueStatus.DISMISSED -> existing.status == CanonicalIssueStatus.OPEN
                CanonicalIssueStatus.OPEN -> existing.status != CanonicalIssueStatus.OPEN
            }
        if (!validTransition) return AdminTrackerStatusDecisionOutcome.InvalidTransition(existing.status).right()
        val activityEntry =
            CanonicalIssueActivity(
                id = activityId,
                kind = "status_change",
                audience = "reporter",
                authorRole = "admin",
                authorName = authorLabel,
                body = resolutionNote.orEmpty(),
                statusFrom = existing.status.name.lowercase(Locale.ROOT),
                statusTo = nextStatus.name.lowercase(Locale.ROOT),
                createdAtMs = nowMs,
            )
        val updated =
            existing.copy(
                status = nextStatus,
                resolutionNote = if (nextStatus == CanonicalIssueStatus.OPEN) null else resolutionNote,
                resolvedAtMs = if (nextStatus == CanonicalIssueStatus.OPEN) null else nowMs,
                updatedAtMs = maxOf(existing.updatedAtMs, nowMs),
                syncedAtMs = maxOf(existing.syncedAtMs, nowMs),
                detail =
                    existing.detail.copy(
                        detailFetched = true,
                        activity = existing.detail.activity + activityEntry,
                    ),
            )
        records[issueId] = updated
        return AdminTrackerStatusDecisionOutcome.Applied(existing.status, updated).right()
    }

    override suspend fun applyTrackerStatusGeneration(
        sourceType: String,
        sourceInstanceId: String,
        issueId: String,
        status: CanonicalIssueStatus,
        generation: Long,
        updatedAtMs: Long,
        resolvedAtMs: Long?,
    ): Either<MiruError.PersistenceError, TrackerStatusMutationResult?> {
        val normType = sourceType.trim().lowercase(Locale.ROOT)
        val existing =
            records[issueId]?.takeIf { it.sourceType == normType && it.sourceInstanceId == sourceInstanceId }
                ?: return null.right()
        val hasLocalAdminMutation =
            existing.detail.activity.any { it.kind == "status_change" && it.authorRole == "admin" }
        val shouldApply =
            generation > existing.statusGeneration ||
                (generation == 0L && existing.statusGeneration == 0L && !hasLocalAdminMutation)
        if (!shouldApply) {
            return TrackerStatusMutationResult(existing, existing.status, applied = false).right()
        }
        val effectiveStatus =
            if (status == CanonicalIssueStatus.RESOLVED && existing.status == CanonicalIssueStatus.DISMISSED) {
                CanonicalIssueStatus.DISMISSED
            } else {
                status
            }
        val updated =
            existing.copy(
                status = effectiveStatus,
                statusGeneration = maxOf(existing.statusGeneration, generation),
                updatedAtMs = maxOf(existing.updatedAtMs, updatedAtMs),
                resolutionNote = if (effectiveStatus == CanonicalIssueStatus.OPEN) null else existing.resolutionNote,
                resolvedAtMs =
                    if (effectiveStatus == CanonicalIssueStatus.OPEN) {
                        null
                    } else {
                        existing.resolvedAtMs ?: resolvedAtMs ?: updatedAtMs
                    },
                syncedAtMs = maxOf(existing.syncedAtMs, updatedAtMs),
                trackerManaged = true,
            )
        records[issueId] = updated
        return TrackerStatusMutationResult(updated, existing.status, applied = true).right()
    }

    override suspend fun findTrackerMessageBySiloId(
        issueId: String,
        siloMessageId: String,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerMessageRecord?> =
        trackerMessages.firstOrNull { it.issueId == issueId && it.siloMessageId == siloMessageId }.right()

    override suspend fun insertTrackerMessage(
        message: ReportedIssueTrackerMessageRecord,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerMessageRecord> {
        val assigned = message.copy(cursorId = nextCursor++)
        trackerMessages += assigned
        return assigned.right()
    }

    override suspend fun insertOrGetTrackerMessage(
        message: ReportedIssueTrackerMessageRecord,
    ): Either<MiruError.PersistenceError, Pair<ReportedIssueTrackerMessageRecord, Boolean>> {
        val siloId = message.siloMessageId?.trim()?.takeIf(String::isNotEmpty)
        if (siloId != null) {
            val existing = trackerMessages.firstOrNull { it.issueId == message.issueId && it.siloMessageId == siloId }
            if (existing != null) return (existing to false).right()
        }
        val assigned = message.copy(cursorId = nextCursor++)
        trackerMessages += assigned
        return (assigned to true).right()
    }

    override suspend fun getMaxTrackerMessageCursorId(issueId: String): Either<MiruError.PersistenceError, Long?> =
        trackerMessages.filter { it.issueId == issueId }.maxOfOrNull { it.cursorId }.right()

    override suspend fun findTrackerMessagesAfterCursor(
        issueId: String,
        afterCursorId: Long,
        limit: Int,
        direction: ReportedIssueTrackerMessageDirection?,
    ): Either<MiruError.PersistenceError, List<ReportedIssueTrackerMessageRecord>> =
        trackerMessages
            .filter {
                it.issueId == issueId &&
                    it.cursorId > afterCursorId &&
                    (direction == null || it.direction == direction)
            }.sortedBy { it.cursorId }
            .take(limit)
            .right()

    override suspend fun findTrackerMessagesForIssue(
        issueId: String,
    ): Either<MiruError.PersistenceError, List<ReportedIssueTrackerMessageRecord>> =
        trackerMessages.filter { it.issueId == issueId }.sortedBy { it.cursorId }.right()
}

private class FakeCanonicalIssueProvider(
    override val source: CanonicalSourceRef,
    var statusResult: Either<MiruError, CanonicalIssueSourceStatus> =
        CanonicalIssueSourceStatus(enabled = true, accessMode = CanonicalAccessMode.FULL).right(),
    var items: List<CanonicalMediaIssue> = emptyList(),
    var detailsById: Map<String, Either<MiruError, CanonicalMediaIssueDetail>> = emptyMap(),
    var pageError: MiruError? = null,
    override val capabilities: CanonicalIssueCapabilities =
        CanonicalIssueCapabilities(supportsDetail = true, supportsPlaybackDiagnostics = true, supportsFileInventory = true),
) : CanonicalIssueProvider {
    val detailFetchCalls = mutableListOf<String>()

    override suspend fun fetchStatus(): Either<MiruError, CanonicalIssueSourceStatus> = statusResult

    override suspend fun fetchIssuesPage(
        cursor: String?,
        pageSize: Int,
    ): Either<MiruError, CanonicalPage<CanonicalMediaIssue>> {
        pageError?.let { return it.left() }
        return CanonicalPage(items = items).right()
    }

    override suspend fun fetchIssueDetail(externalIssueId: String): Either<MiruError, CanonicalMediaIssueDetail> {
        detailFetchCalls += externalIssueId
        return detailsById[externalIssueId] ?: MiruError.NotFound("Issue", externalIssueId).left()
    }

    override fun buildDeepLinkUrl(externalIssueId: String?): String? {
        val base = source.validatedExternalBaseUrl ?: return null
        return if (externalIssueId.isNullOrBlank()) {
            "$base/issues"
        } else {
            "$base/issues/$externalIssueId"
        }
    }
}

private class StaticIssueSourceRegistry(
    private val providers: () -> List<CanonicalIssueProvider>,
    private val unconfigured: List<CanonicalUnconfiguredSource> = emptyList(),
) : CanonicalIssueSourceRegistry {
    override suspend fun listSources(): Either<MiruError, List<CanonicalIssueProvider>> = providers().right()

    override suspend fun findSource(
        providerType: String,
        instanceId: String,
    ): Either<MiruError, CanonicalIssueProvider?> =
        providers()
            .firstOrNull {
                it.source.providerType.equals(providerType, ignoreCase = true) &&
                    it.source.instanceId == instanceId
            }.right()

    override suspend fun availability(): Either<MiruError, CanonicalSourceAvailability> {
        val list = providers()
        return CanonicalSourceAvailability(
            configuredSourceCount = list.size,
            enabledSourceCount = list.size,
            unconfiguredEnabledIntegrations = unconfigured,
        ).right()
    }
}

class ReportedIssueServicesTest :
    FunSpec({
        val adminPrincipal =
            MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)
        val userPrincipal =
            MiruPrincipal(accountId = "acc-user", username = "viewer", role = MiruRole.USER, linkedMediaUserIds = setOf("u-1"))

        val aliceUser =
            UserRecord(
                id = "u-1",
                serverId = "srv-silo",
                externalUserId = "ext-alice",
                username = "alice",
                displayName = "Alice",
                email = "alice@example.com",
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )
        val adminAccount =
            AuthAccountRecord(
                id = "acc-admin",
                username = "admin",
                usernameNormalized = "admin",
                passwordHash = "",
                displayName = "Admin",
                role = "ADMIN",
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )
        val viewerAccount =
            AuthAccountRecord(
                id = "acc-user",
                username = "alice-acc",
                usernameNormalized = "alice-acc",
                passwordHash = "",
                displayName = "Alice Account",
                email = "alice@example.com",
                role = "USER",
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )
        val disabledAdmin =
            adminAccount.copy(id = "acc-disabled-admin", username = "disabled", usernameNormalized = "disabled", disabled = true)
        val unclaimedAdmin =
            adminAccount.copy(
                id = "acc-unclaimed-admin",
                username = "unclaimed",
                usernameNormalized = "unclaimed",
                authProvider = "UNCLAIMED",
            )

        fun mockUserRepo(users: List<UserRecord> = listOf(aliceUser)): UserRepository =
            mockk<UserRepository> {
                coEvery { findAll() } returns users.right()
                coEvery { findByIds(any()) } answers {
                    val ids = firstArg<Collection<String>>()
                    users.filter { user -> user.id in ids }.right()
                }
            }

        fun mockAccountRepo(
            accounts: List<AuthAccountRecord> = listOf(adminAccount, viewerAccount, disabledAdmin, unclaimedAdmin),
            links: Map<String, String> = mapOf("u-1" to "acc-user"),
        ): AuthAccountRepository =
            mockk<AuthAccountRepository> {
                coEvery { findAll() } returns accounts.right()
                coEvery { findAllMediaUserLinks() } returns links.right()
                coEvery { findAccountIdsByMediaUserIds(any()) } answers {
                    val ids = firstArg<Collection<String>>()
                    links.filterKeys { key -> key in ids }.right()
                }
                coEvery { findLinkedMediaUserIds("acc-user") } returns setOf("u-1").right()
                coEvery { findProfilesByIds(any()) } answers {
                    val ids = firstArg<Set<String>>()
                    accounts
                        .filter { account -> account.id in ids }
                        .associate { account -> account.id to AuthAccountProfileRecord(account.id, account.username, account.displayName) }
                        .right()
                }
            }

        fun mockGraphRepo(guids: Map<String, Long> = mapOf("tmdb://693134" to 101L)): MediaGraphReadRepository =
            mockk<MediaGraphReadRepository> {
                coEvery { resolveMediaEntityIdsByExternalGuids(any(), any()) } returns guids.right()
                coEvery { resolveMediaEntityIdsByRatingKeys(any(), any()) } returns emptyMap<String, Long>().right()
            }

        fun mockServerRepo(): MediaServerRepository =
            mockk<MediaServerRepository> {
                coEvery { findById("srv-silo") } returns
                    MediaServerRecord("srv-silo", "Home Silo", "SILO", "m1", "http://silo.internal", createdAtMs = 1L, updatedAtMs = 1L)
                        .right()
                coEvery { findBySlug(any()) } returns null.right()
            }

        test("sync populates cache, backfills Seerr title from media_entities, caches unchanged details, and prunes removed issues") {
            val entityMeta =
                mapOf(
                    101L to
                        ReportedIssueEntityMetadata(
                            entityId = 101L,
                            title = "Dune: Part Two",
                            year = 2024,
                            liveServerId = "srv-silo",
                            liveRatingKey = "rk-dune",
                            thumbPath = "/thumb/dune",
                            isAvailable = true,
                        ),
                )
            val repo = InMemoryReportedIssueRepository(entityMeta = entityMeta)
            val siloSource =
                CanonicalSourceRef(
                    providerType = "silo",
                    instanceId = "srv-silo",
                    displayName = "Home Silo",
                    serverId = "srv-silo",
                    externalBaseUrl = "https://silo.example.com",
                )
            val siloIssue =
                CanonicalMediaIssue(
                    externalId = "silo-1",
                    revision = "etag-v1",
                    status = CanonicalIssueStatus.OPEN,
                    category = CanonicalIssueCategory.SUBTITLES,
                    target =
                        CanonicalIssueTarget(
                            mediaType = CanonicalMediaType.MOVIE,
                            externalIds = CanonicalExternalIds(contentId = "c-1"),
                        ),
                    reportCount = 2,
                    summaryText = "Subs drift",
                    mirrorRef = CanonicalMirrorRef.of(null, "42", "https://seerr.example.com/issues/42"),
                    createdAtMs = 1_000L,
                    updatedAtMs = 2_000L,
                )
            val siloDetail =
                CanonicalMediaIssueDetail(
                    issue =
                        siloIssue.copy(
                            target =
                                CanonicalIssueTarget(
                                    mediaType = CanonicalMediaType.MOVIE,
                                    externalIds = CanonicalExternalIds(tmdbId = 693134L, contentId = "c-1"),
                                ),
                            reporter = CanonicalActorRef(externalUserId = "ext-alice", displayName = "Alice"),
                        ),
                    reports =
                        listOf(
                            CanonicalIssueReport(
                                id = "rep-1",
                                reporter = CanonicalActorRef(externalUserId = "ext-alice", displayName = "Alice"),
                                description = "Subs drift",
                                playbackContext = CanonicalIssuePlaybackContext(playbackSessionId = "sess-42"),
                                createdAtMs = 1_000L,
                            ),
                        ),
                    files = listOf(CanonicalIssueFile(fileId = "f1", filePath = "/movies/dune2.mkv")),
                    folderPaths = listOf("/movies"),
                )
            val siloProvider =
                FakeCanonicalIssueProvider(
                    source = siloSource,
                    items = listOf(siloIssue),
                    detailsById = mapOf("silo-1" to siloDetail.right()),
                )

            val seerrSource =
                CanonicalSourceRef(
                    providerType = "seerr",
                    instanceId = "int-seerr",
                    displayName = "Main Seerr",
                    externalBaseUrl = "https://seerr.example.com",
                )
            val seerrIssue =
                CanonicalMediaIssue(
                    externalId = "42",
                    revision = null,
                    status = CanonicalIssueStatus.OPEN,
                    category = CanonicalIssueCategory.SUBTITLES,
                    target =
                        CanonicalIssueTarget(
                            mediaType = CanonicalMediaType.MOVIE,
                            externalIds = CanonicalExternalIds(tmdbId = 693134L),
                        ),
                    reporter = CanonicalActorRef(email = "alice@example.com", displayName = "Alice"),
                    summaryText = "Subs drift on Seerr",
                    createdAtMs = 1_100L,
                    updatedAtMs = 2_000L,
                )
            val seerrDetail =
                CanonicalMediaIssueDetail(
                    issue = seerrIssue,
                    activity =
                        listOf(
                            CanonicalIssueActivity(
                                id = "c1",
                                kind = "comment",
                                authorName = "Mod",
                                body = "Checking",
                                createdAtMs = 1_500L,
                            ),
                        ),
                )
            val seerrProvider =
                FakeCanonicalIssueProvider(
                    source = seerrSource,
                    items = listOf(seerrIssue),
                    detailsById = mapOf("42" to seerrDetail.right()),
                )

            var seq = 0
            val notifications = mutableListOf<UserNotification>()
            val webhooks = RecordingWebhookEmitter()
            val syncService =
                ReportedIssueSyncService(
                    sourceRegistry = StaticIssueSourceRegistry({ listOf(siloProvider, seerrProvider) }),
                    reportedIssueRepository = repo,
                    mediaGraphReadRepository = mockGraphRepo(),
                    userRepository = mockUserRepo(),
                    authAccountRepository = mockAccountRepo(),
                    clock = { 10_000L },
                    idGenerator = { "iss-${++seq}" },
                    userNotificationEmitter = UserNotificationEmitter { notifications += it },
                    webhookEmitter = webhooks,
                )

            // First sync is baseline: caches detail, backfills title/year from media_entities, extracts playbackSessionId, ZERO alerts!
            val first = syncService.syncAll().shouldBeRight()
            first.syncedCount shouldBe 2
            first.detailsFetched shouldBe 2
            first.matchedMediaCount shouldBe 2
            first.matchedUserCount shouldBe 2
            notifications.shouldBeEmpty()
            webhooks.events.shouldBeEmpty()

            val cachedSilo = repo.findByExternalKey("silo", "srv-silo", "silo-1").shouldBeRight().shouldNotBeNull()
            cachedSilo.title shouldBe "Dune: Part Two"
            cachedSilo.year shouldBe 2024
            cachedSilo.playbackSessionId shouldBe "sess-42"
            cachedSilo.miruUserId shouldBe "u-1"
            cachedSilo.miruAccountId shouldBe "acc-user"

            // Second sync with unchanged revision & updatedAtMs skips detail re-fetches!
            siloProvider.detailFetchCalls.clear()
            seerrProvider.detailFetchCalls.clear()
            val second = syncService.syncAll().shouldBeRight()
            second.detailsFetched shouldBe 0
            siloProvider.detailFetchCalls.shouldBeEmpty()
            seerrProvider.detailFetchCalls.shouldBeEmpty()

            // Remove seerr issue upstream -> pruned on next sync
            seerrProvider.items = emptyList()
            val third = syncService.syncAll().shouldBeRight()
            third.prunedCount shouldBe 1
            repo.findByExternalKey("seerr", "int-seerr", "42").shouldBeRight().shouldBeNull()
        }

        test("handles COUNTS_ONLY, INSUFFICIENT_SCOPE, disabled sources, and per-source failure isolation without failing peers") {
            val repo = InMemoryReportedIssueRepository()
            val countsOnlySource =
                FakeCanonicalIssueProvider(
                    source = CanonicalSourceRef("silo", "srv-counts", "Counts Silo", serverId = "srv-counts"),
                    statusResult =
                        CanonicalIssueSourceStatus(
                            enabled = true,
                            accessMode = CanonicalAccessMode.COUNTS_ONLY,
                            open = 4,
                            resolved = 2,
                            dismissed = 1,
                        ).right(),
                )
            val insufficientScopeSource =
                FakeCanonicalIssueProvider(
                    source = CanonicalSourceRef("silo", "srv-scope", "Scope Silo", serverId = "srv-scope"),
                    statusResult =
                        MiruError
                            .UpstreamAuthError(
                                provider = "silo",
                                message = "403 Forbidden",
                                reason = UpstreamAuthReason.INSUFFICIENT_SCOPE,
                            ).left(),
                )
            val failingSource =
                FakeCanonicalIssueProvider(
                    source = CanonicalSourceRef("seerr", "int-fail", "Broken Seerr"),
                    statusResult = MiruError.UpstreamUnavailable(provider = "seerr", message = "timeout").left(),
                )
            val disabledSource =
                FakeCanonicalIssueProvider(
                    source = CanonicalSourceRef("seerr", "int-disabled", "Disabled Seerr"),
                    statusResult = CanonicalIssueSourceStatus(enabled = false, accessMode = CanonicalAccessMode.DISABLED).right(),
                )

            val syncService =
                ReportedIssueSyncService(
                    sourceRegistry =
                        StaticIssueSourceRegistry({
                            listOf(countsOnlySource, insufficientScopeSource, failingSource, disabledSource)
                        }),
                    reportedIssueRepository = repo,
                    mediaGraphReadRepository = mockGraphRepo(emptyMap()),
                    userRepository = mockUserRepo(emptyList()),
                    authAccountRepository = mockAccountRepo(links = emptyMap()),
                    clock = { 50_000L },
                )

            val summary = syncService.syncAll().shouldBeRight()
            summary.sourcesFailed shouldBe 1
            summary.sourcesSucceeded shouldBe 2
            repo.findSourceStatus("silo", "srv-counts").shouldBeRight()?.accessMode shouldBe CanonicalAccessMode.COUNTS_ONLY
            repo.findSourceStatus("silo", "srv-scope").shouldBeRight()?.accessMode shouldBe CanonicalAccessMode.COUNTS_ONLY
            repo.findSourceStatus("seerr", "int-fail").shouldBeRight()?.accessMode shouldBe CanonicalAccessMode.UNAVAILABLE
            repo.findSourceStatus("seerr", "int-disabled").shouldBeRight()?.accessMode shouldBe CanonicalAccessMode.DISABLED
            syncService.runScheduledSync().shouldBeRight()

            // Summary includes COUNTS_ONLY source totals accurately without double-counting
            val queryService =
                ReportedIssueQueryService(
                    sourceRegistry = StaticIssueSourceRegistry({ listOf(countsOnlySource) }),
                    reportedIssueRepository = repo,
                    mediaServerRepository = mockServerRepo(),
                    userRepository = mockUserRepo(emptyList()),
                    authAccountRepository = mockAccountRepo(links = emptyMap()),
                )
            val summaryResult = queryService.getSummary(adminPrincipal).shouldBeRight()
            summaryResult.counts.openCount shouldBe 4
            summaryResult.counts.resolvedCount shouldBe 2
            summaryResult.counts.dismissedCount shouldBe 1
            summaryResult.counts.totalCount shouldBe 7
        }

        test("notifications skip baseline, deduplicate staggered Silo/Seerr mirrors, coalesce bursts > 3, and target active admins only") {
            val repo = InMemoryReportedIssueRepository()
            val siloProvider =
                FakeCanonicalIssueProvider(
                    source =
                        CanonicalSourceRef(
                            "silo",
                            "srv-silo",
                            "Home Silo",
                            serverId = "srv-silo",
                            externalBaseUrl = "https://silo.example.com",
                        ),
                    capabilities = CanonicalIssueCapabilities(supportsDetail = false),
                )
            val seerrProvider =
                FakeCanonicalIssueProvider(
                    source = CanonicalSourceRef("seerr", "int-seerr", "Main Seerr", externalBaseUrl = "https://seerr.example.com"),
                    capabilities = CanonicalIssueCapabilities(supportsDetail = false),
                )
            val notifications = mutableListOf<UserNotification>()
            val webhookEvents = mutableListOf<WebhookEvent>()
            var seq = 0

            val syncService =
                ReportedIssueSyncService(
                    sourceRegistry = StaticIssueSourceRegistry({ listOf(siloProvider, seerrProvider) }),
                    reportedIssueRepository = repo,
                    mediaGraphReadRepository = mockGraphRepo(emptyMap()),
                    userRepository = mockUserRepo(),
                    authAccountRepository = mockAccountRepo(),
                    clock = { 100_000L },
                    idGenerator = { "iss-${++seq}" },
                    userNotificationEmitter = UserNotificationEmitter { notifications += it },
                    webhookEmitter = WebhookEmitter { webhookEvents += it; true },
                )

            // Baseline sync -> zero notifications
            syncService.syncAll().shouldBeRight()
            notifications.shouldBeEmpty()

            // Staggered mirrored pair: Seerr arrives first, then Silo mirrors it in same sync -> only 1 alert & 1 webhook!
            val mirroredSeerr =
                CanonicalMediaIssue(
                    externalId = "42",
                    status = CanonicalIssueStatus.OPEN,
                    category = CanonicalIssueCategory.AUDIO,
                    target =
                        CanonicalIssueTarget(
                            mediaType = CanonicalMediaType.MOVIE,
                            title = "Arrival",
                            year = 2016,
                            externalIds = CanonicalExternalIds(tmdbId = 329865L),
                        ),
                    reporter = CanonicalActorRef(displayName = "Alice"),
                    createdAtMs = 90_000L,
                    updatedAtMs = 90_000L,
                )
            val mirroredSilo =
                CanonicalMediaIssue(
                    externalId = "silo-42",
                    status = CanonicalIssueStatus.OPEN,
                    category = CanonicalIssueCategory.AUDIO,
                    target =
                        CanonicalIssueTarget(
                            mediaType = CanonicalMediaType.MOVIE,
                            title = "Arrival",
                            year = 2016,
                            externalIds = CanonicalExternalIds(tmdbId = 329865L),
                        ),
                    reporter = CanonicalActorRef(displayName = "Alice"),
                    mirrorRef = CanonicalMirrorRef.of(null, "42", "https://seerr.example.com/issues/42"),
                    createdAtMs = 89_000L,
                    updatedAtMs = 90_000L,
                )
            seerrProvider.items = listOf(mirroredSeerr)
            syncService.syncAll().shouldBeRight()
            notifications shouldHaveSize 1
            notifications.single().kind shouldBe UserNotificationKind.MEDIA_ISSUE_REPORTED
            notifications.single().severity shouldBe UserNotificationSeverity.WARNING
            notifications.single().targetAccountId shouldBe "acc-admin"
            notifications.single().inlineScope shouldBe "issues:queue"
            webhookEvents shouldHaveSize 1
            webhookEvents.single().shouldBeInstanceOf<WebhookEvent.MediaIssueReported>()

            // Next sync brings Silo mirror of the ALREADY-notified Seerr issue -> ZERO duplicate alert!
            notifications.clear()
            webhookEvents.clear()
            siloProvider.items = listOf(mirroredSilo)
            syncService.syncAll().shouldBeRight()
            notifications.shouldBeEmpty()
            webhookEvents.shouldBeEmpty()

            // Burst of 4 new OPEN issues coalesces in-app notification into 1 batch while emitting 4 webhooks
            siloProvider.items =
                listOf(mirroredSilo) +
                (1..4).map { idx ->
                    CanonicalMediaIssue(
                        externalId = "burst-$idx",
                        status = CanonicalIssueStatus.OPEN,
                        category = CanonicalIssueCategory.VIDEO,
                        target = CanonicalIssueTarget(CanonicalMediaType.MOVIE, title = "Movie $idx", year = 2020 + idx),
                        reporter = CanonicalActorRef(displayName = "Alice"),
                        createdAtMs = 95_000L + idx,
                        updatedAtMs = 95_000L + idx,
                    )
                }
            syncService.syncAll().shouldBeRight()
            webhookEvents shouldHaveSize 4
            notifications shouldHaveSize 1
            notifications.single().title shouldBe "4 new media issues reported"
            notifications.single().actionHref shouldBe "/issues"
        }

        test("query service enforces admin RBAC, validates params, omits internal URLs, merges detail, and fails closed on media details") {
            val correlated =
                ReportedIssueCorrelatedPlayRecord(
                    id = "play-1",
                    serverId = "srv-silo",
                    userId = "u-1",
                    username = "alice",
                    ratingKey = "rk-1",
                    mediaType = "movie",
                    title = "Arrival",
                    durationMs = 6_000_000L,
                    viewOffsetMs = 1_200_000L,
                    watchedDurationSec = 1_200,
                    pausedDurationSec = 0,
                    completionPercent = 20.0,
                    isWatched = false,
                    startedAtMs = 1_000L,
                    stoppedAtMs = 2_000L,
                    streamDecision = "transcode",
                    matchedBySessionId = true,
                )
            val repo = InMemoryReportedIssueRepository(correlatedPlays = listOf(correlated))
            val siloNoExternal =
                FakeCanonicalIssueProvider(
                    source =
                        CanonicalSourceRef(
                            providerType = "silo",
                            instanceId = "srv-silo",
                            displayName = "Home Silo",
                            serverId = "srv-silo",
                            externalBaseUrl = null,
                        ),
                )
            val seerrWithExternal =
                FakeCanonicalIssueProvider(
                    source =
                        CanonicalSourceRef(
                            providerType = "seerr",
                            instanceId = "int-seerr",
                            displayName = "Main Seerr",
                            externalBaseUrl = "https://seerr.example.com",
                        ),
                )
            repo
                .upsertBatch(
                    listOf(
                        ReportedIssueCacheRecord(
                            id = "iss-silo-1",
                            sourceType = "silo",
                            sourceInstanceId = "srv-silo",
                            serverId = "srv-silo",
                            externalIssueId = "s1",
                            status = CanonicalIssueStatus.OPEN,
                            category = CanonicalIssueCategory.AUDIO,
                            mediaType = CanonicalMediaType.MOVIE,
                            title = "Arrival",
                            tmdbId = 329865L,
                            miruUserId = "u-1",
                            miruAccountId = "acc-user",
                            mirroredExternalId = "42",
                            mirroredExternalUrl = "https://seerr.example.com/issues/42",
                            playbackSessionId = "sess-1",
                            reportedAtMs = 5_000L,
                            updatedAtMs = 6_000L,
                            firstSeenAtMs = 5_000L,
                            syncedAtMs = 6_000L,
                        ),
                        ReportedIssueCacheRecord(
                            id = "iss-seerr-42",
                            sourceType = "seerr",
                            sourceInstanceId = "int-seerr",
                            externalIssueId = "42",
                            status = CanonicalIssueStatus.OPEN,
                            category = CanonicalIssueCategory.AUDIO,
                            mediaType = CanonicalMediaType.MOVIE,
                            title = "Arrival",
                            tmdbId = 329865L,
                            reportedAtMs = 5_100L,
                            updatedAtMs = 6_100L,
                            firstSeenAtMs = 5_100L,
                            syncedAtMs = 6_100L,
                        ),
                    ),
                ).shouldBeRight()

            val queryService =
                ReportedIssueQueryService(
                    sourceRegistry = StaticIssueSourceRegistry({ listOf(siloNoExternal, seerrWithExternal) }),
                    reportedIssueRepository = repo,
                    mediaServerRepository = mockServerRepo(),
                    userRepository = mockUserRepo(),
                    authAccountRepository = mockAccountRepo(),
                )

            queryService.getSummary(userPrincipal).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            queryService.listIssues(userPrincipal).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            queryService.getIssueDetail(userPrincipal, "iss-silo-1").shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            queryService.listIssues(adminPrincipal, statusRaw = "bogus").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            queryService.listIssues(adminPrincipal, categoryRaw = "bogus").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

            val list = queryService.listIssues(adminPrincipal, statusRaw = "open", q = "arrival").shouldBeRight()
            list.items shouldHaveSize 1
            list.items.single().externalUrl.shouldBeNull()
            list.items.single().mirroredSources.map { it.externalUrl } shouldContainExactly
                listOf("https://seerr.example.com/issues/42")

            val detail = queryService.getIssueDetail(adminPrincipal, "iss-silo-1").shouldBeRight()
            detail.externalLinks.map { it.externalUrl } shouldContainExactly listOf("https://seerr.example.com/issues/42")
            detail.recentPlays.map { it.id } shouldContainExactly listOf("play-1")

            // MediaDetails lookup: non-admin gets null; admin gets summary
            val movieDetails =
                MediaItemDetails(
                    ratingKey = "rk-1",
                    mediaType = MediaType.MOVIE,
                    title = "Arrival",
                    externalGuids = listOf("tmdb://329865"),
                )
            queryService.findOpenIssuesForLiveMedia(userPrincipal, "srv-silo", movieDetails, "rk-1").shouldBeNull()
            val adminMediaIssues =
                queryService.findOpenIssuesForLiveMedia(adminPrincipal, "srv-silo", movieDetails, "rk-1").shouldNotBeNull()
            adminMediaIssues.openCount shouldBe 1
            adminMediaIssues.items.single().id shouldBe "iss-silo-1"
        }

        test("notification and webhook emitter exceptions are swallowed safely") {
            val repo = InMemoryReportedIssueRepository()
            val provider =
                FakeCanonicalIssueProvider(
                    source = CanonicalSourceRef("silo", "srv-silo", "Home Silo", serverId = "srv-silo"),
                    capabilities = CanonicalIssueCapabilities(supportsDetail = false),
                )
            val syncService =
                ReportedIssueSyncService(
                    sourceRegistry = StaticIssueSourceRegistry({ listOf(provider) }),
                    reportedIssueRepository = repo,
                    mediaGraphReadRepository = mockGraphRepo(emptyMap()),
                    userRepository = mockUserRepo(),
                    authAccountRepository = mockAccountRepo(),
                    userNotificationEmitter = UserNotificationEmitter { error("boom notif") },
                    webhookEmitter = WebhookEmitter { error("boom webhook") },
                )
            syncService.syncAll().shouldBeRight()
            provider.items =
                listOf(
                    CanonicalMediaIssue(
                        externalId = "err-1",
                        status = CanonicalIssueStatus.OPEN,
                        category = CanonicalIssueCategory.OTHER,
                        target = CanonicalIssueTarget(CanonicalMediaType.MOVIE, title = "Crash"),
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                )
            syncService.syncAll().shouldBeRight().syncedCount shouldBe 1
        }

        test("notification suppresses mirrored group when either member is resolved or dismissed and emits status=open otherwise") {
            val resolvedPrimary =
                ReportedIssueCacheRecord(
                    id = "silo-res",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo",
                    serverId = "srv-silo",
                    externalIssueId = "silo-1",
                    status = CanonicalIssueStatus.RESOLVED,
                    category = CanonicalIssueCategory.AUDIO,
                    mediaType = CanonicalMediaType.MOVIE,
                    title = "Dune",
                    tmdbId = 438631L,
                    mirroredProviderHint = "seerr",
                    mirroredExternalId = "99",
                    reportedAtMs = 1_000L,
                    updatedAtMs = 2_000L,
                    firstSeenAtMs = 1_000L,
                    syncedAtMs = 2_000L,
                )
            val openPartner =
                resolvedPrimary.copy(
                    id = "seerr-open",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr",
                    serverId = null,
                    externalIssueId = "99",
                    status = CanonicalIssueStatus.OPEN,
                    mirroredProviderHint = null,
                    mirroredExternalId = null,
                )
            val tracker =
                SyncIssueChangeTracker(
                    preSyncRecordsById = emptyMap(),
                    nonBaselineSyncedIds = linkedSetOf("silo-res", "seerr-open"),
                    nonBaselineNewIds = linkedSetOf("silo-res", "seerr-open"),
                )
            selectReportedIssueNotifications(listOf(resolvedPrimary, openPartner), tracker).shouldBeEmpty()

            val dismissedPartner = openPartner.copy(status = CanonicalIssueStatus.DISMISSED)
            val openPrimary = resolvedPrimary.copy(status = CanonicalIssueStatus.OPEN)
            selectReportedIssueNotifications(listOf(openPrimary, dismissedPartner), tracker).shouldBeEmpty()

            val openPair = selectReportedIssueNotifications(listOf(openPrimary, openPartner), tracker)
            openPair shouldHaveSize 1
            val webhooks = mutableListOf<WebhookEvent>()
            dispatchReportedIssueNotifications(
                newlyReported = openPair,
                sourceDisplayNames = mapOf(("silo" to "srv-silo") to "Home Silo"),
                actorContext = ReportedIssueActorContext.from(emptyList(), emptyMap(), listOf(adminAccount)),
                nowMs = 10_000L,
                userNotificationEmitter = UserNotificationEmitter {},
                webhookEmitter = WebhookEmitter { webhooks.add(it) },
            )
            webhooks.single().shouldBeInstanceOf<WebhookEvent.MediaIssueReported>().status shouldBe "open"
        }

        test("reopening a resolved issue clears stale resolutionNote") {
            val provider =
                FakeCanonicalIssueProvider(
                    source = CanonicalSourceRef("silo", "srv-silo", "Home Silo", serverId = "srv-silo"),
                    capabilities = CanonicalIssueCapabilities(supportsDetail = false),
                )
            val existingResolved =
                ReportedIssueCacheRecord(
                    id = "iss-reopen",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo",
                    serverId = "srv-silo",
                    externalIssueId = "ext-reopen",
                    status = CanonicalIssueStatus.RESOLVED,
                    category = CanonicalIssueCategory.SUBTITLES,
                    mediaType = CanonicalMediaType.MOVIE,
                    title = "Tenet",
                    resolutionNote = "Replaced subtitle track",
                    resolvedAtMs = 5_000L,
                    reportedAtMs = 1_000L,
                    updatedAtMs = 5_000L,
                    firstSeenAtMs = 1_000L,
                    syncedAtMs = 5_000L,
                )
            val reopened =
                toReportedIssueCacheRecord(
                    provider = provider,
                    listIssue =
                        CanonicalMediaIssue(
                            externalId = "ext-reopen",
                            status = CanonicalIssueStatus.OPEN,
                            category = CanonicalIssueCategory.SUBTITLES,
                            target = CanonicalIssueTarget(CanonicalMediaType.MOVIE, title = "Tenet"),
                            resolutionNote = null,
                            createdAtMs = 1_000L,
                            updatedAtMs = 8_000L,
                            resolvedAtMs = null,
                        ),
                    fetchedDetail = null,
                    existingRecord = existingResolved,
                    mediaEntityId = null,
                    entityMetadata = emptyMap(),
                    actorLookup = CanonicalActorIdentityLookup.from(emptyList(), emptyMap(), emptyList()),
                    syncedAtMs = 8_000L,
                    idGenerator = { "unused" },
                )
            reopened.status shouldBe CanonicalIssueStatus.OPEN
            reopened.resolutionNote.shouldBeNull()
            reopened.resolvedAtMs.shouldBeNull()
        }

        test("detail session correlation uses mirrored partner owning sourceType and serverId") {
            val repo = InMemoryReportedIssueRepository()
            val seerrProvider =
                FakeCanonicalIssueProvider(
                    source = CanonicalSourceRef("seerr", "int-seerr", "Main Seerr"),
                )
            val siloProvider =
                FakeCanonicalIssueProvider(
                    source = CanonicalSourceRef("silo", "srv-silo", "Home Silo", serverId = "srv-silo"),
                )
            repo
                .upsertBatch(
                    listOf(
                        ReportedIssueCacheRecord(
                            id = "iss-seerr-primary",
                            sourceType = "seerr",
                            sourceInstanceId = "int-seerr",
                            serverId = null,
                            externalIssueId = "55",
                            status = CanonicalIssueStatus.OPEN,
                            category = CanonicalIssueCategory.VIDEO,
                            mediaType = CanonicalMediaType.MOVIE,
                            title = "Blade Runner",
                            tmdbId = 335984L,
                            mirroredProviderHint = "silo",
                            mirroredExternalId = "silo-55",
                            playbackSessionId = null,
                            reportedAtMs = 10_000L,
                            updatedAtMs = 10_000L,
                            firstSeenAtMs = 10_000L,
                            syncedAtMs = 10_000L,
                        ),
                        ReportedIssueCacheRecord(
                            id = "iss-silo-partner",
                            sourceType = "silo",
                            sourceInstanceId = "srv-silo",
                            serverId = "srv-silo",
                            externalIssueId = "silo-55",
                            status = CanonicalIssueStatus.OPEN,
                            category = CanonicalIssueCategory.VIDEO,
                            mediaType = CanonicalMediaType.MOVIE,
                            title = "Blade Runner",
                            tmdbId = 335984L,
                            playbackSessionId = "sess-99",
                            reportedAtMs = 9_000L,
                            updatedAtMs = 9_000L,
                            firstSeenAtMs = 9_000L,
                            syncedAtMs = 9_000L,
                        ),
                    ),
                ).shouldBeRight()
            val queryService =
                ReportedIssueQueryService(
                    sourceRegistry = StaticIssueSourceRegistry({ listOf(seerrProvider, siloProvider) }),
                    reportedIssueRepository = repo,
                    mediaServerRepository = mockServerRepo(),
                    userRepository = mockUserRepo(),
                    authAccountRepository = mockAccountRepo(),
                )
            queryService.getIssueDetail(adminPrincipal, "iss-seerr-primary").shouldBeRight()
            val correlated = repo.lastCorrelatedIssue.shouldNotBeNull()
            correlated.sourceType shouldBe "silo"
            correlated.serverId shouldBe "srv-silo"
            correlated.playbackSessionId shouldBe "sess-99"
        }

        test("listIssues and getSummary exclude cached rows from DISABLED or reportingEnabled=false sources") {
            val repo = InMemoryReportedIssueRepository()
            val activeProvider =
                FakeCanonicalIssueProvider(
                    source = CanonicalSourceRef("silo", "srv-active", "Active Silo", serverId = "srv-active"),
                )
            val disabledProvider =
                FakeCanonicalIssueProvider(
                    source = CanonicalSourceRef("silo", "srv-disabled", "Disabled Silo", serverId = "srv-disabled"),
                )
            repo
                .upsertBatch(
                    listOf(
                        ReportedIssueCacheRecord(
                            id = "iss-active",
                            sourceType = "silo",
                            sourceInstanceId = "srv-active",
                            serverId = "srv-active",
                            externalIssueId = "a-1",
                            status = CanonicalIssueStatus.OPEN,
                            category = CanonicalIssueCategory.AUDIO,
                            mediaType = CanonicalMediaType.MOVIE,
                            title = "Active Issue",
                            reportedAtMs = 5_000L,
                            updatedAtMs = 5_000L,
                            firstSeenAtMs = 5_000L,
                            syncedAtMs = 5_000L,
                        ),
                        ReportedIssueCacheRecord(
                            id = "iss-disabled",
                            sourceType = "silo",
                            sourceInstanceId = "srv-disabled",
                            serverId = "srv-disabled",
                            externalIssueId = "d-1",
                            status = CanonicalIssueStatus.OPEN,
                            category = CanonicalIssueCategory.AUDIO,
                            mediaType = CanonicalMediaType.MOVIE,
                            title = "Stale Disabled Issue",
                            reportedAtMs = 6_000L,
                            updatedAtMs = 6_000L,
                            firstSeenAtMs = 6_000L,
                            syncedAtMs = 6_000L,
                        ),
                    ),
                ).shouldBeRight()
            repo
                .upsertSourceStatus(
                    ReportedIssueSourceStatusRecord(
                        sourceType = "silo",
                        sourceInstanceId = "srv-disabled",
                        serverId = "srv-disabled",
                        reportingEnabled = false,
                        accessMode = CanonicalAccessMode.DISABLED,
                    ),
                ).shouldBeRight()
            val queryService =
                ReportedIssueQueryService(
                    sourceRegistry = StaticIssueSourceRegistry({ listOf(activeProvider, disabledProvider) }),
                    reportedIssueRepository = repo,
                    mediaServerRepository = mockServerRepo(),
                    userRepository = mockUserRepo(),
                    authAccountRepository = mockAccountRepo(),
                )
            val summary = queryService.getSummary(adminPrincipal).shouldBeRight()
            summary.counts.openCount shouldBe 1
            val list = queryService.listIssues(adminPrincipal, statusRaw = "open").shouldBeRight()
            list.items.map { it.id } shouldContainExactly listOf("iss-active")
            list.counts.openCount shouldBe 1
        }

        test("findOpenIssuesForMedia suppresses open mirror of resolved primary and COUNTS_ONLY hides stale rows") {
            val repo = InMemoryReportedIssueRepository()
            val siloProvider =
                FakeCanonicalIssueProvider(
                    source = CanonicalSourceRef("silo", "srv-silo", "Home Silo", serverId = "srv-silo"),
                )
            val seerrProvider =
                FakeCanonicalIssueProvider(
                    source = CanonicalSourceRef("seerr", "int-seerr", "Main Seerr"),
                )
            repo
                .upsertBatch(
                    listOf(
                        ReportedIssueCacheRecord(
                            id = "iss-silo-resolved",
                            sourceType = "silo",
                            sourceInstanceId = "srv-silo",
                            serverId = "srv-silo",
                            externalIssueId = "silo-1",
                            status = CanonicalIssueStatus.RESOLVED,
                            category = CanonicalIssueCategory.VIDEO,
                            mediaType = CanonicalMediaType.MOVIE,
                            title = "Resolved Mirror Film",
                            tmdbId = 550L,
                            mirroredProviderHint = "seerr",
                            mirroredExternalId = "42",
                            reportedAtMs = 10_000L,
                            updatedAtMs = 10_000L,
                            firstSeenAtMs = 10_000L,
                            syncedAtMs = 10_000L,
                        ),
                        ReportedIssueCacheRecord(
                            id = "iss-seerr-open",
                            sourceType = "seerr",
                            sourceInstanceId = "int-seerr",
                            serverId = null,
                            externalIssueId = "42",
                            status = CanonicalIssueStatus.OPEN,
                            category = CanonicalIssueCategory.VIDEO,
                            mediaType = CanonicalMediaType.MOVIE,
                            title = "Resolved Mirror Film",
                            tmdbId = 550L,
                            reportedAtMs = 10_000L,
                            updatedAtMs = 10_000L,
                            firstSeenAtMs = 10_000L,
                            syncedAtMs = 10_000L,
                        ),
                    ),
                ).shouldBeRight()
            val queryService =
                ReportedIssueQueryService(
                    sourceRegistry = StaticIssueSourceRegistry({ listOf(siloProvider, seerrProvider) }),
                    reportedIssueRepository = repo,
                    mediaServerRepository = mockServerRepo(),
                    userRepository = mockUserRepo(),
                    authAccountRepository = mockAccountRepo(),
                )
            // Primary Silo issue is RESOLVED and absorbs the open Seerr mirror -> MediaDetails shows no open issues
            val ctx =
                queryService.findOpenIssuesForMedia(
                    principal = adminPrincipal,
                    input =
                        ReportedIssueMediaLookupInput(
                            mediaType = CanonicalMediaType.MOVIE,
                            serverId = "srv-silo",
                            itemRatingKey = "rk-1",
                            liveTmdbId = 550L,
                        ),
                )
            ctx.shouldBeNull()

            // Downgrading Silo to COUNTS_ONLY hides stale cached Silo rows and reports live status counts
            repo
                .upsertSourceStatus(
                    ReportedIssueSourceStatusRecord(
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo",
                        serverId = "srv-silo",
                        reportingEnabled = true,
                        accessMode = CanonicalAccessMode.COUNTS_ONLY,
                        openCount = 4,
                        resolvedCount = 2,
                        dismissedCount = 0,
                        lastSyncedAtMs = 20_000L,
                    ),
                ).shouldBeRight()
            val summary = queryService.getSummary(adminPrincipal).shouldBeRight()
            summary.counts.openCount shouldBe 5 // 4 from COUNTS_ONLY Silo + 1 from FULL Seerr
            summary.counts.resolvedCount shouldBe 2
            val listed = queryService.listIssues(adminPrincipal, statusRaw = "all").shouldBeRight()
            listed.items.map { it.id } shouldContainExactly listOf("iss-seerr-open")
        }

        test("ReportedIssueActorContext excludes noauth admin in LOCAL mode and DISABLED re-enable suppresses burst") {
            val noAuthAdmin =
                AuthAccountRecord(
                    id = "system-noauth-admin",
                    username = "__miru_noauth_admin__",
                    usernameNormalized = "__miru_noauth_admin__",
                    passwordHash = "",
                    role = "ADMIN",
                    authProvider = "NONE",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            ReportedIssueActorContext
                .from(emptyList(), emptyMap(), listOf(noAuthAdmin), authMode = app.hononeko.miru.config.AuthMode.LOCAL)
                .adminAccountIds shouldHaveSize 0
            ReportedIssueActorContext
                .from(emptyList(), emptyMap(), listOf(noAuthAdmin), authMode = app.hononeko.miru.config.AuthMode.NONE)
                .adminAccountIds shouldContainExactly listOf("system-noauth-admin")

            val repo = InMemoryReportedIssueRepository()
            val notifications = mutableListOf<UserNotification>()
            val provider =
                FakeCanonicalIssueProvider(
                    source = CanonicalSourceRef("silo", "srv-1", "Home Silo", serverId = "srv-1"),
                    statusResult = CanonicalIssueSourceStatus(enabled = true, accessMode = CanonicalAccessMode.FULL).right(),
                    items = emptyList(),
                )
            val graphRepo = mockk<MediaGraphReadRepository>()
            coEvery { graphRepo.resolveMediaEntityIdsByExternalGuids(any(), any()) } returns emptyMap<String, Long>().right()
            coEvery { graphRepo.resolveMediaEntityIdsByRatingKeys(any(), any()) } returns emptyMap<String, Long>().right()
            val svc =
                ReportedIssueSyncService(
                    sourceRegistry = StaticIssueSourceRegistry({ listOf(provider) }),
                    reportedIssueRepository = repo,
                    mediaGraphReadRepository = graphRepo,
                    userRepository = mockUserRepo(),
                    authAccountRepository =
                        mockAccountRepo(
                            accounts =
                                listOf(
                                    AuthAccountRecord(
                                        id = "admin-1",
                                        username = "admin",
                                        usernameNormalized = "admin",
                                        passwordHash = "h",
                                        role = "ADMIN",
                                        createdAtMs = 1L,
                                        updatedAtMs = 1L,
                                    ),
                                ),
                        ),
                    userNotificationEmitter = UserNotificationEmitter { notifications += it },
                )
            svc.syncAll().shouldBeRight()
            provider.statusResult =
                CanonicalIssueSourceStatus(enabled = false, accessMode = CanonicalAccessMode.DISABLED).right()
            svc.syncAll().shouldBeRight()
            provider.items =
                listOf(
                    CanonicalMediaIssue(
                        externalId = "iss-during-outage",
                        status = CanonicalIssueStatus.OPEN,
                        category = CanonicalIssueCategory.AUDIO,
                        target = CanonicalIssueTarget(CanonicalMediaType.MOVIE, title = "Quiet After Reenable"),
                        createdAtMs = 5_000L,
                        updatedAtMs = 5_000L,
                    ),
                )
            provider.statusResult =
                CanonicalIssueSourceStatus(enabled = true, accessMode = CanonicalAccessMode.FULL).right()
            svc.syncAll().shouldBeRight()
            notifications shouldHaveSize 0
        }

        test("syncAllAfterActive waits for in-flight sync, fetches new issues, and honors cancellation") {
            val repo = InMemoryReportedIssueRepository()
            val firstSyncEntered = CompletableDeferred<Unit>()
            val releaseFirstSync = CompletableDeferred<Unit>()
            val listCallCount = AtomicInteger(0)
            val initialIssue =
                CanonicalMediaIssue(
                    externalId = "iss-1",
                    status = CanonicalIssueStatus.OPEN,
                    category = CanonicalIssueCategory.VIDEO,
                    target = CanonicalIssueTarget(CanonicalMediaType.MOVIE, title = "Initial"),
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val arrivedIssue =
                CanonicalMediaIssue(
                    externalId = "iss-2",
                    status = CanonicalIssueStatus.OPEN,
                    category = CanonicalIssueCategory.AUDIO,
                    target = CanonicalIssueTarget(CanonicalMediaType.MOVIE, title = "Webhook Arrived"),
                    createdAtMs = 2_000L,
                    updatedAtMs = 2_000L,
                )
            val provider =
                FakeCanonicalIssueProvider(
                    source = CanonicalSourceRef("seerr", "default", "Seerr"),
                    statusResult = CanonicalIssueSourceStatus(enabled = true, accessMode = CanonicalAccessMode.FULL).right(),
                    items = listOf(initialIssue),
                )
            val gatedRegistry =
                object : CanonicalIssueSourceRegistry {
                    override suspend fun listSources(): Either<MiruError, List<CanonicalIssueProvider>> {
                        if (listCallCount.incrementAndGet() == 1) {
                            firstSyncEntered.complete(Unit)
                            releaseFirstSync.await()
                        }
                        return listOf(provider).right()
                    }

                    override suspend fun findSource(
                        providerType: String,
                        instanceId: String,
                    ) = provider.right()

                    override suspend fun availability() =
                        CanonicalSourceAvailability(1, 1, emptyList()).right()
                }
            val graphRepo = mockk<MediaGraphReadRepository>()
            coEvery { graphRepo.resolveMediaEntityIdsByExternalGuids(any(), any()) } returns emptyMap<String, Long>().right()
            coEvery { graphRepo.resolveMediaEntityIdsByRatingKeys(any(), any()) } returns emptyMap<String, Long>().right()
            val svc =
                ReportedIssueSyncService(
                    sourceRegistry = gatedRegistry,
                    reportedIssueRepository = repo,
                    mediaGraphReadRepository = graphRepo,
                    userRepository = mockUserRepo(),
                    authAccountRepository = mockAccountRepo(),
                )

            coroutineScope {
                val activeSync = async { svc.syncAll() }
                firstSyncEntered.await()

                // While activeSync holds syncMutex, regular syncAll fails fast with Conflict
                svc.syncAll().shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

                // New issue arrives upstream after activeSync started; webhook calls syncAllAfterActive
                provider.items = listOf(initialIssue, arrivedIssue)
                val cancelledWaiter = launch { svc.syncAllAfterActive() }
                val webhookFollowUp = async { svc.syncAllAfterActive() }
                val stoppingWaiter = async { svc.syncAllAfterActive(shouldProceedAfterWait = { false }) }
                yield()

                cancelledWaiter.cancel()
                cancelledWaiter.join()

                releaseFirstSync.complete(Unit)
                activeSync.await().shouldBeRight()
                val followUpSummary = webhookFollowUp.await().shouldBeRight()
                followUpSummary.syncedCount shouldBe 2
                stoppingWaiter.await().shouldBeRight().skippedReason.shouldNotBeNull()
            }

            repo.records.values.map { it.externalIssueId } shouldContainExactly listOf("iss-1", "iss-2")
            listCallCount.get() shouldBe 2
        }
    })
