package app.hononeko.miru.integration.seerr

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalExternalUrl
import app.hononeko.miru.canonical.CanonicalInputValidation
import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueCapabilities
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueSourceStatus
import app.hononeko.miru.issues.CanonicalMediaIssue
import app.hononeko.miru.issues.CanonicalMediaIssueDetail
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure

/**
 * [CanonicalIssueProvider] backed by [KtorSeerrClient] with lazy credential resolution so
 * non-network discovery and disabled sources never decrypt Seerr API keys.
 */
class SeerrCanonicalIssueProvider(
    override val source: CanonicalSourceRef,
    private val enabled: Boolean,
    private val credentialsResolver: suspend () -> Either<MiruError, SeerrResolvedCredentials>,
    private val client: KtorSeerrClient,
) : CanonicalIssueProvider {
    override val capabilities: CanonicalIssueCapabilities = CAPABILITIES
    override val isEnabled: Boolean
        get() = enabled

    override suspend fun fetchStatus(): Either<MiruError, CanonicalIssueSourceStatus> =
        either {
            if (!enabled) {
                return@either CanonicalIssueSourceStatus(
                    enabled = false,
                    accessMode = CanonicalAccessMode.DISABLED,
                    effectiveDecisions = emptySet(),
                )
            }
            val creds = credentialsResolver().bind()
            val counts = client.fetchIssueCounts(baseUrl = creds.baseUrl, apiKey = creds.apiKey).bind()
            CanonicalIssueSourceStatus(
                enabled = true,
                accessMode = CanonicalAccessMode.FULL,
                effectiveDecisions = emptySet(),
                open = counts.open,
                resolved = counts.closed,
                dismissed = null,
            )
        }

    override suspend fun fetchIssuesPage(
        cursor: String?,
        pageSize: Int,
    ): Either<MiruError, CanonicalPage<CanonicalMediaIssue>> =
        either {
            val safeTake = CanonicalInputValidation.validatePageSize(pageSize, SEERR_MAX_PAGE_SIZE).bind()
            val skip = decodeSeerrOffsetCursor(cursor).bind()
            ensureEnabled().bind()
            val creds = credentialsResolver().bind()
            val rawPage =
                client
                    .fetchRawIssuesPage(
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
                items = rawPage.results.map { it.toCanonicalMediaIssue() },
                nextCursor = nextCursor,
                totalResults = rawPage.pageInfo?.results?.takeIf { it >= 0 },
            )
        }

    override suspend fun fetchIssueDetail(externalIssueId: String): Either<MiruError, CanonicalMediaIssueDetail> =
        either {
            val validId = CanonicalInputValidation.validateExternalId(externalIssueId, "externalIssueId").bind()
            ensureEnabled().bind()
            val creds = credentialsResolver().bind()
            val detail =
                client
                    .fetchRawIssueDetail(
                        baseUrl = creds.baseUrl,
                        apiKey = creds.apiKey,
                        issueId = validId,
                    ).bind()
            detail.toCanonicalMediaIssueDetail()
        }

    override fun buildDeepLinkUrl(externalIssueId: String?): String? {
        val externalBase = source.validatedExternalBaseUrl ?: return null
        val trimmedId = externalIssueId?.trim()?.takeIf(String::isNotEmpty)
        return if (trimmedId != null) {
            "$externalBase/issues/${CanonicalExternalUrl.encodeComponent(trimmedId)}"
        } else {
            "$externalBase/issues"
        }
    }

    private fun ensureEnabled(): Either<MiruError, Unit> =
        either {
            ensure(enabled) {
                MiruError.Conflict("Seerr integration is disabled")
            }
        }

    companion object {
        val CAPABILITIES: CanonicalIssueCapabilities =
            CanonicalIssueCapabilities(
                supportsQueueRead = true,
                supportsCounts = true,
                supportsDetail = true,
                supportsPlaybackDiagnostics = false,
                supportsFileInventory = false,
                supportedDecisions = emptySet(),
            )
    }
}
