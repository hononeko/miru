package app.hononeko.miru.requests

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalRequestMediaType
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
 * Pure, Ktor-free Kotest contract suite verifying every [CanonicalRequestProvider] implementation
 * (Silo in `:miru-adapters`, Seerr in `:miru-app`, and future providers) against uniform pagination,
 * normalization, deep-link, bidirectional decision, error-mapping, retry, and redaction invariants.
 */
object CanonicalRequestProviderContractSpec {
    interface Harness {
        val expectedProviderType: String
        val secretToken: String
        val internalBaseUrl: String
        val externalBaseUrl: String
        val expectedCapabilities: CanonicalRequestCapabilities
        val sampleRequestId: String
        val invalidCursor: String

        fun assertAuthHeader(request: RecordedCanonicalRequest)

        fun createHealthyProvider(
            externalBaseUrl: String? = this.externalBaseUrl,
        ): Pair<CanonicalRequestProvider, () -> List<RecordedCanonicalRequest>>

        fun createStatusErrorProvider(statusCode: Int): CanonicalRequestProvider

        fun createMalformedJsonProvider(): CanonicalRequestProvider

        fun createRateLimitedThenOkProvider(): Pair<CanonicalRequestProvider, () -> Int>

        fun createIoErrorProvider(messageWithSecret: String): CanonicalRequestProvider
    }

    fun tests(
        label: String,
        harness: Harness,
    ) = funSpec {
        include(readAndPaginationContract(label, harness))
        include(deepLinkAndDecisionsContract(label, harness))
        include(errorMappingAndResilienceContract(label, harness))
    }

    private fun readAndPaginationContract(
        label: String,
        harness: Harness,
    ) = funSpec {
        test("[$label] fetchStatus reports expected access mode, effectiveDecisions, and auth without leaking secrets") {
            val (provider, recorded) = harness.createHealthyProvider()
            provider.source.providerType shouldBe harness.expectedProviderType
            provider.capabilities shouldBe harness.expectedCapabilities

            val status = provider.fetchStatus().shouldBeRight()
            status.enabled shouldBe true
            val expectedHealthyAccessMode =
                if (harness.expectedCapabilities.supportedDecisions.isEmpty()) {
                    CanonicalAccessMode.READ_ONLY
                } else {
                    CanonicalAccessMode.FULL
                }
            status.accessMode shouldBe expectedHealthyAccessMode
            status.effectiveDecisions shouldBe harness.expectedCapabilities.supportedDecisions
            status.needsApproval.shouldNotBeNull()

            val requests = recorded()
            (requests.isNotEmpty()) shouldBe true
            requests.forEach { req ->
                harness.assertAuthHeader(req)
                req.url shouldNotContain harness.secretToken
            }
        }

        test("[$label] fetchRequestsPage paginates across pages and validates pageSize/cursor before HTTP calls") {
            val (provider, recorded) = harness.createHealthyProvider()

            val page1 = provider.fetchRequestsPage(cursor = null, pageSize = 2).shouldBeRight()
            page1.items shouldHaveSize 2
            page1.hasMore shouldBe true
            val cursor = page1.nextCursor.shouldNotBeNull()

            val page2 = provider.fetchRequestsPage(cursor = cursor, pageSize = 2).shouldBeRight()
            page2.items shouldHaveSize 1
            page2.hasMore shouldBe false
            page2.nextCursor.shouldBeNull()

            val allItems = page1.items + page2.items
            allItems.any { it.mediaType == CanonicalRequestMediaType.MOVIE } shouldBe true
            allItems.any { it.mediaType == CanonicalRequestMediaType.TV } shouldBe true
            allItems.any { it.is4k } shouldBe true

            val callsBeforeInvalid = recorded().size
            provider.fetchRequestsPage(pageSize = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            provider.fetchRequestsPage(pageSize = -5).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            provider.fetchRequestsPage(cursor = "   ").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            provider.fetchRequestsPage(cursor = harness.invalidCursor)
                .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            recorded().size shouldBe callsBeforeInvalid
        }

        if (harness.expectedCapabilities.supportsEvents) {
            test("[$label] fetchRequestEvents returns timeline events and rejects invalid IDs without HTTP calls") {
                val (provider, recorded) = harness.createHealthyProvider()

                val events = provider.fetchRequestEvents(harness.sampleRequestId).shouldBeRight()
                (events.isNotEmpty()) shouldBe true

                val callsBeforeInvalid = recorded().size
                provider.fetchRequestEvents("").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                provider.fetchRequestEvents("../escape").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                recorded().size shouldBe callsBeforeInvalid
            }
        }
    }

    private fun deepLinkAndDecisionsContract(
        label: String,
        harness: Harness,
    ) = funSpec {
        test("[$label] buildDeepLinkUrl uses validated externalBaseUrl and never falls back to internal baseUrl") {
            val (withExternal, _) = harness.createHealthyProvider(externalBaseUrl = harness.externalBaseUrl)
            val link =
                withExternal
                    .buildDeepLinkUrl(
                        externalRequestId = harness.sampleRequestId,
                        mediaType = CanonicalRequestMediaType.MOVIE,
                        tmdbId = 693134L,
                    ).shouldNotBeNull()
            link shouldContain harness.externalBaseUrl.trimEnd('/')
            link shouldNotContain harness.internalBaseUrl

            val (withoutExternal, _) = harness.createHealthyProvider(externalBaseUrl = null)
            withoutExternal
                .buildDeepLinkUrl(
                    externalRequestId = harness.sampleRequestId,
                    mediaType = CanonicalRequestMediaType.MOVIE,
                    tmdbId = 693134L,
                ).shouldBeNull()

            val (unsafeExternal, _) = harness.createHealthyProvider(externalBaseUrl = "javascript:alert(1)")
            unsafeExternal
                .buildDeepLinkUrl(externalRequestId = harness.sampleRequestId)
                .shouldBeNull()
        }

        test("[$label] applyDecision round-trips supported actions and rejects invalid IDs or unsupported kinds") {
            val (provider, recorded) = harness.createHealthyProvider()
            val supported = harness.expectedCapabilities.supportedDecisions

            if (supported.isEmpty()) {
                val callsBefore = recorded().size
                listOf(
                    CanonicalRequestDecision.Approve(harness.sampleRequestId),
                    CanonicalRequestDecision.Decline(harness.sampleRequestId, reason = "Duplicate"),
                    CanonicalRequestDecision.Retry(harness.sampleRequestId),
                    CanonicalRequestDecision.Cancel(harness.sampleRequestId, reason = "Withdrawn"),
                ).forEach { decision ->
                    val unsupported =
                        provider
                            .applyDecision(decision)
                            .shouldBeLeft()
                            .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    unsupported.reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
                }
                recorded().size shouldBe callsBefore
                return@test
            }

            if (CanonicalRequestDecisionKind.APPROVE in supported) {
                val approved =
                    provider
                        .applyDecision(CanonicalRequestDecision.Approve(harness.sampleRequestId))
                        .shouldBeRight()
                        .shouldBeInstanceOf<CanonicalRequestDecisionOutcome.Updated>()
                approved.request.status shouldBe CanonicalRequestStatus.APPROVED
            }
            if (CanonicalRequestDecisionKind.DECLINE in supported) {
                val declined =
                    provider
                        .applyDecision(CanonicalRequestDecision.Decline(harness.sampleRequestId, reason = "Duplicate"))
                        .shouldBeRight()
                        .shouldBeInstanceOf<CanonicalRequestDecisionOutcome.Updated>()
                declined.request.status shouldBe CanonicalRequestStatus.DECLINED
            }
            if (CanonicalRequestDecisionKind.RETRY in supported) {
                val retried =
                    provider
                        .applyDecision(CanonicalRequestDecision.Retry(harness.sampleRequestId))
                        .shouldBeRight()
                        .shouldBeInstanceOf<CanonicalRequestDecisionOutcome.Updated>()
                retried.request.externalId shouldBe harness.sampleRequestId
            }
            if (CanonicalRequestDecisionKind.CANCEL in supported) {
                val cancelled =
                    provider
                        .applyDecision(CanonicalRequestDecision.Cancel(harness.sampleRequestId, reason = "Withdrawn"))
                        .shouldBeRight()
                if (cancelled is CanonicalRequestDecisionOutcome.Updated) {
                    cancelled.request.status shouldBe CanonicalRequestStatus.CANCELLED
                }
            } else {
                val unsupported =
                    provider
                        .applyDecision(CanonicalRequestDecision.Cancel(harness.sampleRequestId))
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                unsupported.reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
            }

            val callsBeforeInvalid = recorded().size
            provider.applyDecision(CanonicalRequestDecision.Approve("  "))
                .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            provider.applyDecision(CanonicalRequestDecision.Approve("../bad"))
                .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            recorded().size shouldBe callsBeforeInvalid
        }
    }

    private fun errorMappingAndResilienceContract(
        label: String,
        harness: Harness,
    ) = funSpec {
        test("[$label] maps 401/403/404/409/400/503/malformed JSON, retries 429, and redacts secrets on IO error") {
            val err401 =
                harness
                    .createStatusErrorProvider(401)
                    .fetchRequestsPage()
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            err401.reason shouldBe UpstreamAuthReason.INVALID_CREDENTIALS
            err401.httpStatusCode shouldBe 401

            val supported = harness.expectedCapabilities.supportedDecisions
            if (supported.isNotEmpty()) {
                val err403 =
                    harness
                        .createStatusErrorProvider(403)
                        .applyDecision(CanonicalRequestDecision.Approve(harness.sampleRequestId))
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                err403.reason shouldBe UpstreamAuthReason.INSUFFICIENT_SCOPE
                err403.httpStatusCode shouldBe 403

                harness
                    .createStatusErrorProvider(404)
                    .applyDecision(CanonicalRequestDecision.Approve(harness.sampleRequestId))
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.NotFound>()

                harness
                    .createStatusErrorProvider(409)
                    .applyDecision(CanonicalRequestDecision.Approve(harness.sampleRequestId))
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Conflict>()

                harness
                    .createStatusErrorProvider(400)
                    .applyDecision(CanonicalRequestDecision.Approve(harness.sampleRequestId))
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            } else {
                val err403 =
                    harness
                        .createStatusErrorProvider(403)
                        .fetchRequestsPage()
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                err403.reason shouldBe UpstreamAuthReason.INSUFFICIENT_SCOPE
                err403.httpStatusCode shouldBe 403

                harness
                    .createStatusErrorProvider(400)
                    .fetchRequestsPage()
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            }

            val err503 =
                harness
                    .createStatusErrorProvider(503)
                    .fetchRequestsPage()
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            err503.reason shouldBe UpstreamFailureReason.SERVER_ERROR
            err503.httpStatusCode shouldBe 503

            val malformed =
                harness
                    .createMalformedJsonProvider()
                    .fetchRequestsPage()
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            malformed.reason shouldBe UpstreamFailureReason.INVALID_RESPONSE

            val (retryProvider, attempts) = harness.createRateLimitedThenOkProvider()
            retryProvider.fetchRequestsPage().shouldBeRight()
            attempts() shouldBe 2

            val ioErr =
                harness
                    .createIoErrorProvider("Upstream failed token=${harness.secretToken}")
                    .fetchRequestsPage()
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            ioErr.message shouldNotContain harness.secretToken
        }
    }
}
