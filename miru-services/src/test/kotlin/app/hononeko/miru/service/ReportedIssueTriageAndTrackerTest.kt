package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.issues.CanonicalIssueActivity
import app.hononeko.miru.issues.CanonicalIssueCapabilities
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueDecision
import app.hononeko.miru.issues.CanonicalIssueDecisionKind
import app.hononeko.miru.issues.CanonicalIssueDecisionOutcome
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.issues.CanonicalIssueSourceStatus
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.issues.CanonicalIssueTarget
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

private class WritableFakeIssueProvider(
    override val source: CanonicalSourceRef,
    var decisionHandler: (CanonicalIssueDecision) -> Either<MiruError, CanonicalIssueDecisionOutcome>,
    override val capabilities: CanonicalIssueCapabilities =
        CanonicalIssueCapabilities(
            supportsDetail = true,
            supportedDecisions =
                setOf(
                    CanonicalIssueDecisionKind.RESOLVE,
                    CanonicalIssueDecisionKind.REOPEN,
                    CanonicalIssueDecisionKind.DISMISS,
                    CanonicalIssueDecisionKind.REPLY,
                ),
        ),
) : CanonicalIssueProvider {
    val recordedDecisions = mutableListOf<CanonicalIssueDecision>()

    override suspend fun fetchStatus(): Either<MiruError, CanonicalIssueSourceStatus> =
        CanonicalIssueSourceStatus(
            enabled = true,
            accessMode = CanonicalAccessMode.FULL,
            effectiveDecisions = capabilities.supportedDecisions,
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

    override suspend fun applyDecision(decision: CanonicalIssueDecision): Either<MiruError, CanonicalIssueDecisionOutcome> {
        recordedDecisions += decision
        return decisionHandler(decision)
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
            coEvery { serverRepo.findAll() } returns
                listOf(
                    MediaServerRecord(
                        id = serverId,
                        name = "Home Silo",
                        serverType = "SILO",
                        machineId = "mach-1",
                        baseUrl = "http://silo.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).right()
            coEvery { serverRepo.findById(serverId) } returns
                MediaServerRecord(
                    id = serverId,
                    name = "Home Silo",
                    serverType = "SILO",
                    machineId = "mach-1",
                    baseUrl = "http://silo.local",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ).right()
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

        test("ReportedIssueTriageService dispatches native REST resolve, dismiss, reopen, reply and handles 403 scope degradation") {
            val repo = InMemoryReportedIssueRepository()
            val (serverRepo, userRepo, accountRepo) = buildMocks()
            val source = CanonicalSourceRef("silo", "srv-silo-1", "Home Silo", "srv-silo-1", "https://silo.example.com")
            var currentEtag = "etag-1"
            val provider =
                WritableFakeIssueProvider(source = source, decisionHandler = { decision ->
                    when (decision) {
                        is CanonicalIssueDecision.Resolve -> {
                            currentEtag = "etag-2"
                            CanonicalIssueDecisionOutcome
                                .Updated(
                                    CanonicalMediaIssue(
                                        externalId = decision.externalIssueId,
                                        revision = currentEtag,
                                        status = CanonicalIssueStatus.RESOLVED,
                                        category = CanonicalIssueCategory.AUDIO,
                                        target = CanonicalIssueTarget(CanonicalMediaType.MOVIE, "Arrival"),
                                        resolutionNote = decision.note,
                                        createdAtMs = 10_000L,
                                        updatedAtMs = 20_000L,
                                        resolvedAtMs = 20_000L,
                                    ),
                                ).right()
                        }
                        is CanonicalIssueDecision.Reopen -> {
                            currentEtag = "etag-3"
                            CanonicalIssueDecisionOutcome
                                .Updated(
                                    CanonicalMediaIssue(
                                        externalId = decision.externalIssueId,
                                        revision = currentEtag,
                                        status = CanonicalIssueStatus.OPEN,
                                        category = CanonicalIssueCategory.AUDIO,
                                        target = CanonicalIssueTarget(CanonicalMediaType.MOVIE, "Arrival"),
                                        createdAtMs = 10_000L,
                                        updatedAtMs = 25_000L,
                                    ),
                                ).right()
                        }
                        is CanonicalIssueDecision.Dismiss -> {
                            currentEtag = "etag-4"
                            CanonicalIssueDecisionOutcome
                                .Updated(
                                    CanonicalMediaIssue(
                                        externalId = decision.externalIssueId,
                                        revision = currentEtag,
                                        status = CanonicalIssueStatus.DISMISSED,
                                        category = CanonicalIssueCategory.AUDIO,
                                        target = CanonicalIssueTarget(CanonicalMediaType.MOVIE, "Arrival"),
                                        resolutionNote = decision.note,
                                        createdAtMs = 10_000L,
                                        updatedAtMs = 30_000L,
                                        resolvedAtMs = 30_000L,
                                    ),
                                ).right()
                        }
                        is CanonicalIssueDecision.Reply ->
                            CanonicalIssueDecisionOutcome
                                .Replied(
                                    CanonicalIssueActivity(
                                        id = "act-1",
                                        kind = "comment",
                                        audience = "reporter",
                                        authorRole = "admin",
                                        authorName = "Admin User",
                                        body = decision.message,
                                        createdAtMs = 22_000L,
                                    ),
                                ).right()
                    }
                })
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
                    effectiveDecisions = provider.capabilities.supportedDecisions,
                    openCount = 1,
                    resolvedCount = 0,
                    dismissedCount = 0,
                ),
            )
            repo.upsertOne(
                ReportedIssueCacheRecord(
                    id = "issue-1",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    serverId = "srv-silo-1",
                    externalIssueId = "ext-1",
                    revision = "etag-1",
                    status = CanonicalIssueStatus.OPEN,
                    category = CanonicalIssueCategory.AUDIO,
                    mediaType = CanonicalMediaType.MOVIE,
                    title = "Arrival",
                    reportedAtMs = 10_000L,
                    updatedAtMs = 10_000L,
                    firstSeenAtMs = 10_000L,
                    syncedAtMs = 10_000L,
                ),
            )

            // Non-admin rejected
            triageService
                .applyDecision(TRIAGE_VIEWER, "issue-1", CanonicalIssueDecisionKind.RESOLVE)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()

            // Resolve with note
            val resolved =
                triageService
                    .applyDecision(TRIAGE_ADMIN, "issue-1", CanonicalIssueDecisionKind.RESOLVE, note = "Fixed audio")
                    .shouldBeRight()
            resolved.item.status shouldBe CanonicalIssueStatus.RESOLVED
            resolved.item.resolutionNote shouldBe "Fixed audio"
            resolved.item.revision shouldBe "etag-2"
            repo.findSourceStatus("silo", "srv-silo-1").shouldBeRight().shouldNotBeNull().apply {
                openCount shouldBe 0
                resolvedCount shouldBe 1
            }

            // Cannot resolve an already resolved issue
            triageService
                .applyDecision(TRIAGE_ADMIN, "issue-1", CanonicalIssueDecisionKind.RESOLVE)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Reply appends activity
            val replied =
                triageService
                    .applyDecision(TRIAGE_ADMIN, "issue-1", CanonicalIssueDecisionKind.REPLY, message = "Try again now")
                    .shouldBeRight()
            replied.activity.any { it.id == "act-1" && it.body == "Try again now" } shouldBe true

            // Reopen then dismiss
            val reopened =
                triageService
                    .applyDecision(TRIAGE_ADMIN, "issue-1", CanonicalIssueDecisionKind.REOPEN)
                    .shouldBeRight()
            reopened.item.status shouldBe CanonicalIssueStatus.OPEN
            reopened.item.resolutionNote.shouldBeNull()

            val dismissed =
                triageService
                    .applyDecision(TRIAGE_ADMIN, "issue-1", CanonicalIssueDecisionKind.DISMISS, note = "Not reproducible")
                    .shouldBeRight()
            dismissed.item.status shouldBe CanonicalIssueStatus.DISMISSED

            // 403 insufficient scope degrades source status to READ_ONLY
            provider.decisionHandler = {
                MiruError
                    .UpstreamAuthError(
                        provider = "silo",
                        message = "Forbidden",
                        reason = UpstreamAuthReason.INSUFFICIENT_SCOPE,
                        httpStatusCode = 403,
                    ).left()
            }
            triageService
                .applyDecision(TRIAGE_ADMIN, "issue-1", CanonicalIssueDecisionKind.REOPEN)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            val degraded = repo.findSourceStatus("silo", "srv-silo-1").shouldBeRight().shouldNotBeNull()
            degraded.accessMode shouldBe CanonicalAccessMode.READ_ONLY
            degraded.effectiveDecisions shouldBe emptySet()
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
            val scopedProvider = WritableFakeIssueProvider(source = source, decisionHandler = { MiruError.Conflict("unused").left() })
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
            // Reopen tracked issue so it appears in findOpenIssuesForMedia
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

            // Bound scope rejects deleted server or mismatched server type
            coEvery { serverRepo.findById("deleted-srv") } returns null.right()
            receiver
                .testConnection(verifiedTrackerWebhook(serverId = "deleted-srv"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()
            receiver
                .testConnection(verifiedTrackerWebhook(sourceType = "plex"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()
        }

        test("ReportedIssueTriageService falls back to tracker state on live 403 and refreshes cache on 409 conflict") {
            val repo = InMemoryReportedIssueRepository()
            val (serverRepo, userRepo, accountRepo) = buildMocks()
            val source = CanonicalSourceRef("silo", "srv-silo-1", "Home Silo", "srv-silo-1")
            var detailRefreshed = false
            val provider =
                object : CanonicalIssueProvider {
                    override val source: CanonicalSourceRef = source
                    override val capabilities: CanonicalIssueCapabilities =
                        CanonicalIssueCapabilities(
                            supportsDetail = true,
                            supportedDecisions =
                                setOf(
                                    CanonicalIssueDecisionKind.RESOLVE,
                                    CanonicalIssueDecisionKind.REOPEN,
                                    CanonicalIssueDecisionKind.DISMISS,
                                    CanonicalIssueDecisionKind.REPLY,
                                ),
                        )
                    var nextDecisionError: MiruError = MiruError.Conflict("stale etag")

                    override suspend fun fetchStatus(): Either<MiruError, CanonicalIssueSourceStatus> =
                        CanonicalIssueSourceStatus(true, CanonicalAccessMode.FULL, capabilities.supportedDecisions).right()

                    override suspend fun fetchIssuesPage(
                        cursor: String?,
                        pageSize: Int,
                    ): Either<MiruError, CanonicalPage<CanonicalMediaIssue>> =
                        CanonicalPage<CanonicalMediaIssue>(emptyList(), null).right()

                    override suspend fun fetchIssueDetail(externalIssueId: String): Either<MiruError, CanonicalMediaIssueDetail> {
                        detailRefreshed = true
                        return CanonicalMediaIssueDetail(
                            issue =
                                CanonicalMediaIssue(
                                    externalId = externalIssueId,
                                    revision = "etag-fresh",
                                    status = CanonicalIssueStatus.OPEN,
                                    category = CanonicalIssueCategory.AUDIO,
                                    target = CanonicalIssueTarget(CanonicalMediaType.MOVIE, "Dune"),
                                    createdAtMs = 10_000L,
                                    updatedAtMs = 15_000L,
                                ),
                        ).right()
                    }

                    override fun buildDeepLinkUrl(externalIssueId: String?): String? = null

                    override suspend fun applyDecision(
                        decision: CanonicalIssueDecision,
                    ): Either<MiruError, CanonicalIssueDecisionOutcome> = nextDecisionError.left()
                }
            repo.upsertSourceStatus(
                ReportedIssueSourceStatusRecord(
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    serverId = "srv-silo-1",
                    reportingEnabled = true,
                    accessMode = CanonicalAccessMode.FULL,
                    effectiveDecisions = provider.capabilities.supportedDecisions,
                    openCount = 1,
                ),
            )
            repo.upsertOne(
                ReportedIssueCacheRecord(
                    id = "tracked-fallback-1",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    serverId = "srv-silo-1",
                    externalIssueId = "ext-fb-1",
                    revision = "etag-stale",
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
            val registry = registryOf(provider)
            val queryService = ReportedIssueQueryService(registry, repo, serverRepo, userRepo, accountRepo)
            val triageService = ReportedIssueTriageService(registry, repo, queryService, clock = { 20_000L })

            // 409 Conflict refreshes cached revision from upstream detail
            triageService
                .applyDecision(TRIAGE_ADMIN, "tracked-fallback-1", CanonicalIssueDecisionKind.RESOLVE)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            detailRefreshed shouldBe true
            repo.findById("tracked-fallback-1").shouldBeRight().shouldNotBeNull().revision shouldBe "etag-fresh"

            // Live 403 INSUFFICIENT_SCOPE degrades source to READ_ONLY AND falls back to tracker-managed state
            provider.nextDecisionError =
                MiruError.UpstreamAuthError(
                    provider = "silo",
                    message = "Forbidden",
                    reason = UpstreamAuthReason.INSUFFICIENT_SCOPE,
                    httpStatusCode = 403,
                )
            val resolvedFallback =
                triageService
                    .applyDecision(TRIAGE_ADMIN, "tracked-fallback-1", CanonicalIssueDecisionKind.RESOLVE, note = "Fixed locally")
                    .shouldBeRight()
            resolvedFallback.item.status shouldBe CanonicalIssueStatus.RESOLVED
            resolvedFallback.item.resolutionNote shouldBe "Fixed locally"
            repo.findSourceStatus("silo", "srv-silo-1").shouldBeRight().shouldNotBeNull().accessMode shouldBe
                CanonicalAccessMode.READ_ONLY
        }
    })
