package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalInputValidation
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueActivity
import app.hononeko.miru.issues.CanonicalIssueDecisionKind
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.persistence.model.AdminTrackerStatusDecisionOutcome
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageDirection
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageRecord
import app.hononeko.miru.persistence.repository.ReportedIssueRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.UUID

private const val MAX_ISSUE_NOTE_LENGTH = 2_000
private const val MAX_ISSUE_REPLY_LENGTH = 2_000
private const val MAX_AUTHOR_LABEL_LENGTH = 200

internal val TRACKER_MANAGED_ISSUE_DECISIONS: Set<CanonicalIssueDecisionKind> =
    setOf(
        CanonicalIssueDecisionKind.RESOLVE,
        CanonicalIssueDecisionKind.REOPEN,
        CanonicalIssueDecisionKind.DISMISS,
        CanonicalIssueDecisionKind.REPLY,
    )

internal fun computeAllowedDecisionsForIssue(
    status: CanonicalIssueStatus,
    effectiveDecisions: Set<CanonicalIssueDecisionKind>,
): Set<CanonicalIssueDecisionKind> {
    if (effectiveDecisions.isEmpty()) return emptySet()
    val stateCandidates =
        when (status) {
            CanonicalIssueStatus.OPEN ->
                setOf(
                    CanonicalIssueDecisionKind.RESOLVE,
                    CanonicalIssueDecisionKind.DISMISS,
                    CanonicalIssueDecisionKind.REPLY,
                )
            CanonicalIssueStatus.RESOLVED,
            CanonicalIssueStatus.DISMISSED,
            ->
                setOf(
                    CanonicalIssueDecisionKind.REOPEN,
                    CanonicalIssueDecisionKind.REPLY,
                )
        }
    return effectiveDecisions.intersect(stateCandidates)
}

internal fun mergeTrackerMessagesIntoActivity(
    existingActivity: List<CanonicalIssueActivity>,
    trackerMessages: List<ReportedIssueTrackerMessageRecord>,
): List<CanonicalIssueActivity> {
    if (trackerMessages.isEmpty()) return existingActivity
    val existingIds = existingActivity.mapTo(HashSet(existingActivity.size)) { it.id }
    val sortMetaById = HashMap<String, Pair<Long, Long>>(trackerMessages.size)
    val additions =
        trackerMessages.mapNotNull { msg ->
            val idKey = msg.siloMessageId ?: msg.externalMessageId
            sortMetaById[msg.externalMessageId] = (msg.siloSeq ?: Long.MAX_VALUE) to msg.cursorId
            if (idKey in existingIds || msg.externalMessageId in existingIds) {
                null
            } else {
                CanonicalIssueActivity(
                    id = msg.externalMessageId,
                    kind = "comment",
                    audience = if (msg.reporterVisible) "reporter" else "internal",
                    authorRole = msg.authorRole,
                    authorName = msg.authorLabel,
                    body = msg.body,
                    createdAtMs = msg.createdAtMs,
                )
            }
        }
    if (additions.isEmpty()) return existingActivity
    return (existingActivity + additions).sortedWith(
        compareBy<CanonicalIssueActivity> { it.createdAtMs }
            .thenBy { sortMetaById[it.id]?.first ?: Long.MAX_VALUE }
            .thenBy { sortMetaById[it.id]?.second ?: Long.MAX_VALUE }
            .thenBy { it.id },
    )
}

/**
 * Admin reported-issue triage and reply command service for issues managed via the native
 * `issue_tracker.v1` + `IssueTrackerMessages` plugin protocol (`silo-plugin-miru`, MRU-380).
 *
 * Non-tracker issues remain strictly read-only in Miru; tracker-managed issues update local
 * authoritative state (status, resolution note, outbound cursor-ordered replies/internal notes)
 * which `silo-plugin-miru` reconciles cleanly via `GetIssues` and `GetMessages`.
 */
class ReportedIssueTriageService(
    private val sourceRegistry: CanonicalIssueSourceRegistry,
    private val reportedIssueRepository: ReportedIssueRepository,
    private val queryService: ReportedIssueQueryService,
    private val onMutationCompleted: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    private data class ValidatedDecisionInputs(
        val issueId: String,
        val note: String?,
        val message: String?,
    )

    private fun validateDecisionInputs(
        issueId: String,
        kind: CanonicalIssueDecisionKind,
        note: String?,
        message: String?,
    ): Either<MiruError, ValidatedDecisionInputs> =
        either {
            val normalizedId = issueId.trim()
            ensure(normalizedId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid issue id",
                    fieldErrors = mapOf("id" to "must not be blank"),
                )
            }
            val validatedNote =
                CanonicalInputValidation
                    .validateOptionalText(rawText = note, fieldName = "note", maxLength = MAX_ISSUE_NOTE_LENGTH)
                    .bind()
            val validatedMessage =
                if (kind == CanonicalIssueDecisionKind.REPLY) {
                    val text =
                        CanonicalInputValidation
                            .validateOptionalText(
                                rawText = message,
                                fieldName = "message",
                                maxLength = MAX_ISSUE_REPLY_LENGTH,
                            ).bind()
                    ensure(!text.isNullOrBlank()) {
                        MiruError.ValidationError(
                            message = "Reply message must not be blank",
                            fieldErrors = mapOf("message" to "must not be blank"),
                        )
                    }
                    text
                } else {
                    null
                }
            ValidatedDecisionInputs(
                issueId = normalizedId,
                note = validatedNote,
                message = validatedMessage,
            )
        }

    @Suppress("LongParameterList")
    suspend fun applyDecision(
        principal: MiruPrincipal,
        issueId: String,
        kind: CanonicalIssueDecisionKind,
        note: String? = null,
        message: String? = null,
        reporterVisible: Boolean = true,
    ): Either<MiruError, ReportedIssueDetailResult> =
        either {
            principal.requireAdmin().bind()
            val inputs = validateDecisionInputs(issueId, kind, note, message).bind()

            val existing =
                reportedIssueRepository.findById(inputs.issueId).bind()
                    ?: raise(MiruError.NotFound("Reported issue", inputs.issueId))
            val provider =
                sourceRegistry.findSource(existing.sourceType, existing.sourceInstanceId).bind()
                    ?: raise(MiruError.Conflict("Issue source '${existing.sourceType}' is not currently configured"))
            val existingStatus =
                reportedIssueRepository.findSourceStatus(existing.sourceType, existing.sourceInstanceId).bind()
            val sourceSettings =
                if (existing.serverId != null) {
                    reportedIssueRepository.findSourceSettings(existing.sourceType, existing.sourceInstanceId).bind()
                } else {
                    null
                }
            val isSourceEnabled =
                if (provider.source.serverId != null) {
                    sourceSettings?.enabled != false && provider.isEnabled
                } else {
                    provider.isEnabled
                }
            ensure(isSourceEnabled) {
                MiruError.Conflict(
                    "Reported issues are disabled for '${provider.source.displayName}' in Admin -> Integrations",
                )
            }
            val upstreamDisabled =
                existingStatus != null &&
                    (existingStatus.accessMode == CanonicalAccessMode.DISABLED || !existingStatus.reportingEnabled)
            ensure(!upstreamDisabled) {
                MiruError.Conflict(
                    "Reported issues are currently disabled on '${provider.source.displayName}'.",
                )
            }
            ensure(existing.trackerManaged) {
                MiruError.Conflict(
                    "Inline triage and replies require the native Silo issue tracker plugin (silo-plugin-miru).",
                )
            }
            ensure(kind in computeAllowedDecisionsForIssue(existing.status, TRACKER_MANAGED_ISSUE_DECISIONS)) {
                MiruError.Conflict(
                    "Action '${kind.wireValue}' is not allowed for a '${existing.status.wireValue}' issue",
                )
            }

            applyViaTrackerManagedState(
                principal = principal,
                existing = existing,
                kind = kind,
                validatedNote = inputs.note,
                validatedMessage = inputs.message,
                reporterVisible = reporterVisible,
            ).bind()
        }

    @Suppress("LongParameterList")
    private suspend fun applyViaTrackerManagedState(
        principal: MiruPrincipal,
        existing: ReportedIssueCacheRecord,
        kind: CanonicalIssueDecisionKind,
        validatedNote: String?,
        validatedMessage: String?,
        reporterVisible: Boolean,
    ): Either<MiruError, ReportedIssueDetailResult> =
        either {
            val nowMs = clock()
            val authorLabel = resolveAuthorLabel(principal)
            if (kind == CanonicalIssueDecisionKind.REPLY) {
                reportedIssueRepository
                    .insertTrackerMessage(
                        ReportedIssueTrackerMessageRecord(
                            externalMessageId = idGenerator(),
                            issueId = existing.id,
                            sourceType = existing.sourceType,
                            sourceInstanceId = existing.sourceInstanceId,
                            direction = ReportedIssueTrackerMessageDirection.OUTBOUND,
                            siloMessageId = null,
                            authorRole = "admin",
                            authorLabel = authorLabel,
                            body = validatedMessage.orEmpty(),
                            reporterVisible = reporterVisible,
                            createdAtMs = nowMs,
                        ),
                    ).map {}
                    .bind()
                reportedIssueRepository
                    .touchIssueUpdatedAt(
                        issueId = existing.id,
                        updatedAtMs = nowMs,
                        syncedAtMs = nowMs,
                    ).map {}
                    .bind()
                onMutationCompleted()
                return@either queryService.getIssueDetail(principal, existing.id).bind()
            }

            val nextStatus =
                when (kind) {
                    CanonicalIssueDecisionKind.RESOLVE -> CanonicalIssueStatus.RESOLVED
                    CanonicalIssueDecisionKind.DISMISS -> CanonicalIssueStatus.DISMISSED
                    CanonicalIssueDecisionKind.REOPEN -> CanonicalIssueStatus.OPEN
                    CanonicalIssueDecisionKind.REPLY -> existing.status
                }
            val applied =
                when (
                    val outcome =
                        reportedIssueRepository
                            .applyAdminTrackerStatusDecision(
                                issueId = existing.id,
                                nextStatus = nextStatus,
                                resolutionNote = validatedNote,
                                authorLabel = authorLabel,
                                activityId = "tracker-status-${idGenerator()}",
                                nowMs = nowMs,
                            ).bind()
                ) {
                    AdminTrackerStatusDecisionOutcome.NotFound ->
                        raise(MiruError.NotFound("Reported issue", existing.id))
                    AdminTrackerStatusDecisionOutcome.NotTrackerManaged ->
                        raise(
                            MiruError.Conflict(
                                "Inline triage and replies require the native Silo issue tracker plugin (silo-plugin-miru).",
                            ),
                        )
                    is AdminTrackerStatusDecisionOutcome.InvalidTransition ->
                        raise(
                            MiruError.Conflict(
                                "Action '${kind.wireValue}' is not allowed for a '${outcome.currentStatus.wireValue}' issue",
                            ),
                        )
                    is AdminTrackerStatusDecisionOutcome.Applied -> outcome
                }

            val persisted = applied.record
            adjustTrackerSourceCounts(
                sourceType = persisted.sourceType,
                sourceInstanceId = persisted.sourceInstanceId,
                previousStatus = applied.previousStatus,
                nextStatus = persisted.status,
            ).bind()
            onMutationCompleted()
            queryService.getIssueDetail(principal, persisted.id).bind()
        }

    private suspend fun adjustTrackerSourceCounts(
        sourceType: String,
        sourceInstanceId: String,
        previousStatus: CanonicalIssueStatus,
        nextStatus: CanonicalIssueStatus,
    ): Either<MiruError.PersistenceError, Unit> =
        either {
            if (previousStatus == nextStatus) return@either
            val existing = reportedIssueRepository.findSourceStatus(sourceType, sourceInstanceId).bind() ?: return@either
            if (existing.accessMode == CanonicalAccessMode.COUNTS_ONLY) return@either
            var open = existing.openCount
            var resolved = existing.resolvedCount
            var dismissed = existing.dismissedCount
            when (previousStatus) {
                CanonicalIssueStatus.OPEN -> open = open?.let { (it - 1).coerceAtLeast(0) }
                CanonicalIssueStatus.RESOLVED -> resolved = resolved?.let { (it - 1).coerceAtLeast(0) }
                CanonicalIssueStatus.DISMISSED -> dismissed = dismissed?.let { (it - 1).coerceAtLeast(0) }
            }
            when (nextStatus) {
                CanonicalIssueStatus.OPEN -> open = open?.let { it + 1 }
                CanonicalIssueStatus.RESOLVED -> resolved = resolved?.let { it + 1 }
                CanonicalIssueStatus.DISMISSED -> dismissed = dismissed?.let { it + 1 }
            }
            reportedIssueRepository
                .upsertSourceStatus(
                    existing.copy(
                        openCount = open,
                        resolvedCount = resolved,
                        dismissedCount = dismissed,
                    ),
                ).map {}
                .bind()
        }

    private fun resolveAuthorLabel(principal: MiruPrincipal): String =
        (principal.displayName?.takeIf(String::isNotBlank) ?: principal.username)
            .trim()
            .take(MAX_AUTHOR_LABEL_LENGTH)
}
