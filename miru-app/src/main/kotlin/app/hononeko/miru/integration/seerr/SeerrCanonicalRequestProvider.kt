package app.hononeko.miru.integration.seerr

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalInputValidation
import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.requests.CanonicalMediaRequest
import app.hononeko.miru.requests.CanonicalMediaTitleInfo
import app.hononeko.miru.requests.CanonicalRequestCapabilities
import app.hononeko.miru.requests.CanonicalRequestDecision
import app.hononeko.miru.requests.CanonicalRequestDecisionKind
import app.hononeko.miru.requests.CanonicalRequestDecisionOutcome
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceStatus
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure

internal const val SEERR_CURSOR_PREFIX = "seerr:v1:"
internal const val SEERR_MAX_PAGE_SIZE = 200

/** Lazily decrypted runtime credentials passed to Seerr canonical providers only on upstream calls. */
data class SeerrResolvedCredentials(
    val baseUrl: String,
    val apiKey: String,
) {
    override fun toString(): String = "SeerrResolvedCredentials(baseUrl=$baseUrl, apiKey=***)"
}

internal fun decodeSeerrOffsetCursor(cursor: String?): Either<MiruError.ValidationError, Int> =
    either {
        val safeCursor = CanonicalInputValidation.validateOpaqueCursor(cursor).bind() ?: return@either 0
        ensure(safeCursor.startsWith(SEERR_CURSOR_PREFIX)) {
            MiruError.ValidationError(
                message = "Invalid Seerr pagination cursor",
                fieldErrors = mapOf("cursor" to "malformed cursor format"),
            )
        }
        val offset = safeCursor.removePrefix(SEERR_CURSOR_PREFIX).toIntOrNull()
        ensure(offset != null && offset >= 0) {
            MiruError.ValidationError(
                message = "Invalid Seerr pagination cursor",
                fieldErrors = mapOf("cursor" to "offset must be a non-negative integer"),
            )
        }
        offset
    }

internal fun encodeSeerrNextCursor(
    currentSkip: Int,
    rawCount: Int,
    requestedPageSize: Int,
    pageInfo: SeerrPageInfoDto?,
): String? {
    if (rawCount <= 0) return null
    val nextSkip = currentSkip.toLong() + rawCount.toLong()
    if (nextSkip > Int.MAX_VALUE.toLong()) return null
    val page = pageInfo?.page ?: 1
    val totalPages = pageInfo?.pages ?: 0
    val totalResults = pageInfo?.results ?: 0
    val reachedLastPage = totalPages > 0 && page >= totalPages
    val reachedTotalResults = totalResults > 0 && nextSkip >= totalResults.toLong()
    val shortPage = rawCount < requestedPageSize && totalPages == 0 && totalResults == 0
    return if (reachedLastPage || reachedTotalResults || shortPage) {
        null
    } else {
        "$SEERR_CURSOR_PREFIX$nextSkip"
    }
}

/**
 * Bidirectional [CanonicalRequestProvider] backed by [KtorSeerrClient] with lazy credential
 * resolution so non-network metadata/deep-link reads and disabled sources never decrypt API keys.
 */
class SeerrCanonicalRequestProvider(
    override val source: CanonicalSourceRef,
    private val enabled: Boolean,
    private val credentialsResolver: suspend () -> Either<MiruError, SeerrResolvedCredentials>,
    private val client: KtorSeerrClient,
    private val allowTriage: Boolean = true,
) : CanonicalRequestProvider {
    override val capabilities: CanonicalRequestCapabilities = CAPABILITIES
    override val isEnabled: Boolean
        get() = enabled
    override val isTriageAllowed: Boolean
        get() = allowTriage

    override suspend fun fetchStatus(): Either<MiruError, CanonicalRequestSourceStatus> =
        either {
            if (!enabled) {
                return@either CanonicalRequestSourceStatus(
                    enabled = false,
                    accessMode = CanonicalAccessMode.DISABLED,
                    effectiveDecisions = emptySet(),
                )
            }
            val creds = credentialsResolver().bind()
            val counts = client.fetchRequestCounts(baseUrl = creds.baseUrl, apiKey = creds.apiKey).bind()
            // Seerr's /request/count omits a dedicated failed count and its `available` bucket overlaps
            // `completed` and `approved`; leave `failed` and `done` null so downstream cache queries
            // compute exact deduplicated counts without double-counting.
            // Report raw upstream capability here; local `allowTriage` is overlaid at read/triage time.
            CanonicalRequestSourceStatus(
                enabled = true,
                accessMode = CanonicalAccessMode.FULL,
                effectiveDecisions = capabilities.supportedDecisions,
                needsApproval = counts.pending,
                inProgress = counts.processing,
                failed = null,
                done = null,
                total = counts.total,
            )
        }

    override suspend fun fetchRequestsPage(
        cursor: String?,
        pageSize: Int,
    ): Either<MiruError, CanonicalPage<CanonicalMediaRequest>> =
        either {
            val safeTake = CanonicalInputValidation.validatePageSize(pageSize, SEERR_MAX_PAGE_SIZE).bind()
            val skip = decodeSeerrOffsetCursor(cursor).bind()
            ensureEnabled().bind()
            val creds = credentialsResolver().bind()
            val rawPage =
                client
                    .fetchRawRequestsPage(
                        baseUrl = creds.baseUrl,
                        apiKey = creds.apiKey,
                        take = safeTake,
                        skip = skip,
                    ).bind()

            val nextCursor =
                encodeSeerrNextCursor(
                    currentSkip = skip,
                    rawCount = rawPage.results.size,
                    requestedPageSize = safeTake,
                    pageInfo = rawPage.pageInfo,
                )
            CanonicalPage(
                items = rawPage.results.mapNotNull { it.toCanonicalMediaRequest() },
                nextCursor = nextCursor,
                totalResults = rawPage.pageInfo?.results?.takeIf { it >= 0 },
            )
        }

    override suspend fun fetchMediaTitleInfo(
        mediaType: CanonicalRequestMediaType,
        tmdbId: Long,
    ): Either<MiruError, CanonicalMediaTitleInfo?> =
        either {
            if (tmdbId <= 0L) return@either null
            ensureEnabled().bind()
            val creds = credentialsResolver().bind()
            client
                .fetchMediaDetails(
                    baseUrl = creds.baseUrl,
                    apiKey = creds.apiKey,
                    mediaType = mediaType,
                    tmdbId = tmdbId,
                ).bind()
                .toCanonicalTitleInfo()
        }

    override suspend fun fetchMediaTitleInfoBatch(
        items: List<Pair<CanonicalRequestMediaType, Long>>,
    ): Map<Pair<CanonicalRequestMediaType, Long>, Either<MiruError, CanonicalMediaTitleInfo?>> {
        val uniqueItems = items.distinct()
        if (uniqueItems.isEmpty()) return emptyMap()
        val results = LinkedHashMap<Pair<CanonicalRequestMediaType, Long>, Either<MiruError, CanonicalMediaTitleInfo?>>(uniqueItems.size)
        val validItems = mutableListOf<Pair<CanonicalRequestMediaType, Long>>()
        for (item in uniqueItems) {
            if (item.second <= 0L) {
                results[item] = Either.Right(null)
            } else {
                validItems += item
            }
        }
        if (validItems.isEmpty()) return results
        ensureEnabled().onLeft { err ->
            validItems.forEach { results[it] = Either.Left(err) }
            return results
        }
        val creds =
            credentialsResolver().fold(
                ifLeft = { err ->
                    validItems.forEach { results[it] = Either.Left(err) }
                    return results
                },
                ifRight = { it },
            )
        val rawResults =
            client.fetchMediaDetailsBatch(
                baseUrl = creds.baseUrl,
                apiKey = creds.apiKey,
                items = validItems,
            )
        for (item in validItems) {
            results[item] =
                rawResults[item]?.map { dto -> dto.toCanonicalTitleInfo() }
                    ?: Either.Right(null)
        }
        return results
    }

    override fun buildDeepLinkUrl(
        externalRequestId: String?,
        mediaType: CanonicalRequestMediaType?,
        tmdbId: Long?,
        forAdmin: Boolean,
    ): String? {
        val externalBase = source.validatedExternalBaseUrl ?: return null
        if (mediaType != null && tmdbId != null && tmdbId > 0L) {
            return "$externalBase/${mediaType.wireValue}/$tmdbId"
        }
        return "$externalBase/requests"
    }

    override suspend fun applyDecision(
        decision: CanonicalRequestDecision,
    ): Either<MiruError, CanonicalRequestDecisionOutcome> =
        either {
            if (decision.kind !in capabilities.supportedDecisions) {
                raise(
                    MiruError.UpstreamUnavailable(
                        provider = source.providerType,
                        message = "Seerr does not support request decision '${decision.kind.wireValue}'",
                        reason = UpstreamFailureReason.UNSUPPORTED_CAPABILITY,
                    ),
                )
            }
            val validId = CanonicalInputValidation.validateExternalId(decision.externalRequestId, "externalRequestId").bind()
            ensureEnabled().bind()
            ensure(allowTriage) {
                MiruError.Conflict("Inline triage actions are disabled for Seerr in Admin -> Integrations")
            }
            val creds = credentialsResolver().bind()
            if (decision is CanonicalRequestDecision.Cancel) {
                client
                    .deleteRequest(
                        baseUrl = creds.baseUrl,
                        apiKey = creds.apiKey,
                        requestId = validId,
                    ).bind()
                return@either CanonicalRequestDecisionOutcome.Removed
            }
            val updated =
                client
                    .applyRequestAction(
                        baseUrl = creds.baseUrl,
                        apiKey = creds.apiKey,
                        requestId = validId,
                        actionSegment = decision.kind.wireValue,
                    ).bind()
            val mapped =
                updated.toCanonicalMediaRequest()
                    ?: raise(
                        MiruError.UpstreamUnavailable(
                            provider = source.providerType,
                            message = "Seerr returned an invalid media request payload after ${decision.kind.wireValue}",
                            reason = UpstreamFailureReason.INVALID_RESPONSE,
                        ),
                    )
            CanonicalRequestDecisionOutcome.Updated(mapped)
        }

    private fun ensureEnabled(): Either<MiruError, Unit> =
        either {
            ensure(enabled) {
                MiruError.Conflict("Seerr integration is disabled")
            }
        }

    companion object {
        val CAPABILITIES: CanonicalRequestCapabilities =
            CanonicalRequestCapabilities(
                supportsQueueRead = true,
                supportsCounts = true,
                supportsEvents = false,
                supportedDecisions =
                    setOf(
                        CanonicalRequestDecisionKind.APPROVE,
                        CanonicalRequestDecisionKind.DECLINE,
                        CanonicalRequestDecisionKind.RETRY,
                        CanonicalRequestDecisionKind.CANCEL,
                    ),
                supportsDeclineReason = false,
                supportsCancelReason = false,
            )
    }
}
