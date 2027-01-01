package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalExternalUrl
import app.hononeko.miru.canonical.CanonicalInputValidation
import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.issues.CanonicalIssueCapabilities
import app.hononeko.miru.issues.CanonicalIssueDecision
import app.hononeko.miru.issues.CanonicalIssueDecisionKind
import app.hononeko.miru.issues.CanonicalIssueDecisionOutcome
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueSourceStatus
import app.hononeko.miru.issues.CanonicalMediaIssue
import app.hononeko.miru.issues.CanonicalMediaIssueDetail
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType

private const val SILO_ISSUES_MAX_PAGE_SIZE = 100
private const val SILO_ISSUE_MAX_TEXT_LENGTH = 2_000
private const val HTTP_PRECONDITION_REQUIRED = 428
private const val SILO_ISSUES_QUEUE_SCOPE_DETAIL =
    "Silo API key lacks permission to read the reported issues queue; use an unscoped admin API key."
private const val SILO_ISSUES_WRITE_SCOPE_DETAIL =
    "Silo API key lacks permission to manage reported issues; switch to an unscoped admin API key in Admin -> Servers."

/**
 * [CanonicalIssueProvider] targeting Silo's native `/api/v2/admin/issues*` API.
 *
 * Classifies `admin:monitor:read` keys (which can read `/admin/issues/counts` but receive HTTP 403
 * on `/admin/issues`) as [CanonicalAccessMode.COUNTS_ONLY] without faulting server reachability.
 */
internal class SiloMediaIssuesAdapter(
    override val source: CanonicalSourceRef,
    private val baseUrl: String,
    private val sharedHttp: MediaServerHttpClient,
    private val keyScopeState: SiloKeyScopeState = SiloKeyScopeState(),
) : CanonicalIssueProvider {
    override val capabilities: CanonicalIssueCapabilities = CAPABILITIES

    override suspend fun fetchStatus(): Either<MiruError, CanonicalIssueSourceStatus> =
        either {
            val counts =
                sharedHttp
                    .executeJson<SiloAdminIssueCountsDto>(
                        url = "$baseUrl/api/v2/admin/issues/counts",
                        method = HttpMethod.Get,
                        operation = "fetch reported issue counts",
                        notFoundResource = "Silo reported issue counts",
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()

            if (!counts.enabled) {
                return@either CanonicalIssueSourceStatus(
                    enabled = false,
                    accessMode = CanonicalAccessMode.DISABLED,
                    effectiveDecisions = emptySet(),
                    open = counts.open,
                    resolved = counts.resolved,
                    dismissed = counts.dismissed,
                )
            }

            val queueReadable = probeQueueReadAccess().bind()
            if (!queueReadable) {
                return@either CanonicalIssueSourceStatus(
                    enabled = true,
                    accessMode = CanonicalAccessMode.COUNTS_ONLY,
                    effectiveDecisions = emptySet(),
                    open = counts.open,
                    resolved = counts.resolved,
                    dismissed = counts.dismissed,
                )
            }
            val writeDenied = keyScopeState.isDenied(SiloScopeCapability.ISSUES_WRITE)
            CanonicalIssueSourceStatus(
                enabled = true,
                accessMode = if (writeDenied) CanonicalAccessMode.READ_ONLY else CanonicalAccessMode.FULL,
                effectiveDecisions = if (writeDenied) emptySet() else capabilities.supportedDecisions,
                open = counts.open,
                resolved = counts.resolved,
                dismissed = counts.dismissed,
            )
        }

    override suspend fun fetchIssuesPage(
        cursor: String?,
        pageSize: Int,
    ): Either<MiruError, CanonicalPage<CanonicalMediaIssue>> =
        either {
            val safeLimit = CanonicalInputValidation.validatePageSize(pageSize, SILO_ISSUES_MAX_PAGE_SIZE).bind()
            val safeCursor = CanonicalInputValidation.validateOpaqueCursor(cursor).bind()
            val collection =
                sharedHttp
                    .executeJson<SiloAdminIssueCollectionDto>(
                        url = "$baseUrl/api/v2/admin/issues",
                        method = HttpMethod.Get,
                        operation = "fetch reported issues",
                        notFoundResource = "Silo reported issues",
                        mapStatus = ::mapQueueStatus,
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        parameter("limit", safeLimit)
                        if (safeCursor != null) {
                            parameter("cursor", safeCursor)
                        }
                    }.bind()

            val nextCursor =
                if (collection.page?.hasMore == true) {
                    collection.page.nextCursor?.trim()?.takeIf(String::isNotEmpty)
                } else {
                    null
                }
            CanonicalPage(
                items = collection.items.mapNotNull { it.toCanonicalIssue() },
                nextCursor = nextCursor,
            )
        }

    override suspend fun fetchIssueDetail(externalIssueId: String): Either<MiruError, CanonicalMediaIssueDetail> =
        either {
            val validId = CanonicalInputValidation.validateExternalId(externalIssueId, "externalIssueId").bind()
            val encodedId = CanonicalExternalUrl.encodeComponent(validId)
            val response =
                sharedHttp
                    .executeRequest(
                        url = "$baseUrl/api/v2/admin/issues/$encodedId",
                        method = HttpMethod.Get,
                        operation = "fetch reported issue detail",
                        notFoundResource = "Silo reported issue",
                        notFoundId = validId,
                        mapStatus = ::mapQueueStatus,
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()
            val headerEtag = response.headers[HttpHeaders.ETag]?.trim()?.takeIf(String::isNotEmpty)
            val bodyText = sharedHttp.readBodyText(response, "fetch reported issue detail").bind()
            val detail = sharedHttp.decodeJson<SiloAdminIssueDetailDto>(bodyText, "fetch reported issue detail").bind()

            val mapped =
                detail.toCanonicalIssueDetail()
                    ?: raise(
                        MiruError.UpstreamUnavailable(
                            provider = SiloMediaServerAdapter.PROVIDER_NAME,
                            message = "Silo returned an invalid reported issue detail payload for '$validId'",
                            reason = UpstreamFailureReason.INVALID_RESPONSE,
                        ),
                    )
            val effectiveRevision = headerEtag ?: mapped.issue.revision
            if (effectiveRevision != mapped.issue.revision) {
                mapped.copy(issue = mapped.issue.copy(revision = effectiveRevision))
            } else {
                mapped
            }
        }

    override fun buildDeepLinkUrl(externalIssueId: String?): String? {
        val externalBase = source.validatedExternalBaseUrl ?: return null
        val trimmedId = externalIssueId?.trim()?.takeIf(String::isNotEmpty)
        return if (trimmedId != null) {
            "$externalBase/admin/issues?issue=${CanonicalExternalUrl.encodeComponent(trimmedId)}"
        } else {
            "$externalBase/admin/issues"
        }
    }

    override suspend fun applyDecision(
        decision: CanonicalIssueDecision,
    ): Either<MiruError, CanonicalIssueDecisionOutcome> =
        when (decision) {
            is CanonicalIssueDecision.Resolve ->
                applyStatusUpdate(
                    externalIssueId = decision.externalIssueId,
                    kind = decision.kind,
                    targetStatus = "resolved",
                    rawNote = decision.note,
                    expectedRevision = decision.expectedRevision,
                )
            is CanonicalIssueDecision.Dismiss ->
                applyStatusUpdate(
                    externalIssueId = decision.externalIssueId,
                    kind = decision.kind,
                    targetStatus = "dismissed",
                    rawNote = decision.note,
                    expectedRevision = decision.expectedRevision,
                )
            is CanonicalIssueDecision.Reopen ->
                applyStatusUpdate(
                    externalIssueId = decision.externalIssueId,
                    kind = decision.kind,
                    targetStatus = "open",
                    rawNote = null,
                    expectedRevision = decision.expectedRevision,
                )
            is CanonicalIssueDecision.Reply ->
                applyReply(decision)
        }

    private suspend fun applyStatusUpdate(
        externalIssueId: String,
        kind: CanonicalIssueDecisionKind,
        targetStatus: String,
        rawNote: String?,
        expectedRevision: String?,
    ): Either<MiruError, CanonicalIssueDecisionOutcome> =
        either {
            val validId = CanonicalInputValidation.validateExternalId(externalIssueId, "externalIssueId").bind()
            val note =
                CanonicalInputValidation
                    .validateOptionalText(
                        rawText = rawNote,
                        fieldName = "note",
                        maxLength = SILO_ISSUE_MAX_TEXT_LENGTH,
                    ).bind()
            val etag =
                expectedRevision?.trim()?.takeIf(String::isNotEmpty)
                    ?: fetchIssueDetail(validId).bind().issue.revision?.trim()?.takeIf(String::isNotEmpty)
                    ?: raise(
                        MiruError.Conflict(
                            "Silo reported issue '$validId' is missing an ETag revision; refresh and try again.",
                        ),
                    )
            val encodedId = CanonicalExternalUrl.encodeComponent(validId)
            val response =
                sharedHttp
                    .executeRequest(
                        url = "$baseUrl/api/v2/admin/issues/$encodedId",
                        method = HttpMethod.Patch,
                        operation = "${kind.wireValue} reported issue",
                        notFoundResource = "Silo reported issue",
                        notFoundId = validId,
                        mapStatus = { status -> mapDecisionStatus(status, kind, validId) },
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        header(HttpHeaders.IfMatch, etag)
                        contentType(ContentType.Application.Json)
                        setBody(SiloAdminIssueUpdateBodyDto(status = targetStatus, note = note))
                    }.bind()
            val headerEtag = response.headers[HttpHeaders.ETag]?.trim()?.takeIf(String::isNotEmpty)
            val bodyText = sharedHttp.readBodyText(response, "${kind.wireValue} reported issue").bind()
            val updated = sharedHttp.decodeJson<SiloAdminIssueDto>(bodyText, "${kind.wireValue} reported issue").bind()
            val mapped =
                updated.toCanonicalIssue()
                    ?: raise(
                        MiruError.UpstreamUnavailable(
                            provider = SiloMediaServerAdapter.PROVIDER_NAME,
                            message = "Silo returned an invalid reported issue payload after ${kind.wireValue}",
                            reason = UpstreamFailureReason.INVALID_RESPONSE,
                        ),
                    )
            keyScopeState.markAllowed(SiloScopeCapability.ISSUES_WRITE)
            val effectiveRevision = headerEtag ?: mapped.revision
            CanonicalIssueDecisionOutcome.Updated(
                if (effectiveRevision != mapped.revision) mapped.copy(revision = effectiveRevision) else mapped,
            )
        }

    private suspend fun applyReply(
        decision: CanonicalIssueDecision.Reply,
    ): Either<MiruError, CanonicalIssueDecisionOutcome> =
        either {
            val validId = CanonicalInputValidation.validateExternalId(decision.externalIssueId, "externalIssueId").bind()
            val body =
                CanonicalInputValidation
                    .validateOptionalText(
                        rawText = decision.message,
                        fieldName = "message",
                        maxLength = SILO_ISSUE_MAX_TEXT_LENGTH,
                    ).bind()
            ensure(!body.isNullOrBlank()) {
                MiruError.ValidationError(
                    message = "Reply message must not be blank",
                    fieldErrors = mapOf("message" to "must not be blank"),
                )
            }
            val reportId =
                decision.targetReportId?.trim()?.takeIf(String::isNotEmpty)?.let { rawReportId ->
                    CanonicalInputValidation.validateExternalId(rawReportId, "targetReportId").bind()
                }
            val encodedId = CanonicalExternalUrl.encodeComponent(validId)
            val created =
                sharedHttp
                    .executeJson<SiloAdminIssueActivityDto>(
                        url = "$baseUrl/api/v2/admin/issues/$encodedId/replies",
                        method = HttpMethod.Post,
                        operation = "reply to reported issue",
                        notFoundResource = "Silo reported issue",
                        notFoundId = validId,
                        mapStatus = { status -> mapDecisionStatus(status, decision.kind, validId) },
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        contentType(ContentType.Application.Json)
                        setBody(SiloAdminIssueReplyBodyDto(body = body, reportId = reportId))
                    }.bind()
            val mapped =
                created.toCanonicalActivity()
                    ?: raise(
                        MiruError.UpstreamUnavailable(
                            provider = SiloMediaServerAdapter.PROVIDER_NAME,
                            message = "Silo returned an invalid issue reply payload for '$validId'",
                            reason = UpstreamFailureReason.INVALID_RESPONSE,
                        ),
                    )
            keyScopeState.markAllowed(SiloScopeCapability.ISSUES_WRITE)
            CanonicalIssueDecisionOutcome.Replied(mapped)
        }

    private fun mapDecisionStatus(
        status: HttpStatusCode,
        kind: CanonicalIssueDecisionKind,
        issueId: String,
    ): MiruError? =
        when (status) {
            HttpStatusCode.BadRequest,
            HttpStatusCode.UnprocessableEntity,
            ->
                MiruError.ValidationError(
                    message = "Silo rejected ${kind.wireValue} for issue '$issueId' (HTTP ${status.value})",
                )
            HttpStatusCode.Conflict,
            HttpStatusCode.PreconditionFailed,
            HttpStatusCode.fromValue(HTTP_PRECONDITION_REQUIRED),
            ->
                MiruError.Conflict(
                    message =
                        "Silo issue '$issueId' changed since it was last synced (HTTP ${status.value}); " +
                            "refresh the issue and try again.",
                )
            HttpStatusCode.Forbidden -> {
                keyScopeState.markDenied(SiloScopeCapability.ISSUES_WRITE)
                MiruError.UpstreamAuthError(
                    provider = SiloMediaServerAdapter.PROVIDER_NAME,
                    message = "Silo denied ${kind.wireValue} for issue '$issueId' (HTTP 403)",
                    detail = SILO_ISSUES_WRITE_SCOPE_DETAIL,
                    reason = UpstreamAuthReason.INSUFFICIENT_SCOPE,
                    httpStatusCode = status.value,
                )
            }
            else -> null
        }

    private suspend fun probeQueueReadAccess(): Either<MiruError, Boolean> =
        either {
            keyScopeState.get(SiloScopeCapability.ISSUES_QUEUE_READ)?.let { return@either it }
            val scopeGen = keyScopeState.currentGeneration()
            val allowed =
                probeSiloAccess(
                    sharedHttp = sharedHttp,
                    url = "$baseUrl/api/v2/admin/issues",
                    operation = "probe reported issues queue access",
                    notFoundResource = "Silo reported issues",
                    deniedStatuses = ISSUES_QUEUE_DENIED_STATUSES,
                ) {
                    header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    parameter("limit", 1)
                }.bind()
            keyScopeState.recordIfGeneration(scopeGen, SiloScopeCapability.ISSUES_QUEUE_READ, allowed)
            allowed
        }

    private fun mapQueueStatus(status: HttpStatusCode): MiruError? =
        when (status) {
            HttpStatusCode.Forbidden -> {
                keyScopeState.markDenied(SiloScopeCapability.ISSUES_QUEUE_READ)
                MiruError.UpstreamAuthError(
                    provider = SiloMediaServerAdapter.PROVIDER_NAME,
                    message = "Silo denied access to reported issues queue (HTTP 403)",
                    detail = SILO_ISSUES_QUEUE_SCOPE_DETAIL,
                    reason = UpstreamAuthReason.INSUFFICIENT_SCOPE,
                    httpStatusCode = status.value,
                )
            }
            HttpStatusCode.BadRequest,
            HttpStatusCode.UnprocessableEntity,
            ->
                MiruError.ValidationError(
                    message = "Silo rejected reported issue query parameters (HTTP ${status.value})",
                )
            else -> null
        }

    companion object {
        private val ISSUES_QUEUE_DENIED_STATUSES = setOf(HttpStatusCode.Forbidden)

        val CAPABILITIES: CanonicalIssueCapabilities =
            CanonicalIssueCapabilities(
                supportsQueueRead = true,
                supportsCounts = true,
                supportsDetail = true,
                supportsPlaybackDiagnostics = true,
                supportsFileInventory = true,
                supportedDecisions =
                    setOf(
                        CanonicalIssueDecisionKind.RESOLVE,
                        CanonicalIssueDecisionKind.REOPEN,
                        CanonicalIssueDecisionKind.DISMISS,
                        CanonicalIssueDecisionKind.REPLY,
                    ),
            )
    }
}
