package app.hononeko.miru.http

import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ReportedIssuesConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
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
import app.hononeko.miru.leadership.MutableLeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedInboundWebhookRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedReportedIssueRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.IntegrationRouteDeps
import app.hononeko.miru.runtime.OperationsRouteDeps
import app.hononeko.miru.service.CreateInboundWebhookCommand
import app.hononeko.miru.service.GenericInboundWebhookClassifier
import app.hononeko.miru.service.InboundWebhookRateLimiter
import app.hononeko.miru.service.InboundWebhookService
import app.hononeko.miru.service.IssueTrackerReceiverService
import app.hononeko.miru.service.ReportedIssueQueryService
import app.hononeko.miru.service.ReportedIssueSyncService
import app.hononeko.miru.service.ReportedIssueTriageService
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHmacScheme
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import app.hononeko.miru.webhook.inbound.TriggerSubmissionResult
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.nio.file.Files

class IssueTrackerAndTriageRoutesTest :
    FunSpec({
        test("Admin triage and native issue_tracker.v1 receiver routes enforce auth, leadership, idempotency, and relay") {
            val tempDir = Files.createTempDirectory("miru-issue-tracker-routes-")
            val dbPath = tempDir.resolve("miru.db").toString()
            val dbConfig = DatabaseConfig.Sqlite(dbPath)
            val handle = DatabaseFactory.createAndMigrate(dbConfig).shouldBeRight()
            try {
                val accountRepo = ExposedAuthAccountRepository(handle)
                val sessionRepo = ExposedAuthSessionRepository(handle)
                val apiKeyRepo = ExposedApiKeyRepository(handle)
                val prefsRepo = ExposedUserPreferencesRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val serverRepo = ExposedMediaServerRepository(handle)
                val libraryRepo = ExposedLibraryRepository(handle)
                val issueRepo = ExposedReportedIssueRepository(handle)
                val inboundRepo = ExposedInboundWebhookRepository(handle)
                val txRunner = ExposedTransactionRunner(handle)

                val authConfig =
                    AuthConfig(
                        mode = AuthMode.LOCAL,
                        sessionSecret = TestCredentials.sessionSecret(),
                        allowLocalLogin = true,
                    )
                val authService =
                    AuthService(
                        accountRepository = accountRepo,
                        sessionRepository = sessionRepo,
                        apiKeyRepository = apiKeyRepo,
                        userRepository = userRepo,
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                        preferencesRepository = prefsRepo,
                    )
                val adminSetup =
                    authService
                        .setupInitialAdmin("admin", TestCredentials.password())
                        .shouldBeRight()
                val adminKey =
                    authService
                        .createApiKey(adminSetup.principal.accountId, "admin-key", MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey

                val serverId = "srv-silo-tracker-1"
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = serverId,
                            name = "Silo Tracker",
                            serverType = "SILO",
                            machineId = "mach-silo-tracker-1",
                            baseUrl = "http://silo-tracker.local",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val source = CanonicalSourceRef("silo", serverId, "Silo Tracker", serverId, "https://silo.example.com")
                val fakeProvider =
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

                        override suspend fun fetchStatus(): Either<MiruError, CanonicalIssueSourceStatus> =
                            CanonicalIssueSourceStatus(
                                enabled = true,
                                accessMode = CanonicalAccessMode.FULL,
                                effectiveDecisions = capabilities.supportedDecisions,
                            ).right()

                        override suspend fun fetchIssuesPage(
                            cursor: String?,
                            pageSize: Int,
                        ): Either<MiruError, CanonicalPage<CanonicalMediaIssue>> =
                            CanonicalPage<CanonicalMediaIssue>(emptyList(), null).right()

                        override suspend fun fetchIssueDetail(
                            externalIssueId: String,
                        ): Either<MiruError, CanonicalMediaIssueDetail> =
                            MiruError.NotFound("Issue", externalIssueId).left()

                        override fun buildDeepLinkUrl(externalIssueId: String?): String =
                            "https://silo.example.com/admin/issues"

                        override suspend fun applyDecision(
                            decision: CanonicalIssueDecision,
                        ): Either<MiruError, CanonicalIssueDecisionOutcome> =
                            when (decision) {
                                is CanonicalIssueDecision.Resolve ->
                                    CanonicalIssueDecisionOutcome
                                        .Updated(
                                            CanonicalMediaIssue(
                                                externalId = decision.externalIssueId,
                                                revision = "etag-2",
                                                status = CanonicalIssueStatus.RESOLVED,
                                                category = CanonicalIssueCategory.VIDEO,
                                                target = CanonicalIssueTarget(CanonicalMediaType.MOVIE, "Interstellar"),
                                                resolutionNote = decision.note,
                                                createdAtMs = 10_000L,
                                                updatedAtMs = 20_000L,
                                                resolvedAtMs = 20_000L,
                                            ),
                                        ).right()
                                is CanonicalIssueDecision.Dismiss ->
                                    CanonicalIssueDecisionOutcome
                                        .Updated(
                                            CanonicalMediaIssue(
                                                externalId = decision.externalIssueId,
                                                revision = "etag-3",
                                                status = CanonicalIssueStatus.DISMISSED,
                                                category = CanonicalIssueCategory.VIDEO,
                                                target = CanonicalIssueTarget(CanonicalMediaType.MOVIE, "Interstellar"),
                                                resolutionNote = decision.note,
                                                createdAtMs = 10_000L,
                                                updatedAtMs = 21_000L,
                                                resolvedAtMs = 21_000L,
                                            ),
                                        ).right()
                                is CanonicalIssueDecision.Reopen ->
                                    CanonicalIssueDecisionOutcome
                                        .Updated(
                                            CanonicalMediaIssue(
                                                externalId = decision.externalIssueId,
                                                revision = "etag-4",
                                                status = CanonicalIssueStatus.OPEN,
                                                category = CanonicalIssueCategory.VIDEO,
                                                target = CanonicalIssueTarget(CanonicalMediaType.MOVIE, "Interstellar"),
                                                createdAtMs = 10_000L,
                                                updatedAtMs = 22_000L,
                                            ),
                                        ).right()
                                is CanonicalIssueDecision.Reply ->
                                    CanonicalIssueDecisionOutcome
                                        .Replied(
                                            CanonicalIssueActivity(
                                                id = "act-reply-1",
                                                kind = "comment",
                                                audience = "reporter",
                                                authorRole = "admin",
                                                authorName = "admin",
                                                body = decision.message,
                                                createdAtMs = 23_000L,
                                            ),
                                        ).right()
                            }
                    }

                val registry =
                    object : CanonicalIssueSourceRegistry {
                        override suspend fun listSources(): Either<MiruError, List<CanonicalIssueProvider>> =
                            listOf(fakeProvider).right()

                        override suspend fun findSource(
                            providerType: String,
                            instanceId: String,
                        ): Either<MiruError, CanonicalIssueProvider?> =
                            fakeProvider
                                .takeIf {
                                    it.source.providerType.equals(providerType, ignoreCase = true) &&
                                        it.source.instanceId == instanceId
                                }.right()

                        override suspend fun availability(): Either<MiruError, CanonicalSourceAvailability> =
                            CanonicalSourceAvailability(configuredSourceCount = 1, enabledSourceCount = 1).right()
                    }

                val syncService =
                    ReportedIssueSyncService(registry, issueRepo, libraryRepo, userRepo, accountRepo, txRunner)
                val queryService =
                    ReportedIssueQueryService(registry, issueRepo, serverRepo, userRepo, accountRepo)
                val triageService = ReportedIssueTriageService(registry, issueRepo, queryService)
                val trackerReceiver =
                    IssueTrackerReceiverService(
                        reportedIssueRepository = issueRepo,
                        mediaServerRepository = serverRepo,
                        mediaGraphReadRepository = libraryRepo,
                        userRepository = userRepo,
                        authAccountRepository = accountRepo,
                    )
                val inboundService =
                    InboundWebhookService(
                        repository = inboundRepo,
                        triggerSink = { TriggerSubmissionResult.ACCEPTED },
                        classifiers = listOf(GenericInboundWebhookClassifier()),
                        encryptionKey = TestCredentials.encryptionKey(),
                    )
                val createdEndpoint =
                    inboundService
                        .createEndpoint(
                            principal = adminSetup.principal,
                            command =
                                CreateInboundWebhookCommand(
                                    name = "Silo Issue Tracker",
                                    classifierKey = "generic",
                                    authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                                    allowedTopics = listOf(InboundWebhookTopic.REPORTED_ISSUES),
                                    sourceType = "silo",
                                    sourceInstanceId = serverId,
                                    receiverBaseUrl = "https://miru.example.com",
                                ),
                        ).shouldBeRight()
                val endpointId = createdEndpoint.endpoint.id
                val endpointToken = createdEndpoint.secret

                // Seed a REST-backed issue for triage endpoints
                issueRepo
                    .upsertSourceStatus(
                        ReportedIssueSourceStatusRecord(
                            sourceType = "silo",
                            sourceInstanceId = serverId,
                            serverId = serverId,
                            reportingEnabled = true,
                            accessMode = CanonicalAccessMode.FULL,
                            effectiveDecisions = fakeProvider.capabilities.supportedDecisions,
                            openCount = 1,
                            resolvedCount = 0,
                            dismissedCount = 0,
                        ),
                    ).shouldBeRight()
                issueRepo
                    .upsertOne(
                        ReportedIssueCacheRecord(
                            id = "rest-issue-1",
                            sourceType = "silo",
                            sourceInstanceId = serverId,
                            serverId = serverId,
                            externalIssueId = "ext-rest-1",
                            revision = "etag-1",
                            status = CanonicalIssueStatus.OPEN,
                            category = CanonicalIssueCategory.VIDEO,
                            mediaType = CanonicalMediaType.MOVIE,
                            title = "Interstellar",
                            reportedAtMs = 10_000L,
                            updatedAtMs = 10_000L,
                            firstSeenAtMs = 10_000L,
                            syncedAtMs = 10_000L,
                        ),
                    ).shouldBeRight()

                val leadershipState = MutableLeadershipState(initialLeader = true)
                val appConfig =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = dbConfig,
                        session = SessionConfig(),
                        auth = authConfig,
                        issues = ReportedIssuesConfig(enabled = true),
                    )

                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            auth = AuthRouteDeps(authService = authService),
                            operations =
                                OperationsRouteDeps(
                                    inboundWebhookService = inboundService,
                                    inboundWebhookRateLimiter = InboundWebhookRateLimiter(),
                                ),
                            integrations =
                                IntegrationRouteDeps(
                                    reportedIssueQueryService = queryService,
                                    reportedIssueSyncService = syncService,
                                    reportedIssueTriageService = triageService,
                                    issueTrackerReceiverService = trackerReceiver,
                                ),
                            serverOptions = HttpServerOptions(leadershipState = leadershipState),
                        )
                    }

                    // 1. Admin REST triage endpoints: resolve -> reply -> reopen -> dismiss
                    val resolveResp =
                        client.post("/api/v1/admin/issues/rest-issue-1/resolve") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"note":"Replaced video track","expectedRevision":"etag-1"}""")
                        }
                    resolveResp.status shouldBe HttpStatusCode.OK
                    val resolvedDetail =
                        MiruJson.decodeFromString(ReportedIssueDetailResponse.serializer(), resolveResp.bodyAsText())
                    resolvedDetail.item.status shouldBe "resolved"
                    resolvedDetail.item.resolutionNote shouldBe "Replaced video track"

                    val replyResp =
                        client.post("/api/v1/admin/issues/rest-issue-1/replies") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"message":"Please refresh playback"}""")
                        }
                    replyResp.status shouldBe HttpStatusCode.Created
                    val repliedDetail =
                        MiruJson.decodeFromString(ReportedIssueDetailResponse.serializer(), replyResp.bodyAsText())
                    repliedDetail.activity.any { it.body == "Please refresh playback" } shouldBe true

                    val reopenResp =
                        client.post("/api/v1/admin/issues/rest-issue-1/reopen") {
                            header("X-Api-Key", adminKey)
                        }
                    reopenResp.status shouldBe HttpStatusCode.OK
                    MiruJson
                        .decodeFromString(ReportedIssueDetailResponse.serializer(), reopenResp.bodyAsText())
                        .item.status shouldBe "open"

                    val dismissResp =
                        client.post("/api/v1/admin/issues/rest-issue-1/dismiss") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"note":"Duplicate report"}""")
                        }
                    dismissResp.status shouldBe HttpStatusCode.OK
                    MiruJson
                        .decodeFromString(ReportedIssueDetailResponse.serializer(), dismissResp.bodyAsText())
                        .item.status shouldBe "dismissed"

                    // 2. Native issue_tracker.v1 receiver routes reject missing/wrong bearer token (401)
                    client
                        .post("/api/v1/webhooks/inbound/$endpointId/issue-tracker/test")
                        .status shouldBe HttpStatusCode.Unauthorized

                    val testResp =
                        client.post("/api/v1/webhooks/inbound/$endpointId/issue-tracker/test") {
                            header(HttpHeaders.Authorization, "Bearer $endpointToken")
                        }
                    testResp.status shouldBe HttpStatusCode.OK
                    MiruJson
                        .decodeFromString(IssueTrackerTestResponseDto.serializer(), testResp.bodyAsText())
                        .ok shouldBe true

                    // CreateIssue -> FindIssue -> SetIssueStatus -> GetIssues -> PostMessage -> admin internal reply -> GetMessages
                    val createBody =
                        """
                        {"siloIssueId":"silo-iss-500","filingRef":"fref-500","targetKind":"movie",
                         "title":"Arrival","year":2016,"ids":{"tmdb":"329865"},
                         "category":"audio","message":"Audio stutter"}
                        """.trimIndent()
                    val createResp =
                        client.post("/api/v1/webhooks/inbound/$endpointId/issue-tracker/issues") {
                            header(HttpHeaders.Authorization, "Bearer $endpointToken")
                            contentType(ContentType.Application.Json)
                            setBody(createBody)
                        }
                    createResp.status shouldBe HttpStatusCode.OK
                    val createdTracker =
                        MiruJson.decodeFromString(CreateTrackerIssueResponseDto.serializer(), createResp.bodyAsText())
                    createdTracker.outcome shouldBe "created"
                    val trackedExternalId = createdTracker.externalId.shouldNotBeNull()

                    val findResp =
                        client.post("/api/v1/webhooks/inbound/$endpointId/issue-tracker/issues/find") {
                            header(HttpHeaders.Authorization, "Bearer $endpointToken")
                            contentType(ContentType.Application.Json)
                            setBody(createBody)
                        }
                    findResp.status shouldBe HttpStatusCode.OK
                    MiruJson
                        .decodeFromString(FindTrackerIssueResponseDto.serializer(), findResp.bodyAsText())
                        .outcome shouldBe "found"

                    val setStatusResp =
                        client.post("/api/v1/webhooks/inbound/$endpointId/issue-tracker/issues/$trackedExternalId/status") {
                            header(HttpHeaders.Authorization, "Bearer $endpointToken")
                            contentType(ContentType.Application.Json)
                            setBody("""{"status":"resolved","generation":4,"operationId":"op-4"}""")
                        }
                    setStatusResp.status shouldBe HttpStatusCode.OK
                    MiruJson
                        .decodeFromString(SetTrackerIssueStatusResponseDto.serializer(), setStatusResp.bodyAsText())
                        .outcome shouldBe "done"

                    val batchResp =
                        client.post("/api/v1/webhooks/inbound/$endpointId/issue-tracker/issues/batch") {
                            header(HttpHeaders.Authorization, "Bearer $endpointToken")
                            contentType(ContentType.Application.Json)
                            setBody("""{"externalIds":["$trackedExternalId","missing-id"]}""")
                        }
                    batchResp.status shouldBe HttpStatusCode.OK
                    val batch = MiruJson.decodeFromString(GetTrackerIssuesResponseDto.serializer(), batchResp.bodyAsText())
                    batch.states shouldHaveSize 2
                    batch.states[0].statusGeneration shouldBe 4L
                    batch.states[1].outcome shouldBe "missing"

                    val postMsgResp =
                        client.post("/api/v1/webhooks/inbound/$endpointId/issue-tracker/issues/$trackedExternalId/messages") {
                            header(HttpHeaders.Authorization, "Bearer $endpointToken")
                            contentType(ContentType.Application.Json)
                            setBody(
                                """
                                {"siloMessageId":"sm-1","seq":1,"authorRole":"reporter",
                                 "authorDisplayName":"Alice","body":"Still out of sync"}
                                """.trimIndent(),
                            )
                        }
                    postMsgResp.status shouldBe HttpStatusCode.OK
                    MiruJson
                        .decodeFromString(PostTrackerMessageResponseDto.serializer(), postMsgResp.bodyAsText())
                        .outcome shouldBe "posted"

                    // Admin posts internal note via Miru API -> returned by GetMessages without echoing sm-1
                    val internalNoteResp =
                        client.post("/api/v1/admin/issues/$trackedExternalId/replies") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"message":"Internal triage note","reporterVisible":false}""")
                        }
                    internalNoteResp.status shouldBe HttpStatusCode.Created

                    val getMsgsUrl =
                        "/api/v1/webhooks/inbound/$endpointId/issue-tracker/issues/$trackedExternalId/messages?cursor=0&limit=10"
                    val getMsgsResp =
                        client.get(getMsgsUrl) {
                            header(HttpHeaders.Authorization, "Bearer $endpointToken")
                        }
                    getMsgsResp.status shouldBe HttpStatusCode.OK
                    val msgs = MiruJson.decodeFromString(GetTrackerMessagesResponseDto.serializer(), getMsgsResp.bodyAsText())
                    msgs.outcome shouldBe "ok"
                    msgs.messages.map { it.body } shouldContainExactly listOf("Internal triage note")
                    msgs.messages.single().reporterVisible shouldBe false

                    // Standby follower rejects leader-only writes (503) while allowing followerSafe /test and /issues/batch
                    leadershipState.setLeader(false)
                    client
                        .post("/api/v1/webhooks/inbound/$endpointId/issue-tracker/issues") {
                            header(HttpHeaders.Authorization, "Bearer $endpointToken")
                            contentType(ContentType.Application.Json)
                            setBody(createBody)
                        }.status shouldBe HttpStatusCode.ServiceUnavailable
                    client
                        .post("/api/v1/webhooks/inbound/$endpointId/issue-tracker/test") {
                            header(HttpHeaders.Authorization, "Bearer $endpointToken")
                        }.status shouldBe HttpStatusCode.OK

                    // 3. CSRF exemption & HMAC canonical request-target binding on issue-tracker routes
                    leadershipState.setLeader(true)
                    val hmacEndpoint =
                        inboundService
                            .createEndpoint(
                                principal = adminSetup.principal,
                                command =
                                    CreateInboundWebhookCommand(
                                        name = "Silo HMAC Tracker",
                                        classifierKey = "generic",
                                        authMode = InboundWebhookAuthMode.HMAC_SHA256,
                                        hmacScheme = InboundWebhookHmacScheme.MIRU_V1,
                                        allowedTopics = listOf(InboundWebhookTopic.REPORTED_ISSUES),
                                        sourceType = "silo",
                                        sourceInstanceId = serverId,
                                        receiverBaseUrl = "https://miru.example.com",
                                    ),
                            ).shouldBeRight()
                    val hmacId = hmacEndpoint.endpoint.id
                    val hmacSecret = hmacEndpoint.secret
                    val nowSec = (System.currentTimeMillis() / 1_000L).toString()

                    fun signTarget(
                        method: String,
                        uri: String,
                        body: String,
                    ): String {
                        val mac = Mac.getInstance("HmacSHA256")
                        mac.init(SecretKeySpec(hmacSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
                        mac.update("$nowSec.$method $uri.".toByteArray(Charsets.UTF_8))
                        val bytes = mac.doFinal(body.toByteArray(Charsets.UTF_8))
                        return "sha256=" + bytes.joinToString("") { "%02x".format(it) }
                    }

                    val hmacTestUri = "/api/v1/webhooks/inbound/$hmacId/issue-tracker/test"
                    // Cross-origin Origin header must NOT trigger CSRF 403 on issue-tracker HMAC routes
                    client
                        .post(hmacTestUri) {
                            header(HttpHeaders.Origin, "https://silo.external.example")
                            header("X-Miru-Timestamp", nowSec)
                            header("X-Miru-Signature-256", signTarget("POST", hmacTestUri, ""))
                        }.status shouldBe HttpStatusCode.OK

                    // Signature for POST /test (empty body) must NOT be replayable against GET /issues/{id}/messages
                    val replayMessagesUri =
                        "/api/v1/webhooks/inbound/$hmacId/issue-tracker/issues/$trackedExternalId/messages?cursor=0&limit=10"
                    client
                        .get(replayMessagesUri) {
                            header("X-Miru-Timestamp", nowSec)
                            header("X-Miru-Signature-256", signTarget("POST", hmacTestUri, ""))
                        }.status shouldBe HttpStatusCode.Unauthorized
                    // Properly target-bound GET /issues/{id}/messages succeeds
                    client
                        .get(replayMessagesUri) {
                            header("X-Miru-Timestamp", nowSec)
                            header("X-Miru-Signature-256", signTarget("GET", replayMessagesUri, ""))
                        }.status shouldBe HttpStatusCode.OK

                    // Non-JSON Content-Type with non-empty body on /resolve returns 415
                    client
                        .post("/api/v1/admin/issues/rest-issue-1/resolve") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Text.Plain)
                            setBody("""{"note":"bad"}""")
                        }.status shouldBe HttpStatusCode.UnsupportedMediaType
                }
            } finally {
                handle.close()
                tempDir.toFile().deleteRecursively()
            }
        }
    })
