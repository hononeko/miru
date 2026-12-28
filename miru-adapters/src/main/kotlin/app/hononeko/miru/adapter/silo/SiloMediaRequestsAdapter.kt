package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalExternalUrl
import app.hononeko.miru.canonical.CanonicalInputValidation
import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.requests.CanonicalMediaRequest
import app.hononeko.miru.requests.CanonicalRequestCapabilities
import app.hononeko.miru.requests.CanonicalRequestEvent
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceStatus
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode

private const val SILO_REQUESTS_MAX_PAGE_SIZE = 50

/**
 * Read-only [CanonicalRequestProvider] targeting Silo's native `/api/v2/admin/requests*` API under
 * the `admin:monitor:read` scope.
 *
 * Silo's `admin:monitor:read` scope is required for realtime `/api/v2/events/ws` tickets (unscoped
 * admin keys receive HTTP 403 on `POST /api/v2/events/ws-ticket`; see Silo-Server/silo-server#7221)
 * and permits read-only request queue access only. Write/triage actions are deferred until Silo
 * exposes a combinable request-moderation scope or Miru adds multi-key support.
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

            CanonicalRequestSourceStatus(
                enabled = true,
                accessMode = CanonicalAccessMode.READ_ONLY,
                effectiveDecisions = emptySet(),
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
                items = collection.items.mapNotNull { it.toCanonicalMediaRequest() },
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
            collection.items.mapNotNull { it.toCanonicalEvent() }
        }

    override fun buildDeepLinkUrl(
        externalRequestId: String?,
        mediaType: CanonicalRequestMediaType?,
        tmdbId: Long?,
    ): String? {
        val externalBase = source.validatedExternalBaseUrl ?: return null
        return "$externalBase/admin/requests"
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

    companion object {
        val CAPABILITIES: CanonicalRequestCapabilities =
            CanonicalRequestCapabilities(
                supportsQueueRead = true,
                supportsCounts = true,
                supportsEvents = true,
                supportedDecisions = emptySet(),
                supportsDeclineReason = false,
                supportsCancelReason = false,
            )
    }
}
