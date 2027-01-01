package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalInputValidation
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.issues.CanonicalIssueActivity
import app.hononeko.miru.issues.CanonicalIssueDecision
import app.hononeko.miru.issues.CanonicalIssueDecisionKind
import app.hononeko.miru.issues.CanonicalIssueDecisionOutcome
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageDirection
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageRecord
import app.hononeko.miru.persistence.repository.ReportedIssueRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.UUID

private const val MAX_ISSUE_NOTE_LENGTH = 2_000
private const val MAX_ISSUE_REPLY_LENGTH = 2_000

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
    val additions =
        trackerMessages.mapNotNull { msg ->
            val idKey = msg.siloMessageId ?: msg.externalMessageId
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
        compareBy<CanonicalIssueActivity> { it.createdAtMs }.thenBy { it.id },
    )
}

/**
 * Provider-agnostic admin reported-issue triage and reply command service dispatching outbound
 * [CanonicalIssueDecision] actions (resolve, dismiss, reopen, reply) through
 * [CanonicalIssueSourceRegistry] with optimistic revision checks, immediate local cache updates,
 * scope-degradation tracking, and seamless fallback to native `issue_tracker.v1` outbound state
 * when managing tracker-linked issues (MRU-380).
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
        val targetReportId: String?,
    )

    private fun validateDecisionInputs(
        issueId: String,
        kind: CanonicalIssueDecisionKind,
        note: String?,
        message: String?,
        targetReportId: String?,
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
            val validatedReportId =
                targetReportId?.trim()?.takeIf(String::isNotEmpty)?.let { raw ->
                    CanonicalInputValidation.validateExternalId(raw, "targetReportId").bind()
                }
            ValidatedDecisionInputs(
                issueId = normalizedId,
                note = validatedNote,
                message = validatedMessage,
                targetReportId = validatedReportId,
            )
        }

    @Suppress("LongParameterList")
    suspend fun applyDecision(
        principal: MiruPrincipal,
        issueId: String,
        kind: CanonicalIssueDecisionKind,
        note: String? = null,
        message: String? = null,
        targetReportId: String? = null,
        reporterVisible: Boolean = true,
        expectedRevision: String? = null,
    ): Either<MiruError, ReportedIssueDetailResult> =
        either {
            principal.requireAdmin().bind()
            val inputs = validateDecisionInputs(issueId, kind, note, message, targetReportId).bind()

            val existing =
                reportedIssueRepository.findById(inputs.issueId).bind()
                    ?: raise(MiruError.NotFound("Reported issue", inputs.issueId))
            val provider = sourceRegistry.findSource(existing.sourceType, existing.sourceInstanceId).bind()
            val existingStatus =
                reportedIssueRepository.findSourceStatus(existing.sourceType, existing.sourceInstanceId).bind()
            val sourceSettings =
                if (existing.serverId != null) {
                    reportedIssueRepository.findSourceSettings(existing.sourceType, existing.sourceInstanceId).bind()
                } else {
                    null
                }
            if (provider != null) {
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
            } else {
                ensure(existing.trackerManaged) {
                    MiruError.Conflict("Issue source '${existing.sourceType}' is not currently configured")
                }
            }

            val restCanWrite =
                provider != null &&
                    kind in provider.capabilities.supportedDecisions &&
                    existingStatus?.accessMode != CanonicalAccessMode.COUNTS_ONLY &&
                    existingStatus?.accessMode != CanonicalAccessMode.READ_ONLY &&
                    existingStatus?.accessMode != CanonicalAccessMode.DISABLED

            val useTrackerLocalWrite =
                existing.trackerManaged &&
                    (!restCanWrite || (kind == CanonicalIssueDecisionKind.REPLY && !reporterVisible))

            if (!useTrackerLocalWrite) {
                val activeProvider =
                    provider ?: raise(MiruError.Conflict("Issue source '${existing.sourceType}' is not currently configured"))
                ensure(kind in activeProvider.capabilities.supportedDecisions) {
                    MiruError.Conflict(
                        "Issue source '${activeProvider.source.displayName}' does not support '${kind.wireValue}'",
                    )
                }
                ensure(
                    kind in computeAllowedDecisionsForIssue(existing.status, activeProvider.capabilities.supportedDecisions),
                ) {
                    MiruError.Conflict(
                        "Action '${kind.wireValue}' is not allowed for a '${existing.status.wireValue}' issue",
                    )
                }
                if (kind == CanonicalIssueDecisionKind.REPLY && !reporterVisible) {
                    raise(
                        MiruError.Conflict(
                            "Internal admin-only notes require the native Silo issue tracker plugin connection.",
                        ),
                    )
                }
                applyViaRestProvider(
                    principal = principal,
                    existing = existing,
                    provider = activeProvider,
                    kind = kind,
                    validatedNote = inputs.note,
                    validatedMessage = inputs.message,
                    validatedReportId = inputs.targetReportId,
                    expectedRevision = expectedRevision,
                ).bind()
            } else {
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
        }

    @Suppress("LongParameterList")
    private suspend fun applyViaRestProvider(
        principal: MiruPrincipal,
        existing: ReportedIssueCacheRecord,
        provider: CanonicalIssueProvider,
        kind: CanonicalIssueDecisionKind,
        validatedNote: String?,
        validatedMessage: String?,
        validatedReportId: String?,
        expectedRevision: String?,
    ): Either<MiruError, ReportedIssueDetailResult> =
        either {
            val effectiveRevision =
                expectedRevision?.trim()?.takeIf(String::isNotEmpty) ?: existing.revision
            val decision =
                when (kind) {
                    CanonicalIssueDecisionKind.RESOLVE ->
                        CanonicalIssueDecision.Resolve(
                            externalIssueId = existing.externalIssueId,
                            note = validatedNote,
                            expectedRevision = effectiveRevision,
                        )
                    CanonicalIssueDecisionKind.DISMISS ->
                        CanonicalIssueDecision.Dismiss(
                            externalIssueId = existing.externalIssueId,
                            note = validatedNote,
                            expectedRevision = effectiveRevision,
                        )
                    CanonicalIssueDecisionKind.REOPEN ->
                        CanonicalIssueDecision.Reopen(
                            externalIssueId = existing.externalIssueId,
                            expectedRevision = effectiveRevision,
                        )
                    CanonicalIssueDecisionKind.REPLY ->
                        CanonicalIssueDecision.Reply(
                            externalIssueId = existing.externalIssueId,
                            message = validatedMessage.orEmpty(),
                            targetReportId = validatedReportId,
                            reporterVisible = true,
                        )
                }

            val outcome =
                when (val result = provider.applyDecision(decision)) {
                    is Either.Right -> result.value
                    is Either.Left -> {
                        handleUpstreamAuthFailure(provider, result.value).bind()
                        raise(result.value)
                    }
                }

            val nowMs = clock()
            val updatedRecord =
                when (outcome) {
                    is CanonicalIssueDecisionOutcome.Updated -> {
                        val updated = outcome.issue
                        val statusEntry =
                            if (existing.status != updated.status) {
                                CanonicalIssueActivity(
                                    id = "local-status-${idGenerator()}",
                                    kind = "status_change",
                                    audience = "reporter",
                                    authorRole = "admin",
                                    authorName = principal.displayName?.takeIf(String::isNotBlank) ?: principal.username,
                                    body = validatedNote.orEmpty(),
                                    statusFrom = existing.status.wireValue,
                                    statusTo = updated.status.wireValue,
                                    createdAtMs = nowMs,
                                )
                            } else {
                                null
                            }
                        val nextActivity =
                            if (statusEntry != null) existing.detail.activity + statusEntry else existing.detail.activity
                        existing.copy(
                            revision = updated.revision ?: existing.revision,
                            status = updated.status,
                            resolutionNote =
                                if (updated.status == CanonicalIssueStatus.OPEN) {
                                    null
                                } else {
                                    updated.resolutionNote ?: validatedNote ?: existing.resolutionNote
                                },
                            resolvedAtMs =
                                if (updated.status == CanonicalIssueStatus.OPEN) {
                                    null
                                } else {
                                    updated.resolvedAtMs ?: existing.resolvedAtMs ?: nowMs
                                },
                            updatedAtMs = maxOf(existing.updatedAtMs, updated.updatedAtMs, nowMs),
                            syncedAtMs = nowMs,
                            detail = existing.detail.copy(activity = nextActivity),
                        )
                    }
                    is CanonicalIssueDecisionOutcome.Replied -> {
                        val created = outcome.activity
                        val dedupedActivity =
                            if (existing.detail.activity.any { it.id == created.id }) {
                                existing.detail.activity
                            } else {
                                existing.detail.activity + created
                            }
                        existing.copy(
                            updatedAtMs = maxOf(existing.updatedAtMs, created.createdAtMs, nowMs),
                            syncedAtMs = nowMs,
                            detail = existing.detail.copy(activity = dedupedActivity),
                        )
                    }
                }

            val persisted = reportedIssueRepository.upsertOne(updatedRecord).bind()
            adjustStatusCountsAndRestore(
                provider = provider,
                previousStatus = existing.status,
                nextStatus = persisted.status,
                nowMs = nowMs,
            ).bind()
            onMutationCompleted()
            queryService.getIssueDetail(principal, persisted.id).bind()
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
            val authorLabel = principal.displayName?.takeIf(String::isNotBlank) ?: principal.username
            val updatedRecord =
                when (kind) {
                    CanonicalIssueDecisionKind.RESOLVE,
                    CanonicalIssueDecisionKind.DISMISS,
                    CanonicalIssueDecisionKind.REOPEN,
                    -> {
                        val nextStatus =
                            when (kind) {
                                CanonicalIssueDecisionKind.RESOLVE -> CanonicalIssueStatus.RESOLVED
                                CanonicalIssueDecisionKind.DISMISS -> CanonicalIssueStatus.DISMISSED
                                CanonicalIssueDecisionKind.REOPEN -> CanonicalIssueStatus.OPEN
                                CanonicalIssueDecisionKind.REPLY -> existing.status
                            }
                        val statusEntry =
                            CanonicalIssueActivity(
                                id = "tracker-status-${idGenerator()}",
                                kind = "status_change",
                                audience = "reporter",
                                authorRole = "admin",
                                authorName = authorLabel,
                                body = validatedNote.orEmpty(),
                                statusFrom = existing.status.wireValue,
                                statusTo = nextStatus.wireValue,
                                createdAtMs = nowMs,
                            )
                        existing.copy(
                            status = nextStatus,
                            resolutionNote =
                                if (nextStatus == CanonicalIssueStatus.OPEN) {
                                    null
                                } else {
                                    validatedNote ?: existing.resolutionNote
                                },
                            resolvedAtMs =
                                if (nextStatus == CanonicalIssueStatus.OPEN) {
                                    null
                                } else {
                                    existing.resolvedAtMs ?: nowMs
                                },
                            updatedAtMs = maxOf(existing.updatedAtMs, nowMs),
                            syncedAtMs = nowMs,
                            detail = existing.detail.copy(activity = existing.detail.activity + statusEntry),
                        )
                    }
                    CanonicalIssueDecisionKind.REPLY -> {
                        val externalMessageId = idGenerator()
                        reportedIssueRepository
                            .insertTrackerMessage(
                                ReportedIssueTrackerMessageRecord(
                                    externalMessageId = externalMessageId,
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
                        existing.copy(
                            updatedAtMs = maxOf(existing.updatedAtMs, nowMs),
                            syncedAtMs = nowMs,
                        )
                    }
                }

            val persisted = reportedIssueRepository.upsertOne(updatedRecord).bind()
            onMutationCompleted()
            queryService.getIssueDetail(principal, persisted.id).bind()
        }

    private suspend fun handleUpstreamAuthFailure(
        provider: CanonicalIssueProvider,
        error: MiruError,
    ): Either<MiruError.PersistenceError, Unit> =
        either {
            if (error !is MiruError.UpstreamAuthError) return@either
            val source = provider.source
            val existingStatus = reportedIssueRepository.findSourceStatus(source.providerType, source.instanceId).bind()
            val errorMessage = redactIssueSyncError(error)
            val nextMode =
                when (error.reason) {
                    UpstreamAuthReason.INSUFFICIENT_SCOPE -> CanonicalAccessMode.READ_ONLY
                    UpstreamAuthReason.INVALID_CREDENTIALS -> CanonicalAccessMode.UNAVAILABLE
                    UpstreamAuthReason.UNSPECIFIED -> return@either
                }
            reportedIssueRepository
                .upsertSourceStatus(
                    ReportedIssueSourceStatusRecord(
                        sourceType = source.providerType,
                        sourceInstanceId = source.instanceId,
                        serverId = source.serverId,
                        reportingEnabled = existingStatus?.reportingEnabled ?: true,
                        accessMode = nextMode,
                        effectiveDecisions = emptySet(),
                        openCount = existingStatus?.openCount,
                        resolvedCount = existingStatus?.resolvedCount,
                        dismissedCount = existingStatus?.dismissedCount,
                        lastSyncedAtMs = existingStatus?.lastSyncedAtMs,
                        lastError = errorMessage,
                    ),
                ).map {}
                .bind()
        }

    private suspend fun adjustStatusCountsAndRestore(
        provider: CanonicalIssueProvider,
        previousStatus: CanonicalIssueStatus,
        nextStatus: CanonicalIssueStatus,
        nowMs: Long,
    ): Either<MiruError.PersistenceError, Unit> =
        either {
            val source = provider.source
            val existing = reportedIssueRepository.findSourceStatus(source.providerType, source.instanceId).bind()
            val needsRestore =
                existing == null ||
                    existing.accessMode != CanonicalAccessMode.FULL ||
                    existing.lastError != null ||
                    existing.effectiveDecisions != provider.capabilities.supportedDecisions
            if (!needsRestore && previousStatus == nextStatus) return@either

            var open = existing?.openCount
            var resolved = existing?.resolvedCount
            var dismissed = existing?.dismissedCount
            if (previousStatus != nextStatus) {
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
            }

            reportedIssueRepository
                .upsertSourceStatus(
                    ReportedIssueSourceStatusRecord(
                        sourceType = source.providerType,
                        sourceInstanceId = source.instanceId,
                        serverId = source.serverId,
                        reportingEnabled = true,
                        accessMode = CanonicalAccessMode.FULL,
                        effectiveDecisions = provider.capabilities.supportedDecisions,
                        openCount = open,
                        resolvedCount = resolved,
                        dismissedCount = dismissed,
                        lastSyncedAtMs = existing?.lastSyncedAtMs ?: nowMs,
                        lastError = null,
                    ),
                ).map {}
                .bind()
        }
}
