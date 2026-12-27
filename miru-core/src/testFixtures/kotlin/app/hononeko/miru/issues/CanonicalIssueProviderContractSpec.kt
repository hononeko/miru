package app.hononeko.miru.issues

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.RecordedCanonicalRequest
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.domain.error.UpstreamFailureReason
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.funSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf

/**
 * Pure, Ktor-free Kotest contract suite verifying every [CanonicalIssueProvider] implementation
 * (Silo in `:miru-adapters`, Seerr in `:miru-app`, and future providers) against uniform status,
 * pagination, detail, deep-link, read-only decision, error-mapping, retry, and redaction invariants.
 */
object CanonicalIssueProviderContractSpec {
    interface Harness {
        val expectedProviderType: String
        val secretToken: String
        val internalBaseUrl: String
        val externalBaseUrl: String
        val expectedCapabilities: CanonicalIssueCapabilities
        val sampleIssueId: String
        val invalidCursor: String

        fun assertAuthHeader(request: RecordedCanonicalRequest)

        fun createHealthyProvider(
            externalBaseUrl: String? = this.externalBaseUrl,
        ): Pair<CanonicalIssueProvider, () -> List<RecordedCanonicalRequest>>

        fun createStatusErrorProvider(statusCode: Int): CanonicalIssueProvider

        fun createMalformedJsonProvider(): CanonicalIssueProvider

        fun createRateLimitedThenOkProvider(): Pair<CanonicalIssueProvider, () -> Int>

        fun createIoErrorProvider(messageWithSecret: String): CanonicalIssueProvider
    }

    fun tests(
        label: String,
        harness: Harness,
    ) = funSpec {
        include(readAndDetailContract(label, harness))
        include(deepLinkAndDecisionsContract(label, harness))
        include(errorMappingAndResilienceContract(label, harness))
    }

    private fun readAndDetailContract(
        label: String,
        harness: Harness,
    ) = funSpec {
        test("[$label] fetchStatus returns FULL status counts and auth headers without leaking secrets") {
            val (provider, recorded) = harness.createHealthyProvider()
            provider.source.providerType shouldBe harness.expectedProviderType
            provider.capabilities shouldBe harness.expectedCapabilities

            val status = provider.fetchStatus().shouldBeRight()
            status.enabled shouldBe true
            status.accessMode shouldBe CanonicalAccessMode.FULL
            status.open.shouldNotBeNull()
            status.resolved.shouldNotBeNull()

            val requests = recorded()
            (requests.isNotEmpty()) shouldBe true
            requests.forEach { req ->
                harness.assertAuthHeader(req)
                req.url shouldNotContain harness.secretToken
            }
        }

        test("[$label] fetchIssuesPage paginates across pages and validates pageSize/cursor before HTTP calls") {
            val (provider, recorded) = harness.createHealthyProvider()

            val page1 = provider.fetchIssuesPage(cursor = null, pageSize = 2).shouldBeRight()
            page1.items shouldHaveSize 2
            page1.hasMore shouldBe true
            val cursor = page1.nextCursor.shouldNotBeNull()

            val page2 = provider.fetchIssuesPage(cursor = cursor, pageSize = 2).shouldBeRight()
            page2.items shouldHaveSize 1
            page2.hasMore shouldBe false
            page2.nextCursor.shouldBeNull()

            val allIssues = page1.items + page2.items
            allIssues.any { it.status == CanonicalIssueStatus.OPEN } shouldBe true
            allIssues.any { it.status == CanonicalIssueStatus.RESOLVED } shouldBe true
            allIssues.forEach { issue ->
                issue.mirrorRef?.externalUrl?.let { mirrorUrl ->
                    (mirrorUrl.startsWith("http://") || mirrorUrl.startsWith("https://")) shouldBe true
                }
            }

            val callsBeforeInvalid = recorded().size
            provider.fetchIssuesPage(pageSize = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            provider.fetchIssuesPage(pageSize = -1).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            provider.fetchIssuesPage(cursor = "   ").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            provider.fetchIssuesPage(cursor = harness.invalidCursor)
                .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            recorded().size shouldBe callsBeforeInvalid
        }

        test("[$label] fetchIssueDetail normalizes activity/diagnostics and validates IDs before HTTP calls") {
            val (provider, recorded) = harness.createHealthyProvider()

            val detail = provider.fetchIssueDetail(harness.sampleIssueId).shouldBeRight()
            detail.issue.externalId shouldBe harness.sampleIssueId
            (detail.activity.isNotEmpty()) shouldBe true
            if (harness.expectedCapabilities.supportsPlaybackDiagnostics) {
                detail.reports.any { it.playbackContext?.playbackSessionId != null } shouldBe true
            }
            if (harness.expectedCapabilities.supportsFileInventory) {
                (detail.files.isNotEmpty()) shouldBe true
            }

            val callsBeforeInvalid = recorded().size
            provider.fetchIssueDetail("").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            provider.fetchIssueDetail("../escape").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            recorded().size shouldBe callsBeforeInvalid
        }
    }

    private fun deepLinkAndDecisionsContract(
        label: String,
        harness: Harness,
    ) = funSpec {
        test("[$label] buildDeepLinkUrl URL-encodes issue IDs, omits internal baseUrl, and rejects unsafe external URLs") {
            val (withExternal, _) = harness.createHealthyProvider(externalBaseUrl = harness.externalBaseUrl)
            val link = withExternal.buildDeepLinkUrl(harness.sampleIssueId).shouldNotBeNull()
            link shouldContain harness.externalBaseUrl.trimEnd('/')
            link shouldContain harness.sampleIssueId
            link shouldNotContain harness.internalBaseUrl

            val encodedLink = withExternal.buildDeepLinkUrl("id with space").shouldNotBeNull()
            encodedLink shouldContain "id%20with%20space"

            val (withoutExternal, _) = harness.createHealthyProvider(externalBaseUrl = null)
            withoutExternal.buildDeepLinkUrl(harness.sampleIssueId).shouldBeNull()

            val (unsafeExternal, _) = harness.createHealthyProvider(externalBaseUrl = "javascript:alert(1)")
            unsafeExternal.buildDeepLinkUrl(harness.sampleIssueId).shouldBeNull()
        }

        if (harness.expectedCapabilities.supportedDecisions.isEmpty()) {
            test("[$label] applyDecision returns UNSUPPORTED_CAPABILITY when issue write-back is disabled") {
                val (provider, recorded) = harness.createHealthyProvider()
                val err =
                    provider
                        .applyDecision(CanonicalIssueDecision.Resolve(harness.sampleIssueId, note = "Fixed"))
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                err.reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
                recorded() shouldHaveSize 0
            }
        }
    }

    private fun errorMappingAndResilienceContract(
        label: String,
        harness: Harness,
    ) = funSpec {
        test("[$label] maps 401/403/404/503/malformed JSON, retries 429, and redacts secrets on IO error") {
            val err401 =
                harness
                    .createStatusErrorProvider(401)
                    .fetchIssuesPage()
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            err401.reason shouldBe UpstreamAuthReason.INVALID_CREDENTIALS
            err401.httpStatusCode shouldBe 401

            val err403 =
                harness
                    .createStatusErrorProvider(403)
                    .fetchIssuesPage()
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            err403.reason shouldBe UpstreamAuthReason.INSUFFICIENT_SCOPE
            err403.httpStatusCode shouldBe 403

            harness
                .createStatusErrorProvider(404)
                .fetchIssueDetail(harness.sampleIssueId)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.NotFound>()

            val err503 =
                harness
                    .createStatusErrorProvider(503)
                    .fetchIssuesPage()
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            err503.reason shouldBe UpstreamFailureReason.SERVER_ERROR
            err503.httpStatusCode shouldBe 503

            val malformed =
                harness
                    .createMalformedJsonProvider()
                    .fetchIssuesPage()
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            malformed.reason shouldBe UpstreamFailureReason.INVALID_RESPONSE

            val (retryProvider, attempts) = harness.createRateLimitedThenOkProvider()
            retryProvider.fetchIssuesPage().shouldBeRight()
            attempts() shouldBe 2

            val ioErr =
                harness
                    .createIoErrorProvider("Upstream failed token=${harness.secretToken}")
                    .fetchIssuesPage()
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            ioErr.message shouldNotContain harness.secretToken
        }
    }
}
