package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalExternalUrl
import app.hononeko.miru.canonical.CanonicalInputValidation
import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.requests.CanonicalMediaRequest
import app.hononeko.miru.requests.CanonicalRequestCapabilities
import app.hononeko.miru.requests.CanonicalRequestDecision
import app.hononeko.miru.requests.CanonicalRequestDecisionKind
import app.hononeko.miru.requests.CanonicalRequestDecisionOutcome
import app.hononeko.miru.requests.CanonicalRequestEvent
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceStatus
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType

private const val SILO_REQUESTS_MAX_PAGE_SIZE = 50
private const val SILO_REQUEST_WRITE_SCOPE_DETAIL =
    "Silo API key lacks permission to manage media requests; switch to an unscoped admin API key in Admin -> Servers."

/**
 * Bidirectional [CanonicalRequestProvider] targeting Silo's native `/api/v2/admin/requests*` API.
 *
 * Distinguishes unscoped administrator API keys (`FULL`, supporting inline Approve / Decline /
 * Retry / Cancel alongside auto-managed `admin:monitor:read` WebSocket tickets) from scoped
 * `admin:monitor:read` keys (`READ_ONLY`) via `GET /api/v2/admin/request-settings`.
 *
 * Shares [SiloMediaServerAdapter]'s hardened [MediaServerHttpClient] (origin guard, `Redirect.NEVER`,
 * `429 Retry-After`, and secret redaction).
 */
internal class SiloMediaRequestsAdapter(
    override val source: CanonicalSourceRef,
    private val baseUrl: String,
    private val sharedHttp: MediaServerHttpClient,
) : CanonicalRequestProvider {
    override val capabilities: CanonicalRequestCapabilities = CAPABILITIES

    override suspend fun fetchStatus(): Either<MiruError, CanonicalRequestSourceStatus> =
        either {
            val counts =
                sharedHttp
                    .executeJson<SiloAdminRequestCountsDto>(
                        url = "$baseUrl/api/v2/admin/requests/counts",
                        method = HttpMethod.Get,
                        operation = "fetch media request counts",
                        notFoundResource = "Silo media request counts",
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()

            val total = counts.needsApproval + counts.inProgress + counts.failed + counts.done
            if (!counts.requestsEnabled) {
                return@either CanonicalRequestSourceStatus(
                    enabled = false,
                    accessMode = CanonicalAccessMode.DISABLED,
                    effectiveDecisions = emptySet(),
                    needsApproval = counts.needsApproval,
                    inProgress = counts.inProgress,
                    failed = counts.failed,
                    done = counts.done,
                    total = total,
                )
            }

            // Probe write-scope availability via GET /api/v2/admin/request-settings:
            // admitted for unscoped admin keys (200) and denied for scoped admin:monitor:read keys (403).
            val writeAccess = probeWriteAccess().bind()
            val accessMode = if (writeAccess) CanonicalAccessMode.FULL else CanonicalAccessMode.READ_ONLY
            val effectiveDecisions =
                if (accessMode == CanonicalAccessMode.FULL) {
                    capabilities.supportedDecisions
                } else {
                    emptySet()
                }

            CanonicalRequestSourceStatus(
                enabled = true,
                accessMode = accessMode,
                effectiveDecisions = effectiveDecisions,
                needsApproval = counts.needsApproval,
                inProgress = counts.inProgress,
                failed = counts.failed,
                done = counts.done,
                total = total,
            )
        }

    override suspend fun fetchRequestsPage(
        cursor: String?,
        pageSize: Int,
    ): Either<MiruError, CanonicalPage<CanonicalMediaRequest>> =
        either {
            val safeLimit = CanonicalInputValidation.validatePageSize(pageSize, SILO_REQUESTS_MAX_PAGE_SIZE).bind()
            val safeCursor = CanonicalInputValidation.validateOpaqueCursor(cursor).bind()
            val collection =
                sharedHttp
                    .executeJson<SiloMediaRequestCollectionDto>(
                        url = "$baseUrl/api/v2/admin/requests",
                        method = HttpMethod.Get,
                        operation = "fetch media requests",
                        notFoundResource = "Silo media requests",
                        mapStatus = ::mapReadStatus,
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
                items = collection.items.orEmpty().mapNotNull { it.toCanonicalMediaRequest() },
                nextCursor = nextCursor,
            )
        }

    override suspend fun fetchRequestEvents(externalRequestId: String): Either<MiruError, List<CanonicalRequestEvent>> =
        either {
            val validId = CanonicalInputValidation.validateExternalId(externalRequestId, "externalRequestId").bind()
            val encodedId = CanonicalExternalUrl.encodeComponent(validId)
            val collection =
                sharedHttp
                    .executeJson<SiloAdminRequestEventCollectionDto>(
                        url = "$baseUrl/api/v2/admin/requests/$encodedId/events",
                        method = HttpMethod.Get,
                        operation = "fetch media request events",
                        notFoundResource = "Silo media request",
                        notFoundId = validId,
                        mapStatus = ::mapReadStatus,
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()
            collection.items.orEmpty().mapNotNull { it.toCanonicalEvent() }
        }

    override fun buildDeepLinkUrl(
        externalRequestId: String?,
        mediaType: CanonicalRequestMediaType?,
        tmdbId: Long?,
        forAdmin: Boolean,
    ): String? {
        val externalBase = source.validatedExternalBaseUrl ?: return null
        return if (forAdmin) "$externalBase/admin/requests" else "$externalBase/requests"
    }

    override suspend fun applyDecision(
        decision: CanonicalRequestDecision,
    ): Either<MiruError, CanonicalRequestDecisionOutcome> =
        either {
            val validId = CanonicalInputValidation.validateExternalId(decision.externalRequestId, "externalRequestId").bind()
            val encodedId = CanonicalExternalUrl.encodeComponent(validId)
            val (actionSegment, rawReason) =
                when (decision) {
                    is CanonicalRequestDecision.Approve -> "approve" to null
                    is CanonicalRequestDecision.Decline -> "decline" to decision.reason
                    is CanonicalRequestDecision.Retry -> "retry" to null
                    is CanonicalRequestDecision.Cancel -> "cancel" to decision.reason
                }
            val reason = CanonicalInputValidation.validateOptionalText(rawReason, "reason").bind()

            val dto =
                sharedHttp
                    .executeJson<SiloMediaRequestDto>(
                        url = "$baseUrl/api/v2/admin/requests/$encodedId/$actionSegment",
                        method = HttpMethod.Post,
                        operation = "${decision.kind.wireValue} media request",
                        notFoundResource = "Silo media request",
                        notFoundId = validId,
                        mapStatus = { status -> mapDecisionStatus(status, decision.kind, validId) },
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        contentType(ContentType.Application.Json)
                        setBody(SiloAdminRequestActionBodyDto(reason = reason))
                    }.bind()

            val mapped =
                dto.toCanonicalMediaRequest()
                    ?: raise(
                        MiruError.UpstreamUnavailable(
                            provider = SiloMediaServerAdapter.PROVIDER_NAME,
                            message = "Silo returned an invalid media request payload after ${decision.kind.wireValue}",
                            reason = UpstreamFailureReason.INVALID_RESPONSE,
                        ),
                    )
            CanonicalRequestDecisionOutcome.Updated(mapped)
        }

    private suspend fun probeWriteAccess(): Either<MiruError, Boolean> =
        either {
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl/api/v2/admin/request-settings",
                        method = HttpMethod.Get,
                        operation = "probe media request write scope",
                        notFoundResource = "Silo media request settings",
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()
            Either.catch { response.bodyAsText() }.fold(ifLeft = {}, ifRight = {})
            when {
                response.status.value in HTTP_SUCCESS_MIN..HTTP_SUCCESS_MAX -> true
                response.status == HttpStatusCode.Forbidden ||
                    response.status == HttpStatusCode.NotFound ||
                    response.status == HttpStatusCode.MethodNotAllowed -> false
                else ->
                    raise(
                        sharedHttp.mapStatusError(
                            status = response.status,
                            operation = "probe media request write scope",
                            notFoundResource = "Silo media request settings",
                        ),
                    )
            }
        }

    private fun mapReadStatus(status: HttpStatusCode): MiruError? =
        when (status) {
            HttpStatusCode.BadRequest,
            HttpStatusCode.UnprocessableEntity,
            ->
                MiruError.ValidationError(
                    message = "Silo rejected media request query parameters (HTTP ${status.value})",
                )
            else -> null
        }

    private fun mapDecisionStatus(
        status: HttpStatusCode,
        kind: CanonicalRequestDecisionKind,
        requestId: String,
    ): MiruError? =
        when (status) {
            HttpStatusCode.BadRequest,
            HttpStatusCode.UnprocessableEntity,
            ->
                MiruError.ValidationError(
                    message = "Silo rejected ${kind.wireValue} for request '$requestId' (HTTP ${status.value})",
                )
            HttpStatusCode.Conflict,
            HttpStatusCode.PreconditionFailed,
            ->
                MiruError.Conflict(
                    message = "Cannot ${kind.wireValue} Silo request '$requestId' in its current state (HTTP ${status.value})",
                )
            HttpStatusCode.Forbidden ->
                MiruError.UpstreamAuthError(
                    provider = SiloMediaServerAdapter.PROVIDER_NAME,
                    message = "Silo denied ${kind.wireValue} for request '$requestId' (HTTP 403)",
                    detail = SILO_REQUEST_WRITE_SCOPE_DETAIL,
                    reason = UpstreamAuthReason.INSUFFICIENT_SCOPE,
                    httpStatusCode = status.value,
                )
            else -> null
        }

    companion object {
        private const val HTTP_SUCCESS_MIN = 200
        private const val HTTP_SUCCESS_MAX = 299

        val CAPABILITIES: CanonicalRequestCapabilities =
            CanonicalRequestCapabilities(
                supportsQueueRead = true,
                supportsCounts = true,
                supportsEvents = true,
                supportedDecisions =
                    setOf(
                        CanonicalRequestDecisionKind.APPROVE,
                        CanonicalRequestDecisionKind.DECLINE,
                        CanonicalRequestDecisionKind.RETRY,
                        CanonicalRequestDecisionKind.CANCEL,
                    ),
                supportsDeclineReason = true,
                supportsCancelReason = true,
            )
    }
}
