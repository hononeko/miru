package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.artwork.CachedArtwork
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.RequestPosterProxy
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalActorRef
import app.hononeko.miru.canonical.CanonicalExternalIds
import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.MediaRequestsConfig
import app.hononeko.miru.config.NotificationsConfig
import app.hononeko.miru.config.ReportedIssuesConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.http.auth.installMiruAuth
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaRequestRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalMediaRequest
import app.hononeko.miru.requests.CanonicalRequestCapabilities
import app.hononeko.miru.requests.CanonicalRequestDecision
import app.hononeko.miru.requests.CanonicalRequestDecisionKind
import app.hononeko.miru.requests.CanonicalRequestDecisionOutcome
import app.hononeko.miru.requests.CanonicalRequestEvent
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import app.hononeko.miru.requests.CanonicalRequestSourceStatus
import app.hononeko.miru.requests.CanonicalRequestStatus
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.IntegrationRouteDeps
import app.hononeko.miru.service.MediaRequestConfigService
import app.hononeko.miru.service.MediaRequestQueryService
import app.hononeko.miru.service.MediaRequestSyncService
import app.hononeko.miru.service.MediaRequestTriageService
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.file.Files

private class RouteTestCanonicalProvider(
    override val source: CanonicalSourceRef,
    var items: MutableList<CanonicalMediaRequest>,
    var onDecision: ((CanonicalRequestDecision) -> Either<MiruError, CanonicalRequestDecisionOutcome>)? = null,
) : CanonicalRequestProvider {
    override val capabilities =
        CanonicalRequestCapabilities(
            supportedDecisions =
                setOf(
                    CanonicalRequestDecisionKind.APPROVE,
                    CanonicalRequestDecisionKind.DECLINE,
                    CanonicalRequestDecisionKind.RETRY,
                    CanonicalRequestDecisionKind.CANCEL,
                ),
            supportsDeclineReason = true,
            supportsCancelReason = true,
            supportsEvents = true,
        )

    override suspend fun fetchStatus(): Either<MiruError, CanonicalRequestSourceStatus> =
        CanonicalRequestSourceStatus(
            enabled = true,
            accessMode = CanonicalAccessMode.FULL,
            effectiveDecisions = capabilities.supportedDecisions,
            needsApproval = items.count { it.status == CanonicalRequestStatus.PENDING },
        ).right()

    override suspend fun fetchRequestsPage(
        cursor: String?,
        pageSize: Int,
    ): Either<MiruError, CanonicalPage<CanonicalMediaRequest>> = CanonicalPage(items = items.toList()).right()

    override suspend fun fetchRequestEvents(externalRequestId: String): Either<MiruError, List<CanonicalRequestEvent>> =
        listOf(
            CanonicalRequestEvent(
                id = "ev-1",
                type = "requested",
                actorUsername = "alice",
                createdAtMs = 1_000L,
            ),
        ).right()

    override fun buildDeepLinkUrl(
        externalRequestId: String?,
        mediaType: CanonicalRequestMediaType?,
        tmdbId: Long?,
        forAdmin: Boolean,
    ): String? =
        source.validatedExternalBaseUrl?.let { base ->
            if (externalRequestId != null) "$base/admin/requests/$externalRequestId" else "$base/admin/requests"
        }

    override suspend fun applyDecision(
        decision: CanonicalRequestDecision,
    ): Either<MiruError, CanonicalRequestDecisionOutcome> {
        onDecision?.let { return it(decision) }
        val existing = items.firstOrNull { it.externalId == decision.externalRequestId }
            ?: return MiruError.NotFound("Request", decision.externalRequestId).left()
        val updated =
            when (decision) {
                is CanonicalRequestDecision.Approve -> existing.copy(status = CanonicalRequestStatus.APPROVED)
                is CanonicalRequestDecision.Decline ->
                    existing.copy(status = CanonicalRequestStatus.DECLINED, outcomeReason = decision.reason)
                is CanonicalRequestDecision.Retry -> existing.copy(status = CanonicalRequestStatus.QUEUED)
                is CanonicalRequestDecision.Cancel ->
                    existing.copy(status = CanonicalRequestStatus.CANCELLED, outcomeReason = decision.reason)
            }
        items.replaceAll { if (it.externalId == existing.externalId) updated else it }
        return CanonicalRequestDecisionOutcome.Updated(updated).right()
    }
}

class MediaRequestRoutesTest :
    FunSpec({
        test("admin routes enforce RBAC, leaderOnly, sync, list, detail, and bidirectional triage actions") {
            val dir = Files.createTempDirectory("miru-media-requests-routes-")
            val dbPath = dir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val authConfig =
                    AuthConfig(
                        mode = AuthMode.LOCAL,
                        sessionSecret = TestCredentials.sessionSecret(),
                        allowLocalLogin = true,
                    )
                val authService =
                    AuthService(
                        accountRepository = ExposedAuthAccountRepository(handle),
                        sessionRepository = ExposedAuthSessionRepository(handle),
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                        preferencesRepository = ExposedUserPreferencesRepository(handle),
                    )
                val adminPassword = TestCredentials.password()
                val adminLogin = authService.setupInitialAdmin("admin", adminPassword).shouldBeRight()
                val adminKey = authService.createApiKey(adminLogin.principal.accountId, "Admin key", MiruRole.ADMIN).shouldBeRight().rawKey
                val userKey = authService.createApiKey(adminLogin.principal.accountId, "Viewer key", MiruRole.USER).shouldBeRight().rawKey

                val serverId = "srv-silo-1"
                val serverRepo = ExposedMediaServerRepository(handle)
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = serverId,
                            slug = "silo-main",
                            name = "Silo Main",
                            serverType = "silo",
                            machineId = "silo-route-test-1",
                            baseUrl = "http://silo.local:8096",
                            externalUrl = "https://silo.example.com",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val provider =
                    RouteTestCanonicalProvider(
                        source =
                            CanonicalSourceRef(
                                providerType = "silo",
                                instanceId = serverId,
                                displayName = "Silo Main",
                                serverId = serverId,
                                externalBaseUrl = "https://silo.example.com",
                            ),
                        items =
                            mutableListOf(
                                CanonicalMediaRequest(
                                    externalId = "req-101",
                                    status = CanonicalRequestStatus.PENDING,
                                    mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                                    mediaType = CanonicalRequestMediaType.MOVIE,
                                    title = "Arrival",
                                    year = 2016,
                                    externalIds = CanonicalExternalIds(tmdbId = 329865L),
                                    requester = CanonicalActorRef(displayName = "Alice"),
                                    requestedAtMs = 10_000L,
                                ),
                                CanonicalMediaRequest(
                                    externalId = "req-102",
                                    status = CanonicalRequestStatus.PENDING,
                                    mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                                    mediaType = CanonicalRequestMediaType.MOVIE,
                                    title = "Dune",
                                    year = 2021,
                                    externalIds = CanonicalExternalIds(tmdbId = 438631L),
                                    requester = CanonicalActorRef(displayName = "Alice"),
                                    requestedAtMs = 9_000L,
                                ),
                                CanonicalMediaRequest(
                                    externalId = "req-103",
                                    status = CanonicalRequestStatus.FAILED,
                                    mediaStatus = CanonicalMediaAvailabilityStatus.UNKNOWN,
                                    mediaType = CanonicalRequestMediaType.MOVIE,
                                    title = "Solaris",
                                    year = 1972,
                                    externalIds = CanonicalExternalIds(tmdbId = 593L),
                                    requester = CanonicalActorRef(displayName = "Alice"),
                                    requestedAtMs = 8_000L,
                                ),
                                CanonicalMediaRequest(
                                    externalId = "req-104",
                                    status = CanonicalRequestStatus.FAILED,
                                    mediaStatus = CanonicalMediaAvailabilityStatus.UNKNOWN,
                                    mediaType = CanonicalRequestMediaType.MOVIE,
                                    title = "Stalker",
                                    year = 1979,
                                    externalIds = CanonicalExternalIds(tmdbId = 1398L),
                                    requester = CanonicalActorRef(displayName = "Alice"),
                                    requestedAtMs = 7_000L,
                                ),
                            ),
                    )
                val registry =
                    object : CanonicalRequestSourceRegistry {
                        override suspend fun listSources() = listOf(provider).right()

                        override suspend fun findSource(providerType: String, instanceId: String) =
                            provider.takeIf { it.source.providerType == providerType && it.source.instanceId == instanceId }.right()

                        override suspend fun availability() =
                            CanonicalSourceAvailability(configuredSourceCount = 1, enabledSourceCount = 1).right()
                    }

                val mediaRequestRepo = ExposedMediaRequestRepository(handle)
                val libraryRepo = ExposedLibraryRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val accountRepo = ExposedAuthAccountRepository(handle)

                val syncService =
                    MediaRequestSyncService(
                        sourceRegistry = registry,
                        mediaRequestRepository = mediaRequestRepo,
                        mediaGraphReadRepository = libraryRepo,
                        userRepository = userRepo,
                        authAccountRepository = accountRepo,
                    )
                val queryService =
                    MediaRequestQueryService(
                        sourceRegistry = registry,
                        mediaRequestRepository = mediaRequestRepo,
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                        authAccountRepository = accountRepo,
                    )
                val triageService =
                    MediaRequestTriageService(
                        sourceRegistry = registry,
                        mediaRequestRepository = mediaRequestRepo,
                        mediaGraphReadRepository = libraryRepo,
                        userRepository = userRepo,
                        authAccountRepository = accountRepo,
                        queryService = queryService,
                    )
                val configService =
                    MediaRequestConfigService(
                        sourceRegistry = registry,
                        mediaRequestRepository = mediaRequestRepo,
                        usesManagedRealtimeKeyProvider = { it == serverId },
                    )

                val appConfig =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = authConfig,
                    )

                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            auth = AuthRouteDeps(authService = authService),
                            integrations =
                                IntegrationRouteDeps(
                                    mediaRequestQueryService = queryService,
                                    mediaRequestTriageService = triageService,
                                    mediaRequestSyncService = syncService,
                                    mediaRequestConfigService = configService,
                                ),
                        )
                    }

                    // 401 unauthenticated, 403 non-admin
                    client.get("/api/v1/admin/requests/summary").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/admin/requests/config").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/admin/requests/summary") { header("X-Api-Key", userKey) }.status shouldBe HttpStatusCode.Forbidden
                    client.get("/api/v1/admin/requests/config") { header("X-Api-Key", userKey) }.status shouldBe HttpStatusCode.Forbidden
                    client.post("/api/v1/admin/requests/sync") { header("X-Api-Key", userKey) }.status shouldBe HttpStatusCode.Forbidden

                    // Config GET & PUT as admin
                    val cfgRes = client.get("/api/v1/admin/requests/config") { header("X-Api-Key", adminKey) }
                    cfgRes.status shouldBe HttpStatusCode.OK
                    val cfgBody = MiruJson.decodeFromString(MediaRequestConfigResponse.serializer(), cfgRes.bodyAsText())
                    cfgBody.sources shouldHaveSize 1
                    cfgBody.sources.single().usesManagedRealtimeKey shouldBe true
                    cfgBody.sources.single().allowTriage shouldBe true

                    val putCfgRes =
                        client.put("/api/v1/admin/requests/config/silo/$serverId") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"syncEnabled":true,"allowTriage":false,"showExternalUrlToViewers":true}""")
                        }
                    putCfgRes.status shouldBe HttpStatusCode.OK
                    val updatedCfg = MiruJson.decodeFromString(MediaRequestSourceConfigDto.serializer(), putCfgRes.bodyAsText())
                    // allowTriage is env-only (MEDIA_REQUESTS_ALLOW_TRIAGE), so body.allowTriage is ignored
                    updatedCfg.allowTriage shouldBe true
                    updatedCfg.showExternalUrlToViewers shouldBe true
                    updatedCfg.accessMode shouldBe "FULL"

                    // Restore showExternalUrlToViewers = false for the remaining assertions
                    client
                        .put("/api/v1/admin/requests/config/silo/$serverId") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"syncEnabled":true,"allowTriage":true,"showExternalUrlToViewers":false}""")
                        }.status shouldBe HttpStatusCode.OK

                    // Sync as admin
                    val syncRes = client.post("/api/v1/admin/requests/sync") { header("X-Api-Key", adminKey) }
                    syncRes.status shouldBe HttpStatusCode.OK
                    val syncBody = MiruJson.decodeFromString(MediaRequestSyncResponse.serializer(), syncRes.bodyAsText())
                    syncBody.syncedCount shouldBe 4

                    // Summary shows 2 pending and 2 failed
                    val summaryRes = client.get("/api/v1/admin/requests/summary") { header("X-Api-Key", adminKey) }
                    summaryRes.status shouldBe HttpStatusCode.OK
                    val summary = MiruJson.decodeFromString(MediaRequestSummaryResponse.serializer(), summaryRes.bodyAsText())
                    summary.hasSources shouldBe true
                    summary.needsApproval shouldBe 2
                    summary.failed shouldBe 2

                    // List & Detail
                    val listRes = client.get("/api/v1/admin/requests?view=needs_approval") { header("X-Api-Key", adminKey) }
                    listRes.status shouldBe HttpStatusCode.OK
                    val list = MiruJson.decodeFromString(MediaRequestListResponse.serializer(), listRes.bodyAsText())
                    list.items shouldHaveSize 2
                    val requestId = list.items.first { it.externalRequestId == "req-101" }.id
                    val declineRequestId = list.items.first { it.externalRequestId == "req-102" }.id
                    list.items.first { it.externalRequestId == "req-101" }.externalUrl shouldBe
                        "https://silo.example.com/admin/requests/req-101"

                    val failedListRes = client.get("/api/v1/admin/requests?view=failed") { header("X-Api-Key", adminKey) }
                    failedListRes.status shouldBe HttpStatusCode.OK
                    val failedList = MiruJson.decodeFromString(MediaRequestListResponse.serializer(), failedListRes.bodyAsText())
                    val retryRequestId = failedList.items.first { it.externalRequestId == "req-103" }.id
                    val scopeErrorRequestId = failedList.items.first { it.externalRequestId == "req-104" }.id

                    val detailRes = client.get("/api/v1/admin/requests/$requestId") { header("X-Api-Key", adminKey) }
                    detailRes.status shouldBe HttpStatusCode.OK
                    val detail = MiruJson.decodeFromString(MediaRequestDetailResponse.serializer(), detailRes.bodyAsText())
                    detail.events shouldHaveSize 1

                    // Approve (PENDING -> APPROVED), Cancel (APPROVED -> CANCELLED),
                    // Decline (PENDING -> DECLINED), Retry (FAILED -> QUEUED)
                    val approveRes = client.post("/api/v1/admin/requests/$requestId/approve") { header("X-Api-Key", adminKey) }
                    approveRes.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString(MediaRequestItemDto.serializer(), approveRes.bodyAsText()).requestStatus shouldBe "approved"

                    val cancelRes =
                        client.post("/api/v1/admin/requests/$requestId/cancel") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"reason":"No longer needed"}""")
                        }
                    cancelRes.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString(MediaRequestItemDto.serializer(), cancelRes.bodyAsText()).requestStatus shouldBe "cancelled"

                    // Disallowed state transition (cancelling an already-cancelled request) returns 409 Conflict
                    client.post("/api/v1/admin/requests/$requestId/cancel") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.Conflict

                    val declineRes =
                        client.post("/api/v1/admin/requests/$declineRequestId/decline") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"reason":"Duplicate release"}""")
                        }
                    declineRes.status shouldBe HttpStatusCode.OK
                    val declined = MiruJson.decodeFromString(MediaRequestItemDto.serializer(), declineRes.bodyAsText())
                    declined.requestStatus shouldBe "declined"
                    declined.outcomeReason shouldBe "Duplicate release"

                    val retryRes = client.post("/api/v1/admin/requests/$retryRequestId/retry") { header("X-Api-Key", adminKey) }
                    retryRes.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString(MediaRequestItemDto.serializer(), retryRes.bodyAsText()).requestStatus shouldBe "queued"

                    // Upstream INSUFFICIENT_SCOPE maps to 502 and flips source to READ_ONLY
                    provider.onDecision = {
                        MiruError
                            .UpstreamAuthError(
                                provider = "silo",
                                message = "Insufficient scope",
                                detail = "Scope admin:requests:write required",
                                reason = UpstreamAuthReason.INSUFFICIENT_SCOPE,
                                httpStatusCode = 403,
                            ).left()
                    }
                    val roRes = client.post("/api/v1/admin/requests/$scopeErrorRequestId/retry") { header("X-Api-Key", adminKey) }
                    roRes.status shouldBe HttpStatusCode.BadGateway
                    val afterRo = client.get("/api/v1/admin/requests?view=all") { header("X-Api-Key", adminKey) }
                    val afterRoList = MiruJson.decodeFromString(MediaRequestListResponse.serializer(), afterRo.bodyAsText())
                    afterRoList.sources.single().accessMode shouldBe "READ_ONLY"
                }

                // Follower mode blocks mutating endpoints with 503
                val followerLeadership =
                    object : LeadershipState {
                        private val flow = MutableStateFlow(false).asStateFlow()
                        override val isLeader: Boolean = false
                        override val state = flow
                    }
                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            serverOptions = HttpServerOptions(leadershipState = followerLeadership),
                            auth = AuthRouteDeps(authService = authService),
                            integrations =
                                IntegrationRouteDeps(
                                    mediaRequestQueryService = queryService,
                                    mediaRequestTriageService = triageService,
                                    mediaRequestSyncService = syncService,
                                    mediaRequestConfigService = configService,
                                ),
                        )
                    }
                    client.post("/api/v1/admin/requests/sync") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.ServiceUnavailable
                    client.post("/api/v1/admin/requests/any-id/approve") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.ServiceUnavailable
                    client
                        .put("/api/v1/admin/requests/config/silo/$serverId") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"syncEnabled":false,"allowTriage":true,"showExternalUrlToViewers":false}""")
                        }.status shouldBe HttpStatusCode.ServiceUnavailable
                }

                // Poster proxy route tests (RBAC, 200 image + immutable headers, 304 ETag, 404 missing, 400 invalid params)
                val posterBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
                val fakePosterProxy =
                    object : RequestPosterProxy {
                        override suspend fun getExternalPoster(
                            posterPath: String,
                            width: Int?,
                            preferredFormat: ImageOutputFormat?,
                        ): Either<MiruError, CachedArtwork> =
                            CachedArtwork(
                                bytes = posterBytes,
                                contentType = "image/png",
                                etag = "\"poster-etag-1\"",
                                cachedAtMs = 1_000L,
                                expiresAtMs = 100_000L,
                            ).right()
                    }
                val posterReqId =
                    mediaRequestRepo
                        .upsertOne(
                            app.hononeko.miru.persistence.model.MediaRequestCacheRecord(
                                id = "req-with-poster",
                                sourceType = "silo",
                                sourceInstanceId = serverId,
                                serverId = serverId,
                                externalRequestId = "777",
                                requestStatus = CanonicalRequestStatus.PENDING,
                                mediaStatus = CanonicalMediaAvailabilityStatus.UNKNOWN,
                                mediaType = CanonicalRequestMediaType.MOVIE,
                                title = "Poster Movie",
                                tmdbId = 1170608L,
                                detail =
                                    app.hononeko.miru.persistence.model.MediaRequestDetailPayload(
                                        posterPath = "/odyssey.jpg",
                                    ),
                                requestedAtMs = 1_000L,
                                syncedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                        .id

                testApplication {
                    application {
                        installSecurityHeaders(buildWebContentSecurityPolicy())
                        install(ContentNegotiation) {
                            json(MiruJson)
                        }
                        installMiruAuth(
                            authService = authService,
                            authConfig = authConfig,
                            enabledFeatures = appConfig.enabledFeatures(),
                        )
                        routing {
                            mediaRequestRoutes(
                                queryService = queryService,
                                triageService = triageService,
                                syncService = syncService,
                                configService = configService,
                                requestPosterProxy = fakePosterProxy,
                            )
                        }
                    }

                    client.get("/api/v1/admin/requests/$posterReqId/poster").status shouldBe HttpStatusCode.Unauthorized
                    client
                        .get("/api/v1/admin/requests/$posterReqId/poster") { header("X-Api-Key", userKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/admin/requests/does-not-exist/poster") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.NotFound
                    client
                        .get("/api/v1/admin/requests/$posterReqId/poster?w=abc") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/admin/requests/$posterReqId/poster?v=bad!ver") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.BadRequest

                    val imgRes =
                        client.get("/api/v1/admin/requests/$posterReqId/poster?w=160&v=abc123") {
                            header("X-Api-Key", adminKey)
                        }
                    imgRes.status shouldBe HttpStatusCode.OK
                    imgRes.headers[HttpHeaders.ETag] shouldBe "\"poster-etag-1\""
                    imgRes.headers[HttpHeaders.CacheControl] shouldBe ARTWORK_CACHE_CONTROL_IMMUTABLE
                    imgRes.headers[HttpHeaders.Vary] shouldBe HttpHeaders.Accept
                    imgRes.bodyAsBytes() shouldBe posterBytes

                    val notModified =
                        client.get("/api/v1/admin/requests/$posterReqId/poster?w=160&v=abc123") {
                            header("X-Api-Key", adminKey)
                            header(HttpHeaders.IfNoneMatch, "\"poster-etag-1\"")
                        }
                    notModified.status shouldBe HttpStatusCode.NotModified
                }

                // Missing requestPosterProxy returns 502 Bad Gateway
                testApplication {
                    application {
                        install(ContentNegotiation) {
                            json(MiruJson)
                        }
                        installMiruAuth(
                            authService = authService,
                            authConfig = authConfig,
                            enabledFeatures = appConfig.enabledFeatures(),
                        )
                        routing {
                            mediaRequestRoutes(
                                queryService = queryService,
                                triageService = triageService,
                                syncService = syncService,
                                configService = configService,
                                requestPosterProxy = null,
                            )
                        }
                    }
                    client
                        .get("/api/v1/admin/requests/$posterReqId/poster") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.BadGateway
                }

                // Feature flags: MEDIA_REQUESTS_ALLOW_TRIAGE=false blocks triage with 409 while GET stays 200;
                // ENABLE_MEDIA_REQUESTS=false blocks all request endpoints with 409 (after auth/RBAC)
                testApplication {
                    application {
                        miruModule(
                            config =
                                appConfig.copy(
                                    requests = MediaRequestsConfig(enabled = true, allowTriage = false),
                                ),
                            auth = AuthRouteDeps(authService = authService),
                            integrations =
                                IntegrationRouteDeps(
                                    mediaRequestQueryService = queryService,
                                    mediaRequestTriageService = triageService,
                                    mediaRequestSyncService = syncService,
                                    mediaRequestConfigService = configService,
                                ),
                        )
                    }
                    client.get("/api/v1/admin/requests/summary") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.OK
                    client.post("/api/v1/admin/requests/$posterReqId/approve") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.Conflict
                    client.post("/api/v1/admin/requests/$posterReqId/decline") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.Conflict
                    client.post("/api/v1/admin/requests/$posterReqId/retry") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.Conflict
                    client.post("/api/v1/admin/requests/$posterReqId/cancel") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.Conflict
                }

                testApplication {
                    application {
                        miruModule(
                            config =
                                appConfig.copy(
                                    notifications = NotificationsConfig(enabled = false),
                                    requests = MediaRequestsConfig(enabled = false, allowTriage = false),
                                    issues = ReportedIssuesConfig(enabled = false),
                                ),
                            auth = AuthRouteDeps(authService = authService),
                            integrations =
                                IntegrationRouteDeps(
                                    mediaRequestQueryService = queryService,
                                    mediaRequestTriageService = triageService,
                                    mediaRequestSyncService = syncService,
                                    mediaRequestConfigService = configService,
                                ),
                        )
                    }
                    // Auth/RBAC still run before feature-flag 409
                    client.get("/api/v1/admin/requests/summary").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/admin/requests/summary") { header("X-Api-Key", userKey) }.status shouldBe
                        HttpStatusCode.Forbidden
                    client.get("/api/v1/admin/requests/summary") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.Conflict
                    client.get("/api/v1/admin/notifications/policy") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.Conflict
                    client.get("/api/v1/auth/me/notifications/preferences") { header("X-Api-Key", userKey) }.status shouldBe
                        HttpStatusCode.Conflict
                    client.get("/api/v1/auth/me/push-subscriptions") { header("X-Api-Key", userKey) }.status shouldBe
                        HttpStatusCode.Conflict
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
