package app.hononeko.miru.issues

import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import arrow.core.Either
import arrow.core.left
import arrow.core.raise.either

/**
 * Bidirectional Anti-Corruption Layer port for a reported media issues provider (such as Silo or Seerr).
 */
interface CanonicalIssueProvider {
    val source: CanonicalSourceRef
    val capabilities: CanonicalIssueCapabilities
    val isEnabled: Boolean
        get() = true

    suspend fun fetchStatus(): Either<MiruError, CanonicalIssueSourceStatus>

    suspend fun fetchIssuesPage(
        cursor: String? = null,
        pageSize: Int = DEFAULT_PAGE_SIZE,
    ): Either<MiruError, CanonicalPage<CanonicalMediaIssue>>

    suspend fun fetchIssueDetail(externalIssueId: String): Either<MiruError, CanonicalMediaIssueDetail>

    /**
     * Builds a validated browser-reachable deep-link URL using [CanonicalSourceRef.validatedExternalBaseUrl],
     * or returns `null` when no validated external URL is configured (never falls back to internal `baseUrl`).
     */
    fun buildDeepLinkUrl(externalIssueId: String? = null): String?

    suspend fun applyDecision(decision: CanonicalIssueDecision): Either<MiruError, CanonicalMediaIssue> =
        MiruError
            .UpstreamUnavailable(
                provider = source.providerType,
                message = "Provider '${source.providerType}' does not support issue decision '${decision.kind.wireValue}'",
                reason = UpstreamFailureReason.UNSUPPORTED_CAPABILITY,
            ).left()

    companion object {
        const val DEFAULT_PAGE_SIZE = 50
    }
}

/**
 * Combined single-pass discovery result from [CanonicalIssueSourceRegistry.discover].
 */
data class CanonicalIssueDiscovery(
    val providers: List<CanonicalIssueProvider>,
    val availability: CanonicalSourceAvailability,
)

/**
 * Composite, non-decrypting, fault-isolated discovery port over all configured reported-issue
 * sources (both media-server facets and enabled external integrations).
 */
interface CanonicalIssueSourceRegistry {
    suspend fun listSources(): Either<MiruError, List<CanonicalIssueProvider>>

    suspend fun findSource(
        providerType: String,
        instanceId: String,
    ): Either<MiruError, CanonicalIssueProvider?>

    suspend fun availability(): Either<MiruError, CanonicalSourceAvailability>

    suspend fun discover(): Either<MiruError, CanonicalIssueDiscovery> =
        either {
            CanonicalIssueDiscovery(
                providers = listSources().bind(),
                availability = availability().bind(),
            )
        }
}
