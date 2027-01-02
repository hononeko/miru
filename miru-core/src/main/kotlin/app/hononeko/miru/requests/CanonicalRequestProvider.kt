package app.hononeko.miru.requests

import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import arrow.core.Either
import arrow.core.left
import arrow.core.raise.either
import arrow.core.right

/**
 * Bidirectional Anti-Corruption Layer port for a media request provider (such as Silo or Seerr).
 *
 * Implementations normalize upstream read responses into canonical models and translate typed
 * [CanonicalRequestDecision] commands into native upstream writes.
 */
interface CanonicalRequestProvider {
    val source: CanonicalSourceRef
    val capabilities: CanonicalRequestCapabilities
    val isEnabled: Boolean
        get() = true
    val isTriageAllowed: Boolean
        get() = true

    suspend fun fetchStatus(): Either<MiruError, CanonicalRequestSourceStatus>

    suspend fun fetchRequestsPage(
        cursor: String? = null,
        pageSize: Int = DEFAULT_PAGE_SIZE,
    ): Either<MiruError, CanonicalPage<CanonicalMediaRequest>>

    suspend fun fetchRequestEvents(externalRequestId: String): Either<MiruError, List<CanonicalRequestEvent>> =
        emptyList<CanonicalRequestEvent>().right()

    /**
     * Optional best-effort title/year/poster lookup for providers whose request list payload omits
     * metadata (e.g. Seerr `/api/v1/request`) when a requested title is not yet in Miru's `media_entities`.
     */
    suspend fun fetchMediaTitleInfo(
        mediaType: CanonicalRequestMediaType,
        tmdbId: Long,
    ): Either<MiruError, CanonicalMediaTitleInfo?> = null.right()

    /**
     * Batch variant of [fetchMediaTitleInfo] allowing providers to reuse a single credential
     * resolution and HTTP client across all lookups in one sync pass.
     */
    suspend fun fetchMediaTitleInfoBatch(
        items: List<Pair<CanonicalRequestMediaType, Long>>,
    ): Map<Pair<CanonicalRequestMediaType, Long>, Either<MiruError, CanonicalMediaTitleInfo?>> =
        items.distinct().associateWith { (mediaType, tmdbId) ->
            fetchMediaTitleInfo(mediaType, tmdbId)
        }

    /**
     * Builds a validated browser-reachable deep-link URL using [CanonicalSourceRef.validatedExternalBaseUrl],
     * or returns `null` when no validated external URL is configured (never falls back to internal `baseUrl`).
     */
    fun buildDeepLinkUrl(
        externalRequestId: String? = null,
        mediaType: CanonicalRequestMediaType? = null,
        tmdbId: Long? = null,
        forAdmin: Boolean = true,
    ): String?

    suspend fun applyDecision(decision: CanonicalRequestDecision): Either<MiruError, CanonicalRequestDecisionOutcome> =
        MiruError
            .UpstreamUnavailable(
                provider = source.providerType,
                message = "Provider '${source.providerType}' does not support request decision '${decision.kind.wireValue}'",
                reason = UpstreamFailureReason.UNSUPPORTED_CAPABILITY,
            ).left()

    companion object {
        const val DEFAULT_PAGE_SIZE = 50
    }
}

/**
 * Combined single-pass discovery result from [CanonicalRequestSourceRegistry.discover].
 */
data class CanonicalRequestDiscovery(
    val providers: List<CanonicalRequestProvider>,
    val availability: CanonicalSourceAvailability,
)

/**
 * Composite, non-decrypting, fault-isolated discovery port over all configured media request
 * sources (both media-server facets and enabled external integrations).
 */
interface CanonicalRequestSourceRegistry {
    suspend fun listSources(): Either<MiruError, List<CanonicalRequestProvider>>

    suspend fun findSource(
        providerType: String,
        instanceId: String,
    ): Either<MiruError, CanonicalRequestProvider?>

    suspend fun availability(): Either<MiruError, CanonicalSourceAvailability>

    suspend fun discover(): Either<MiruError, CanonicalRequestDiscovery> =
        either {
            CanonicalRequestDiscovery(
                providers = listSources().bind(),
                availability = availability().bind(),
            )
        }
}
