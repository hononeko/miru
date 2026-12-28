package app.hononeko.miru.canonical

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.DelegatingMediaServerAdapter
import app.hononeko.miru.adapter.MediaIssuesCapability
import app.hononeko.miru.adapter.MediaRequestsCapability
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.issues.CanonicalIssueCapabilities
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueDecision
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueSourceStatus
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.issues.CanonicalIssueTarget
import app.hononeko.miru.issues.CanonicalMediaIssue
import app.hononeko.miru.issues.CanonicalMediaIssueDetail
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalMediaRequest
import app.hononeko.miru.requests.CanonicalRequestCapabilities
import app.hononeko.miru.requests.CanonicalRequestDecision
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestQueueView
import app.hononeko.miru.requests.CanonicalRequestSourceOrigin
import app.hononeko.miru.requests.CanonicalRequestSourceStatus
import app.hononeko.miru.requests.CanonicalRequestStatus
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

private class StubCanonicalCapableAdapter(
    val label: String,
) : MediaServerAdapter,
    MediaRequestsCapability,
    MediaIssuesCapability {
    override val serverType: String = "silo"
    override val declaredCapabilities: MediaServerCapabilities =
        MediaServerCapabilities.FULL.copy(supportsMediaRequests = true, supportsReportedIssues = true)

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        ServerIdentity("m-$label", label, "1.0").right()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        emptyList<ActiveStreamSnapshot>().right()

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = ArtworkData(byteArrayOf(), "image/png").right()

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null

    override fun bindMediaRequests(source: CanonicalSourceRef): CanonicalRequestProvider =
        object : CanonicalRequestProvider {
            override val source: CanonicalSourceRef = source
            override val capabilities: CanonicalRequestCapabilities = CanonicalRequestCapabilities()

            override suspend fun fetchStatus(): Either<MiruError, CanonicalRequestSourceStatus> =
                CanonicalRequestSourceStatus(enabled = true, accessMode = CanonicalAccessMode.FULL, needsApproval = 1).right()

            override suspend fun fetchRequestsPage(
                cursor: String?,
                pageSize: Int,
            ): Either<MiruError, CanonicalPage<CanonicalMediaRequest>> =
                CanonicalPage(
                    items =
                        listOf(
                            CanonicalMediaRequest(
                                externalId = label,
                                status = CanonicalRequestStatus.PENDING,
                                mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                                mediaType = CanonicalRequestMediaType.MOVIE,
                                requestedAtMs = 1_000L,
                            ),
                        ),
                ).right()

            override fun buildDeepLinkUrl(
                externalRequestId: String?,
                mediaType: CanonicalRequestMediaType?,
                tmdbId: Long?,
                forAdmin: Boolean,
            ): String? = source.validatedExternalBaseUrl?.let { "$it/$label" }
        }

    override fun bindMediaIssues(source: CanonicalSourceRef): CanonicalIssueProvider =
        object : CanonicalIssueProvider {
            override val source: CanonicalSourceRef = source
            override val capabilities: CanonicalIssueCapabilities = CanonicalIssueCapabilities()

            override suspend fun fetchStatus(): Either<MiruError, CanonicalIssueSourceStatus> =
                CanonicalIssueSourceStatus(enabled = true, accessMode = CanonicalAccessMode.FULL, open = 2).right()

            override suspend fun fetchIssuesPage(
                cursor: String?,
                pageSize: Int,
            ): Either<MiruError, CanonicalPage<CanonicalMediaIssue>> =
                CanonicalPage(
                    items =
                        listOf(
                            CanonicalMediaIssue(
                                externalId = label,
                                status = CanonicalIssueStatus.OPEN,
                                category = CanonicalIssueCategory.VIDEO,
                                target = CanonicalIssueTarget(mediaType = CanonicalMediaType.MOVIE),
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ),
                ).right()

            override suspend fun fetchIssueDetail(externalIssueId: String): Either<MiruError, CanonicalMediaIssueDetail> =
                CanonicalMediaIssueDetail(
                    issue =
                        CanonicalMediaIssue(
                            externalId = externalIssueId,
                            status = CanonicalIssueStatus.OPEN,
                            category = CanonicalIssueCategory.AUDIO,
                            target = CanonicalIssueTarget(mediaType = CanonicalMediaType.MOVIE),
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                ).right()

            override fun buildDeepLinkUrl(externalIssueId: String?): String? =
                source.validatedExternalBaseUrl?.let { "$it/$label/$externalIssueId" }
        }
}

class CanonicalSpiModelsAndDelegationTest :
    FunSpec({
        test("CanonicalExternalUrl validates base and deep-link URLs and rejects unsafe schemes or credentials") {
            CanonicalExternalUrl.normalizeBaseUrl("https://silo.example.com/app/") shouldBe "https://silo.example.com/app"
            CanonicalExternalUrl.normalizeBaseUrl("https://silo.example.com/app?x=1").shouldBeNull()
            CanonicalExternalUrl.normalizeBaseUrl("javascript:alert(1)").shouldBeNull()
            CanonicalExternalUrl.normalizeBaseUrl("https://user:pass@silo.example.com").shouldBeNull()
            CanonicalExternalUrl.normalizeBaseUrl("   ").shouldBeNull()

            CanonicalExternalUrl.normalizeDeepLinkUrl("https://silo.example.com/admin/issues?issue=42") shouldBe
                "https://silo.example.com/admin/issues?issue=42"
            CanonicalExternalUrl.normalizeDeepLinkUrl("javascript:alert(1)").shouldBeNull()
            CanonicalExternalUrl.normalizeDeepLinkUrl("data:text/html,hi").shouldBeNull()
            CanonicalExternalUrl.normalizeDeepLinkUrl("https://user:pass@example.com/issues/1").shouldBeNull()

            CanonicalExternalUrl.encodeComponent("a b/c") shouldBe "a%20b%2Fc"
        }

        test("CanonicalMirrorRef trims IDs and strips unsafe externalUrl schemes") {
            val safe =
                CanonicalMirrorRef.of(
                    providerHint = " Seerr ",
                    externalId = " 42 ",
                    rawExternalUrl = "https://seerr.example.com/issues/42",
                )
            safe shouldBe CanonicalMirrorRef("seerr", "42", "https://seerr.example.com/issues/42")

            val unsafe = CanonicalMirrorRef.of(providerHint = null, externalId = "99", rawExternalUrl = "javascript:alert(1)")
            unsafe shouldBe CanonicalMirrorRef(null, "99", null)

            CanonicalMirrorRef.of(providerHint = "seerr", externalId = "   ").shouldBeNull()
        }

        test("CanonicalPage derives hasMore strictly from nextCursor and enum parsers handle aliases") {
            CanonicalPage(items = listOf(1), nextCursor = "c1").hasMore shouldBe true
            CanonicalPage(items = listOf(1), nextCursor = null).hasMore shouldBe false
            CanonicalPage(items = listOf(1), nextCursor = "  ").hasMore shouldBe false

            CanonicalMediaType.parse("series") shouldBe CanonicalMediaType.SHOW
            CanonicalMediaType.parse("unknown") shouldBe CanonicalMediaType.OTHER
            CanonicalRequestMediaType.parse("series") shouldBe CanonicalRequestMediaType.TV
            CanonicalRequestMediaType.parse("invalid").shouldBeNull()
            CanonicalRequestStatus.PENDING.toQueueView() shouldBe CanonicalRequestQueueView.NEEDS_APPROVAL
            CanonicalRequestStatus.DOWNLOADING.toQueueView() shouldBe CanonicalRequestQueueView.IN_PROGRESS
            CanonicalRequestStatus.FAILED.toQueueView() shouldBe CanonicalRequestQueueView.FAILED
            CanonicalRequestStatus.COMPLETED.toQueueView() shouldBe CanonicalRequestQueueView.DONE
            CanonicalRequestStatus.parse("canceled") shouldBe CanonicalRequestStatus.CANCELLED
            CanonicalMediaAvailabilityStatus.parse("partially_available") shouldBe CanonicalMediaAvailabilityStatus.PARTIALLY_AVAILABLE
            CanonicalRequestSourceOrigin.parse("watchlist") shouldBe CanonicalRequestSourceOrigin.WATCHLIST
            CanonicalIssueStatus.parse("closed") shouldBe CanonicalIssueStatus.RESOLVED
            CanonicalIssueCategory.parse("subtitle") shouldBe CanonicalIssueCategory.SUBTITLES

            CanonicalSourceAvailability(0, 0).hasAnySource shouldBe false
            CanonicalSourceAvailability(0, 0, listOf(CanonicalUnconfiguredSource("seerr", "Seerr"))).hasAnySource shouldBe true
        }

        test("CanonicalInputValidation rejects invalid IDs, cursors, page sizes, and control characters") {
            CanonicalInputValidation.validateExternalId("req-1", "id").shouldBeRight() shouldBe "req-1"
            CanonicalInputValidation.validateExternalId("../bad", "id").shouldBeLeft()
            CanonicalInputValidation.validateExternalId("bad?q=1", "id").shouldBeLeft()
            CanonicalInputValidation.validateExternalId("bad\nid", "id").shouldBeLeft()
            CanonicalInputValidation.validateExternalId("bad\u0085id", "id").shouldBeLeft()

            CanonicalInputValidation.validatePageSize(500, maxPageSize = 50).shouldBeRight() shouldBe 50
            CanonicalInputValidation.validatePageSize(0, maxPageSize = 50).shouldBeLeft()

            CanonicalInputValidation.validateOpaqueCursor(null).shouldBeRight().shouldBeNull()
            CanonicalInputValidation.validateOpaqueCursor("  ").shouldBeLeft()
            CanonicalInputValidation.validateOpaqueCursor("bad cursor").shouldBeLeft()
            CanonicalInputValidation.validateOpaqueCursor("bad\u00A0cursor").shouldBeLeft()
            CanonicalInputValidation.validateOpaqueCursor("bad\u0085cursor").shouldBeLeft()

            CanonicalInputValidation.validateOptionalText("  ok  ", "reason").shouldBeRight() shouldBe "ok"
            CanonicalInputValidation.validateOptionalText("   ", "reason").shouldBeRight().shouldBeNull()
            CanonicalInputValidation.validateOptionalText("a".repeat(2_001), "reason").shouldBeLeft()
            CanonicalInputValidation.validateOptionalText("bad\u0000char", "reason").shouldBeLeft()
        }

        test("DelegatingMediaServerAdapter preserves mediaRequests and mediaIssues across disconnect and hot-reload") {
            val source = CanonicalSourceRef("silo", "srv-1", "Silo", serverId = "srv-1", externalBaseUrl = "https://silo.example.com")
            val delegating =
                DelegatingMediaServerAdapter(
                    initialDelegate = null,
                    serverType = "silo",
                    defaultCapabilities =
                        MediaServerCapabilities.FULL.copy(supportsMediaRequests = true, supportsReportedIssues = true),
                )

            val reqProvider = delegating.mediaRequests.shouldNotBeNull().bindMediaRequests(source)
            val issueProvider = delegating.mediaIssues.shouldNotBeNull().bindMediaIssues(source)

            // Disconnected state returns NOT_CONFIGURED cleanly
            reqProvider.fetchStatus().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>().reason shouldBe
                UpstreamFailureReason.NOT_CONFIGURED
            issueProvider.fetchStatus().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>().reason shouldBe
                UpstreamFailureReason.NOT_CONFIGURED

            // Activate first delegate
            delegating.setDelegate(StubCanonicalCapableAdapter("first"))
            reqProvider.fetchRequestsPage().shouldBeRight().items.single().externalId shouldBe "first"
            issueProvider.fetchIssuesPage().shouldBeRight().items.single().externalId shouldBe "first"
            reqProvider.buildDeepLinkUrl() shouldBe "https://silo.example.com/first"
            issueProvider.buildDeepLinkUrl("9") shouldBe "https://silo.example.com/first/9"
            reqProvider.applyDecision(CanonicalRequestDecision.Approve("first")).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>().reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
            issueProvider.applyDecision(CanonicalIssueDecision.Resolve("first")).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>().reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY

            // Hot-reload to second delegate updates live calls through the same bound handle
            delegating.setDelegate(StubCanonicalCapableAdapter("second"))
            reqProvider.fetchRequestsPage().shouldBeRight().items.single().externalId shouldBe "second"
            issueProvider.fetchIssuesPage().shouldBeRight().items.single().externalId shouldBe "second"
            reqProvider.fetchRequestEvents("second").shouldBeRight() shouldBe emptyList()
            issueProvider.fetchIssueDetail("second").shouldBeRight().issue.externalId shouldBe "second"

            // Non-supporting default capabilities return null facets
            val plexDelegating =
                DelegatingMediaServerAdapter(
                    initialDelegate = null,
                    serverType = "plex",
                    defaultCapabilities = MediaServerCapabilities.FULL,
                )
            plexDelegating.mediaRequests.shouldBeNull()
            plexDelegating.mediaIssues.shouldBeNull()
        }
    })
