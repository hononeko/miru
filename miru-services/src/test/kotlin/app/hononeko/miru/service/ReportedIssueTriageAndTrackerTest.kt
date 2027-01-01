package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueCapabilities
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueDecisionKind
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.issues.CanonicalIssueSourceStatus
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.issues.CanonicalMediaIssue
import app.hononeko.miru.issues.CanonicalMediaIssueDetail
import app.hononeko.miru.persistence.model.InboundWebhookEndpointRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueMediaLookupInput
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHeaders
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk

private val TRIAGE_ADMIN =
    MiruPrincipal(
        accountId = "acc-admin-1",
        username = "admin",
        displayName = "Admin User",
        role = MiruRole.ADMIN,
    )

private val TRIAGE_VIEWER =
    MiruPrincipal(
        accountId = "acc-viewer-1",
        username = "viewer",
        displayName = "Viewer",
        role = MiruRole.USER,
    )

private class ReadOnlyFakeIssueProvider(
    override val source: CanonicalSourceRef,
    override val capabilities: CanonicalIssueCapabilities = CanonicalIssueCapabilities(supportsDetail = true),
) : CanonicalIssueProvider {
    override suspend fun fetchStatus(): Either<MiruError, CanonicalIssueSourceStatus> =
        CanonicalIssueSourceStatus(
            enabled = true,
            accessMode = CanonicalAccessMode.FULL,
            effectiveDecisions = emptySet(),
        ).right()

    override suspend fun fetchIssuesPage(
        cursor: String?,
        pageSize: Int,
    ): Either<MiruError, CanonicalPage<CanonicalMediaIssue>> = CanonicalPage<CanonicalMediaIssue>(emptyList(), null).right()

    override suspend fun fetchIssueDetail(externalIssueId: String): Either<MiruError, CanonicalMediaIssueDetail> =
        MiruError.NotFound("Issue", externalIssueId).left()

    override fun buildDeepLinkUrl(externalIssueId: String?): String? =
        source.validatedExternalBaseUrl?.let { base ->
            if (externalIssueId != null) "$base/admin/issues?issue=$externalIssueId" else "$base/admin/issues"
        }
}

private fun verifiedTrackerWebhook(
    serverId: String? = "srv-silo-1",
    sourceType: String? = "silo",
    topics: Set<InboundWebhookTopic> = setOf(InboundWebhookTopic.REPORTED_ISSUES),
): VerifiedInboundWebhook =
    VerifiedInboundWebhook(
        endpoint =
            InboundWebhookEndpointRecord(
                id = "ep-silo-1",
                name = "Silo Tracker",
                classifierKey = "silo",
                authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                secretPrefix = "mwh_test",
                allowedTopics = topics,
                sourceType = sourceType,
                sourceInstanceId = serverId,
                receiverBaseUrl = "https://miru.example.com",
                enabled = true,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        sanitizedHeaders = InboundWebhookHeaders.EMPTY,
        rawBody = ByteArray(0),
        receivedAtMs = 50_000L,
        classifierTag = "silo",
    )

class ReportedIssueTriageAndTrackerTest :
    FunSpec({
        fun buildMocks(serverId: String = "srv-silo-1"): Triple<MediaServerRepository, UserRepository, AuthAccountRepository> {
            val serverRepo = mockk<MediaServerRepository>()
            val server =
                MediaServerRecord(
                    id = serverId,
                    name = "Home Silo",
                    serverType = "SILO",
                    machineId = "mach-1",
                    baseUrl = "http://silo.local",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            coEvery { serverRepo.findAll() } returns listOf(server).right()
            coEvery { serverRepo.findById(serverId) } returns server.right()
            val userRepo = mockk<UserRepository>()
            coEvery { userRepo.findAll() } returns emptyList<app.hononeko.miru.persistence.model.UserRecord>().right()
            val accountRepo = mockk<AuthAccountRepository>()
            coEvery { accountRepo.findAllMediaUserLinks() } returns emptyMap<String, String>().right()
            coEvery { accountRepo.findAll() } returns emptyList<app.hononeko.miru.persistence.model.AuthAccountRecord>().right()
            coEvery { accountRepo.findProfilesByIds(any()) } returns
                emptyMap<String, app.hononeko.miru.persistence.model.AuthAccountProfileRecord>().right()
            coEvery { accountRepo.findLinkedMediaUserIds(any()) } returns emptySet<String>().right()
            return Triple(serverRepo, userRepo, accountRepo)
        }

        fun registryOf(provider: CanonicalIssueProvider?): CanonicalIssueSourceRegistry =
            object : CanonicalIssueSourceRegistry {
                override suspend fun listSources(): Either<MiruError, List<CanonicalIssueProvider>> =
                    listOfNotNull(provider).right()

                override suspend fun findSource(
                    providerType: String,
                    instanceId: String,
                ): Either<MiruError, CanonicalIssueProvider?> =
                    provider
                        ?.takeIf {
                            it.source.providerType.equals(providerType, ignoreCase = true) &&
                                it.source.instanceId == instanceId
                        }.right()

                override suspend fun availability(): Either<MiruError, CanonicalSourceAvailability> =
                    CanonicalSourceAvailability(
                        configuredSourceCount = if (provider != null) 1 else 0,
                        enabledSourceCount = if (provider != null) 1 else 0,
                    ).right()
            }

        test("ReportedIssueTriageService enforces plugin-only triage and supports resolve, dismiss, reopen, and replies") {
            val repo = InMemoryReportedIssueRepository()
            val (serverRepo, userRepo, accountRepo) = buildMocks()
            val source = CanonicalSourceRef("silo", "srv-silo-1", "Home Silo", "srv-silo-1", "https://silo.example.com")
            val provider = ReadOnlyFakeIssueProvider(source = source)
            val registry = registryOf(provider)
            val queryService = ReportedIssueQueryService(registry, repo, serverRepo, userRepo, accountRepo)
            val triageService = ReportedIssueTriageService(registry, repo, queryService, clock = { 21_000L })

            repo.upsertSourceStatus(
                ReportedIssueSourceStatusRecord(
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    serverId = "srv-silo-1",
                    reportingEnabled = true,
                    accessMode = CanonicalAccessMode.FULL,
                    openCount = 2,
                    resolvedCount = 0,
                    dismissedCount = 0,
                ),
            )
            // Non-tracker REST-only issue remains strictly read-only
            repo.upsertOne(
                ReportedIssueCacheRecord(
                    id = "rest-only-issue",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    serverId = "srv-silo-1",
                    externalIssueId = "ext-rest-1",
                    status = CanonicalIssueStatus.OPEN,
                    category = CanonicalIssueCategory.AUDIO,
                    mediaType = CanonicalMediaType.MOVIE,
                    title = "Arrival",
                    reportedAtMs = 10_000L,
                    updatedAtMs = 10_000L,
                    firstSeenAtMs = 10_000L,
                    syncedAtMs = 10_000L,
                    trackerManaged = false,
                ),
            )
            // Plugin-managed tracker issue supports full bidirectional triage & internal notes
            repo.upsertOne(
                ReportedIssueCacheRecord(
                    id = "tracker-issue-1",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    serverId = "srv-silo-1",
                    externalIssueId = "ext-tracker-1",
                    status = CanonicalIssueStatus.OPEN,
                    category = CanonicalIssueCategory.AUDIO,
                    mediaType = CanonicalMediaType.MOVIE,
                    title = "Dune",
                    reportedAtMs = 10_000L,
                    updatedAtMs = 10_000L,
                    firstSeenAtMs = 10_000L,
                    syncedAtMs = 10_000L,
                    trackerManaged = true,
                ),
            )

            // Non-admin rejected
            triageService
                .applyDecision(TRIAGE_VIEWER, "tracker-issue-1", CanonicalIssueDecisionKind.RESOLVE)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()

            // Non-tracker issue rejected with 409 Conflict requiring silo-plugin-miru
            triageService
                .applyDecision(TRIAGE_ADMIN, "rest-only-issue", CanonicalIssueDecisionKind.RESOLVE)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            val restDetail = queryService.getIssueDetail(TRIAGE_ADMIN, "rest-only-issue").shouldBeRight()
            restDetail.item.allowedDecisions shouldBe emptySet()
            restDetail.item.supportsInternalNotes shouldBe false

            // Resolve tracker issue with note
            val resolved =
                triageService
                    .applyDecision(TRIAGE_ADMIN, "tracker-issue-1", CanonicalIssueDecisionKind.RESOLVE, note = "Fixed audio")
                    .shouldBeRight()
            resolved.item.status shouldBe CanonicalIssueStatus.RESOLVED
            resolved.item.resolutionNote shouldBe "Fixed audio"
            repo.findSourceStatus("silo", "srv-silo-1").shouldBeRight().shouldNotBeNull().apply {
                openCount shouldBe 1
                resolvedCount shouldBe 1
            }

            // Cannot resolve an already resolved issue
            triageService
                .applyDecision(TRIAGE_ADMIN, "tracker-issue-1", CanonicalIssueDecisionKind.RESOLVE)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Internal note & reporter reply both append to outbound tracker messages and timeline
            val internalNote =
                triageService
                    .applyDecision(
                        principal = TRIAGE_ADMIN,
                        issueId = "tracker-issue-1",
                        kind = CanonicalIssueDecisionKind.REPLY,
                        message = "Checking Sonarr grab",
                        reporterVisible = false,
                    ).shouldBeRight()
            internalNote.activity.any { it.body == "Checking Sonarr grab" && it.audience == "internal" } shouldBe true

            val reporterReply =
                triageService
                    .applyDecision(
                        principal = TRIAGE_ADMIN,
                        issueId = "tracker-issue-1",
                        kind = CanonicalIssueDecisionKind.REPLY,
                        message = "Try again now",
                        reporterVisible = true,
                    ).shouldBeRight()
            reporterReply.activity.any { it.body == "Try again now" && it.audience == "reporter" } shouldBe true

            // Reopen clears resolution note, then Dismiss sets dismissed status & note
            val reopened =
                triageService
                    .applyDecision(TRIAGE_ADMIN, "tracker-issue-1", CanonicalIssueDecisionKind.REOPEN)
                    .shouldBeRight()
            reopened.item.status shouldBe CanonicalIssueStatus.OPEN
            reopened.item.resolutionNote.shouldBeNull()

            val dismissed =
                triageService
                    .applyDecision(TRIAGE_ADMIN, "tracker-issue-1", CanonicalIssueDecisionKind.DISMISS, note = "Not reproducible")
                    .shouldBeRight()
            dismissed.item.status shouldBe CanonicalIssueStatus.DISMISSED
            dismissed.item.resolutionNote shouldBe "Not reproducible"
        }

        test("IssueTrackerReceiverService supports CreateIssue/FindIssue fencing, status generations, and message relay") {
            val repo = InMemoryReportedIssueRepository()
            val (serverRepo, userRepo, accountRepo) = buildMocks()
            val mediaGraph = mockk<MediaGraphReadRepository>()
            coEvery { mediaGraph.resolveMediaEntityIdsByExternalGuids(any(), any()) } returns mapOf("tmdb://329865" to 42L).right()

            var nextSeqId = 1
            val receiver =
                IssueTrackerReceiverService(
                    reportedIssueRepository = repo,
                    mediaServerRepository = serverRepo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    clock = { 50_000L },
                    idGenerator = { "gen-${nextSeqId++}" },
                )

            // Reject endpoint missing REPORTED_ISSUES topic or unbound
            receiver
                .testConnection(verifiedTrackerWebhook(topics = setOf(InboundWebhookTopic.MEDIA_REQUESTS)))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()
            receiver
                .testConnection(verifiedTrackerWebhook(serverId = null))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()

            val verified = verifiedTrackerWebhook()
            receiver.testConnection(verified).shouldBeRight().ok shouldBe true

            // CreateIssue idempotent on filing_ref
            val createInput =
                IssueTrackerCreateInput(
                    siloIssueId = "silo-iss-77",
                    filingRef = "filing-77",
                    targetKind = "movie",
                    title = "Arrival",
                    year = 2016,
                    ids = mapOf("tmdb" to "329865"),
                    category = "audio",
                    versionLabel = "2160p HDR · HEVC",
                    version = IssueTrackerVersionInput(resolution = "2160p", dynamicRange = "hdr10", videoCodec = "hevc"),
                    message = "Audio drops at 10:00",
                    reporter = IssueTrackerReporterInput(displayName = "Alice"),
                    playbackSessionId = "silo-sess-1",
                    createdAtMs = 45_000L,
                )
            val created = receiver.createIssue(verified, createInput).shouldBeRight()
            created.outcome shouldBe "created"
            val externalId = created.externalId.shouldNotBeNull()
            created.status shouldBe "open"
            created.externalUrl shouldBe "https://miru.example.com/issues?issue=$externalId"

            val replay = receiver.createIssue(verified, createInput).shouldBeRight()
            replay.outcome shouldBe "found"
            replay.externalId shouldBe externalId
            repo.records.size shouldBe 1

            // FindIssue settles unknown filing_ref so late CreateIssue is held
            val notFound =
                receiver
                    .findIssue(verified, createInput.copy(siloIssueId = "silo-iss-99", filingRef = "filing-99"))
                    .shouldBeRight()
            notFound.outcome shouldBe "not_found"
            val lateCreate =
                receiver
                    .createIssue(verified, createInput.copy(siloIssueId = "silo-iss-99", filingRef = "filing-99"))
                    .shouldBeRight()
            lateCreate.outcome shouldBe "held"
            lateCreate.nothingFiled shouldBe true

            // Monotonic SetIssueStatus + GetIssues batch
            receiver
                .setIssueStatus(verified, externalId, IssueTrackerSetStatusInput(status = "resolved", generation = 2L))
                .shouldBeRight()
                .apply {
                    outcome shouldBe "done"
                    status shouldBe "resolved"
                }
            receiver
                .setIssueStatus(verified, externalId, IssueTrackerSetStatusInput(status = "open", generation = 1L))
                .shouldBeRight()
                .apply {
                    outcome shouldBe "done"
                    status shouldBe "resolved"
                }

            val states = receiver.getIssues(verified, listOf(externalId, "unknown-id")).shouldBeRight()
            states shouldHaveSize 2
            states[0].outcome shouldBe "found"
            states[0].status shouldBe "resolved"
            states[0].statusGeneration shouldBe 2L
            states[1].outcome shouldBe "missing"

            // PostMessage idempotent on silo_message_id & never echoed in GetMessages
            val post1 =
                receiver
                    .postMessage(
                        verified,
                        externalId,
                        IssueTrackerPostMessageInput(
                            siloMessageId = "silo-msg-1",
                            seq = 1L,
                            authorRole = "reporter",
                            authorDisplayName = "Alice",
                            body = "Still broken on Apple TV",
                            createdAtMs = 51_000L,
                        ),
                    ).shouldBeRight()
            post1.outcome shouldBe "posted"
            val postDup =
                receiver
                    .postMessage(
                        verified,
                        externalId,
                        IssueTrackerPostMessageInput(
                            siloMessageId = "silo-msg-1",
                            seq = 1L,
                            authorRole = "reporter",
                            authorDisplayName = "Alice",
                            body = "Still broken on Apple TV",
                        ),
                    ).shouldBeRight()
            postDup.outcome shouldBe "found"
            postDup.externalMessageId shouldBe post1.externalMessageId

            // Admin replies via tracker-managed path (scoped COUNTS_ONLY REST source) with reporterVisible=false
            val source = CanonicalSourceRef("silo", "srv-silo-1", "Home Silo", "srv-silo-1")
            val scopedProvider = ReadOnlyFakeIssueProvider(source = source)
            repo.upsertSourceStatus(
                ReportedIssueSourceStatusRecord(
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    serverId = "srv-silo-1",
                    reportingEnabled = true,
                    accessMode = CanonicalAccessMode.COUNTS_ONLY,
                ),
            )
            val registry = registryOf(scopedProvider)
            val queryService = ReportedIssueQueryService(registry, repo, serverRepo, userRepo, accountRepo)
            val triageService = ReportedIssueTriageService(registry, repo, queryService, clock = { 55_000L })

            val internalReply =
                triageService
                    .applyDecision(
                        principal = TRIAGE_ADMIN,
                        issueId = externalId,
                        kind = CanonicalIssueDecisionKind.REPLY,
                        message = "Checking Sonarr grab",
                        reporterVisible = false,
                    ).shouldBeRight()
            internalReply.item.trackerManaged shouldBe true
            internalReply.item.supportsInternalNotes shouldBe true
            internalReply.activity.any { it.body == "Checking Sonarr grab" && it.audience == "internal" } shouldBe true

            // GetMessages returns only outbound Miru messages (zero echo of silo-msg-1) and advances cursor
            val page1 = receiver.getMessages(verified, externalId, cursor = null, limit = 10).shouldBeRight()
            page1.outcome shouldBe "ok"
            page1.messages.map { it.body } shouldContainExactly listOf("Checking Sonarr grab")
            page1.messages.single().reporterVisible shouldBe false
            page1.messages.single().siloMessageId.shouldBeNull()

            val page2 = receiver.getMessages(verified, externalId, cursor = page1.nextCursor, limit = 10).shouldBeRight()
            page2.outcome shouldBe "ok"
            page2.messages shouldHaveSize 0

            val badCursor = receiver.getMessages(verified, externalId, cursor = "not-a-number", limit = 10).shouldBeRight()
            badCursor.outcome shouldBe "cursor_expired"
            badCursor.resumeCursor shouldBe "0"

            val aheadCursor = receiver.getMessages(verified, externalId, cursor = "999999", limit = 10).shouldBeRight()
            aheadCursor.outcome shouldBe "cursor_expired"
            aheadCursor.resumeCursor shouldBe "0"

            // Out-of-range limit returns 400 ValidationError
            receiver
                .getMessages(verified, externalId, cursor = "0", limit = 500)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            // Reject authorDisplayName > 200 chars & unknown authorRole
            receiver
                .postMessage(
                    verified,
                    externalId,
                    IssueTrackerPostMessageInput(
                        siloMessageId = "silo-msg-long-author",
                        authorRole = "reporter",
                        authorDisplayName = "x".repeat(201),
                        body = "Hi",
                    ),
                ).shouldBeRight()
                .outcome shouldBe "rejected"
            receiver
                .postMessage(
                    verified,
                    externalId,
                    IssueTrackerPostMessageInput(
                        siloMessageId = "silo-msg-bad-role",
                        authorRole = "bot",
                        body = "Hi",
                    ),
                ).shouldBeRight()
                .outcome shouldBe "rejected"

            // COUNTS_ONLY coexistence: findOpenIssuesForMedia returns tracker-managed issues,
            // getSummary reconciles counts with max delta, and getIssueDetail hides stale non-tracker rows
            repo.upsertOne(
                ReportedIssueCacheRecord(
                    id = "stale-rest-only-issue",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    serverId = "srv-silo-1",
                    externalIssueId = "silo-iss-stale",
                    status = CanonicalIssueStatus.OPEN,
                    category = CanonicalIssueCategory.VIDEO,
                    mediaType = CanonicalMediaType.MOVIE,
                    title = "Stale Movie",
                    tmdbId = 329865L,
                    reportedAtMs = 40_000L,
                    updatedAtMs = 40_000L,
                    firstSeenAtMs = 40_000L,
                    syncedAtMs = 40_000L,
                    trackerManaged = false,
                ),
            )
            receiver
                .setIssueStatus(verified, externalId, IssueTrackerSetStatusInput(status = "open", generation = 5L))
                .shouldBeRight()
            repo.upsertSourceStatus(
                ReportedIssueSourceStatusRecord(
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    serverId = "srv-silo-1",
                    reportingEnabled = true,
                    accessMode = CanonicalAccessMode.COUNTS_ONLY,
                    openCount = 10,
                    resolvedCount = 3,
                    dismissedCount = 1,
                ),
            )
            val mediaContext =
                queryService
                    .findOpenIssuesForMedia(
                        TRIAGE_ADMIN,
                        ReportedIssueMediaLookupInput(
                            mediaType = CanonicalMediaType.MOVIE,
                            itemRatingKey = "movie-arrival",
                            liveTmdbId = 329865L,
                        ),
                    ).shouldNotBeNull()
            mediaContext.openCount shouldBe 1
            mediaContext.items.map { it.id } shouldContainExactly listOf(externalId)

            val summary = queryService.getSummary(TRIAGE_ADMIN).shouldBeRight()
            summary.counts.openCount shouldBe 10
            summary.counts.resolvedCount shouldBe 3

            queryService
                .getIssueDetail(TRIAGE_ADMIN, "stale-rest-only-issue")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.NotFound>()

            // Bound scope rejects deleted server, mismatched server type, or non-Silo server even if serverType matches
            coEvery { serverRepo.findById("deleted-srv") } returns null.right()
            coEvery { serverRepo.findById("srv-plex-1") } returns
                MediaServerRecord(
                    id = "srv-plex-1",
                    name = "Home Plex",
                    serverType = "PLEX",
                    machineId = "mach-plex-1",
                    baseUrl = "http://plex.local",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ).right()
            receiver
                .testConnection(verifiedTrackerWebhook(serverId = "deleted-srv"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()
            receiver
                .testConnection(verifiedTrackerWebhook(sourceType = "plex"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()
            receiver
                .testConnection(verifiedTrackerWebhook(serverId = "srv-plex-1", sourceType = "plex"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()

            // NUL byte / disallowed control characters rejected in createIssue & postMessage
            receiver
                .createIssue(verified, createInput.copy(filingRef = "filing-nul", title = "Bad\u0000Title"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            receiver
                .postMessage(
                    verified,
                    externalId,
                    IssueTrackerPostMessageInput(
                        siloMessageId = "silo-msg-nul",
                        authorRole = "reporter",
                        body = "Bad\u0000body",
                    ),
                ).shouldBeRight()
                .outcome shouldBe "rejected"

            // Per-issue cursor_expired isolation: a second issue with zero messages expires cursor=1
            // even though the first issue has higher cursor IDs
            val secondIssue =
                receiver
                    .createIssue(
                        verified,
                        createInput.copy(siloIssueId = "silo-iss-88", filingRef = "filing-88"),
                    ).shouldBeRight()
            val secondExternalId = secondIssue.externalId.shouldNotBeNull()
            val isolatedCursor =
                receiver.getMessages(verified, secondExternalId, cursor = "1", limit = 10).shouldBeRight()
            isolatedCursor.outcome shouldBe "cursor_expired"
            isolatedCursor.resumeCursor shouldBe "0"
        }
    })
