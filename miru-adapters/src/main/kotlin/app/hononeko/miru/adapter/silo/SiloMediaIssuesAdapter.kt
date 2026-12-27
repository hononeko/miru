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
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueSourceStatus
import app.hononeko.miru.issues.CanonicalMediaIssue
import app.hononeko.miru.issues.CanonicalMediaIssueDetail
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode

private const val SILO_ISSUES_MAX_PAGE_SIZE = 100
private const val SILO_ISSUES_QUEUE_SCOPE_DETAIL =
    "Silo API key lacks permission to read the reported issues queue; use an unscoped admin API key."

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
            CanonicalIssueSourceStatus(
                enabled = true,
                accessMode = if (queueReadable) CanonicalAccessMode.FULL else CanonicalAccessMode.COUNTS_ONLY,
                effectiveDecisions = emptySet(),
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
            val detail =
                sharedHttp
                    .executeJson<SiloAdminIssueDetailDto>(
                        url = "$baseUrl/api/v2/admin/issues/$encodedId",
                        method = HttpMethod.Get,
                        operation = "fetch reported issue detail",
                        notFoundResource = "Silo reported issue",
                        notFoundId = validId,
                        mapStatus = ::mapQueueStatus,
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()

            detail.toCanonicalIssueDetail()
                ?: raise(
                    MiruError.UpstreamUnavailable(
                        provider = SiloMediaServerAdapter.PROVIDER_NAME,
                        message = "Silo returned an invalid reported issue detail payload for '$validId'",
                        reason = UpstreamFailureReason.INVALID_RESPONSE,
                    ),
                )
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

    private suspend fun probeQueueReadAccess(): Either<MiruError, Boolean> =
        either {
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl/api/v2/admin/issues",
                        method = HttpMethod.Get,
                        operation = "probe reported issues queue access",
                        notFoundResource = "Silo reported issues",
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        parameter("limit", 1)
                    }.bind()
            when {
                response.status.value in HTTP_SUCCESS_MIN..HTTP_SUCCESS_MAX -> true
                response.status == HttpStatusCode.Forbidden -> false
                else ->
                    raise(
                        sharedHttp.mapStatusError(
                            status = response.status,
                            operation = "probe reported issues queue access",
                            notFoundResource = "Silo reported issues",
                        ),
                    )
            }
        }

    private fun mapQueueStatus(status: HttpStatusCode): MiruError? =
        when (status) {
            HttpStatusCode.Forbidden ->
                MiruError.UpstreamAuthError(
                    provider = SiloMediaServerAdapter.PROVIDER_NAME,
                    message = "Silo denied access to reported issues queue (HTTP 403)",
                    detail = SILO_ISSUES_QUEUE_SCOPE_DETAIL,
                    reason = UpstreamAuthReason.INSUFFICIENT_SCOPE,
                    httpStatusCode = status.value,
                )
            HttpStatusCode.BadRequest,
            HttpStatusCode.UnprocessableEntity,
            ->
                MiruError.ValidationError(
                    message = "Silo rejected reported issue query parameters (HTTP ${status.value})",
                )
            else -> null
        }

    companion object {
        private const val HTTP_SUCCESS_MIN = 200
        private const val HTTP_SUCCESS_MAX = 299

        val CAPABILITIES: CanonicalIssueCapabilities =
            CanonicalIssueCapabilities(
                supportsQueueRead = true,
                supportsCounts = true,
                supportsDetail = true,
                supportsPlaybackDiagnostics = true,
                supportsFileInventory = true,
                supportedDecisions = emptySet(),
            )
    }
}
