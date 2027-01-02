package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.service.PersonalRequestFunnelResult
import app.hononeko.miru.analytics.service.RequestFunnelRequestersResult
import app.hononeko.miru.analytics.service.RequestFunnelResult
import app.hononeko.miru.analytics.service.RequestFunnelService
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalUnconfiguredSource
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.IntegrationsConfig
import app.hononeko.miru.config.SeerrIntegrationConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.buildThumbUrl
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalIntegrationTestResult
import app.hononeko.miru.integration.ExternalMediaRequestPage
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.MediaRequestClientPort
import app.hononeko.miru.integration.SeerrWebhookAgentSettings
import app.hononeko.miru.integration.SeerrWebhookSettingsPort
import app.hononeko.miru.integration.SeerrWebhookTestResult
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedExternalIntegrationRepository
import app.hononeko.miru.persistence.exposed.ExposedInboundWebhookRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaRequestRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import app.hononeko.miru.requests.CanonicalRequestStatus
import app.hononeko.miru.service.ExternalIntegrationService
import app.hononeko.miru.service.GenericInboundWebhookClassifier
import app.hononeko.miru.service.InboundWebhookService
import app.hononeko.miru.service.SeerrInboundWebhookClassifier
import app.hononeko.miru.service.SeerrInboundWebhookService
import app.hononeko.miru.analytics.service.LibraryQueryService
import app.hononeko.miru.access.MediaSectionAccessChecker
import app.hononeko.miru.service.SeerrIntegrationService
import app.hononeko.miru.service.ZombieRequestService
import app.hononeko.miru.webhook.inbound.InboundTriggerSink
import app.hononeko.miru.webhook.inbound.TriggerSubmissionResult
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.file.Files
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.IntegrationRouteDeps
import app.hononeko.miru.runtime.MediaRouteDeps

private const val ROUTE_TEST_SESSION_SECRET = "seerr-routes-test-session-secret-32-chars!!"
private const val ROUTE_TEST_ENCRYPTION_KEY = "seerr-routes-test-encryption-key-32-chars!!"

private class RouteTestClient(
    var handler: suspend (String, String) -> Either<MiruError, ExternalIntegrationTestResult> = { _, _ ->
        ExternalIntegrationTestResult(ok = true, version = "2.4.0", message = "Connected to Seerr v2.4.0").right()
    },
) : MediaRequestClientPort {
    var lastBaseUrl: String? = null
    var lastApiKey: String? = null

    override suspend fun testConnection(
        baseUrl: String,
        apiKey: String,
    ): Either<MiruError, ExternalIntegrationTestResult> {
        lastBaseUrl = baseUrl
        lastApiKey = apiKey
        return handler(baseUrl, apiKey)
    }

    override suspend fun fetchRequestsPage(
        baseUrl: String,
        apiKey: String,
        take: Int,
        skip: Int,
    ): Either<MiruError, ExternalMediaRequestPage> = ExternalMediaRequestPage(1, 1, 0, emptyList()).right()
}

private class RouteTestSeerrWebhookPort(
    var remote: SeerrWebhookAgentSettings = SeerrWebhookAgentSettings(enabled = false),
) : SeerrWebhookSettingsPort {
    override suspend fun getWebhookSettings(
        baseUrl: String,
        apiKey: String,
    ): Either<MiruError, SeerrWebhookAgentSettings> = remote.right()

    override suspend fun updateWebhookSettings(
        baseUrl: String,
        apiKey: String,
        settings: SeerrWebhookAgentSettings,
    ): Either<MiruError, SeerrWebhookAgentSettings> {
        remote = settings
        return settings.right()
    }

    override suspend fun testWebhookSettings(
        baseUrl: String,
        apiKey: String,
        settings: SeerrWebhookAgentSettings,
    ): Either<MiruError, SeerrWebhookTestResult> = SeerrWebhookTestResult(ok = true, message = "Delivered").right()
}

private val FOLLOWER_LEADERSHIP =
    object : LeadershipState {
        private val flow = MutableStateFlow(false).asStateFlow()
        override val isLeader: Boolean = false
        override val state: StateFlow<Boolean> = flow
    }

class ExternalIntegrationRoutesTest :
    FunSpec({
        fun createStubRequestSourceRegistry(
            externalIntegrationRepo: ExposedExternalIntegrationRepository,
        ): CanonicalRequestSourceRegistry =
            object : CanonicalRequestSourceRegistry {
                override suspend fun availability(): Either<MiruError, CanonicalSourceAvailability> {
                    val seerr = externalIntegrationRepo.findByType(IntegrationType.SEERR).getOrNull()
                    return if (seerr == null) {
                        CanonicalSourceAvailability(
                            configuredSourceCount = 0,
                            enabledSourceCount = 0,
                            unconfiguredEnabledIntegrations = listOf(CanonicalUnconfiguredSource("seerr", "Seerr")),
                        ).right()
                    } else {
                        CanonicalSourceAvailability(
                            configuredSourceCount = 1,
                            enabledSourceCount = if (seerr.enabled) 1 else 0,
                        ).right()
                    }
                }

                override suspend fun listSources(): Either<MiruError, List<CanonicalRequestProvider>> {
                    val seerr = externalIntegrationRepo.findByType(IntegrationType.SEERR).getOrNull()
                        ?: return emptyList<CanonicalRequestProvider>().right()
                    val settings = app.hononeko.miru.integration.SeerrConfigJson.parse(seerr.configJson)
                    val provider =
                        mockk<CanonicalRequestProvider>(relaxed = true) {
                            every { isEnabled } returns (seerr.enabled && settings.requestsEnabled)
                            every { source } returns
                                app.hononeko.miru.canonical.CanonicalSourceRef(
                                    providerType = IntegrationType.SEERR.wireValue,
                                    instanceId = "int-1",
                                    displayName = IntegrationType.SEERR.displayName,
                                    externalBaseUrl = settings.externalUrl,
                                )
                            every { buildDeepLinkUrl(any(), any(), any(), any()) } answers {
                                val mt =
                                    if (secondArg<CanonicalRequestMediaType>() == CanonicalRequestMediaType.TV) {
                                        app.hononeko.miru.integration.ExternalMediaType.TV
                                    } else {
                                        app.hononeko.miru.integration.ExternalMediaType.MOVIE
                                    }
                                app.hononeko.miru.integration.SeerrDeepLinkUrl.buildTitleUrl(
                                    externalUrl = settings.externalUrl,
                                    mediaType = mt,
                                    tmdbId = thirdArg(),
                                )
                            }
                        }
                    return listOf(provider).right()
                }

                override suspend fun findSource(
                    providerType: String,
                    instanceId: String,
                ): Either<MiruError, CanonicalRequestProvider?> = null.right()
            }

        fun createTestAuthService(
            handle: app.hononeko.miru.persistence.DatabaseHandle,
            authConfig: AuthConfig,
        ): AuthService =
            AuthService(
                accountRepository = ExposedAuthAccountRepository(handle),
                sessionRepository = ExposedAuthSessionRepository(handle),
                apiKeyRepository = ExposedApiKeyRepository(handle),
                userRepository = ExposedUserRepository(handle),
                passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                authConfig = authConfig,
                preferencesRepository = ExposedUserPreferencesRepository(handle),
            )

        fun createTestSectionAccessChecker(
            libraryRepo: ExposedLibraryRepository,
            userRepo: ExposedUserRepository,
        ): MediaSectionAccessChecker =
            MediaSectionAccessChecker(
                libraryRepository = libraryRepo,
                adapterResolver =
                    ServerAdapterResolver.single(
                        mockk<MediaServerAdapter>(relaxed = true).also {
                            every { it.capabilities } returns MediaServerCapabilities(supportsLibraryAccess = true)
                        },
                        "srv-f1",
                    ),
                userRepository = userRepo,
            )

        fun newAppEnv(
            seerrEnabled: Boolean,
            client: RouteTestClient = RouteTestClient(),
            webhookPort: RouteTestSeerrWebhookPort = RouteTestSeerrWebhookPort(),
            maxProbesPerWindow: Int = 30,
        ): TestEnv {
            val dir = Files.createTempDirectory("miru-seerr-routes-test-")
            val dbPath = dir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val authConfig =
                AuthConfig(
                    mode = AuthMode.LOCAL,
                    sessionSecret = ROUTE_TEST_SESSION_SECRET,
                    allowLocalLogin = true,
                )
            val authService = createTestAuthService(handle, authConfig)
            val appConfig =
                AppConfig(
                    server = ServerConfig(host = "127.0.0.1", port = 8080),
                    database = DatabaseConfig.Sqlite(dbPath),
                    session = SessionConfig(),
                    auth = authConfig,
                    security = SecurityConfig(encryptionKey = ROUTE_TEST_ENCRYPTION_KEY),
                    integrations = IntegrationsConfig(seerr = SeerrIntegrationConfig(enabled = seerrEnabled)),
                )
            val mediaRequestRepo = ExposedMediaRequestRepository(handle)
            val externalIntegrationRepo = ExposedExternalIntegrationRepository(handle)
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val accountRepo = ExposedAuthAccountRepository(handle)
            val libraryRepo = ExposedLibraryRepository(handle)
            val externalService =
                ExternalIntegrationService(
                    repository = externalIntegrationRepo,
                    encryptionKey = ROUTE_TEST_ENCRYPTION_KEY,
                    validateSsrfDns = false,
                )
            val sourceRegistry = createStubRequestSourceRegistry(externalIntegrationRepo)
            val inboundWebhookRepo = ExposedInboundWebhookRepository(handle)
            val inboundWebhookService =
                InboundWebhookService(
                    repository = inboundWebhookRepo,
                    triggerSink = InboundTriggerSink { TriggerSubmissionResult.ACCEPTED },
                    encryptionKey = null,
                    classifiers = listOf(GenericInboundWebhookClassifier(), SeerrInboundWebhookClassifier()),
                )
            val seerrInboundWebhookService =
                if (seerrEnabled) {
                    SeerrInboundWebhookService(
                        externalIntegrationService = externalService,
                        seerrWebhookClient = webhookPort,
                        inboundWebhookService = inboundWebhookService,
                    )
                } else {
                    null
                }
            val seerrService =
                if (seerrEnabled) {
                    SeerrIntegrationService(
                        externalIntegrationService = externalService,
                        mediaRequestRepository = mediaRequestRepo,
                        mediaRequestClient = client,
                        encryptionKey = ROUTE_TEST_ENCRYPTION_KEY,
                        inboundWebhookRepository = inboundWebhookRepo,
                        onBeforeDelete = { seerrInboundWebhookService?.cleanupForSeerrRemovalLocked() },
                        withDeleteLock = { block -> seerrInboundWebhookService?.withExclusiveLock { block() } ?: block() },
                        onAfterFirstSave = { newId -> seerrInboundWebhookService?.migrateEnvManagedWebhooks(newId) },
                    )
                } else {
                    null
                }
            val statsCache = StatsResultCache()
            val zombieService =
                if (seerrEnabled) {
                    ZombieRequestService(mediaRequestRepo, sourceRegistry, serverRepo, userRepo, accountRepo)
                } else {
                    null
                }
            val sectionAccessChecker = createTestSectionAccessChecker(libraryRepo, userRepo)
            val requestFunnelService =
                if (seerrEnabled) {
                    RequestFunnelService(
                        mediaRequestRepository = mediaRequestRepo,
                        canonicalRequestSourceRegistry = sourceRegistry,
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                        authAccountRepository = accountRepo,
                        statsCache = statsCache,
                        sectionAccessCheckerProvider = { sectionAccessChecker },
                    )
                } else {
                    null
                }
            return TestEnv(
                dir = dir,
                handle = handle,
                appConfig = appConfig,
                authService = authService,
                accountRepo = accountRepo,
                mediaRequestRepo = mediaRequestRepo,
                serverRepo = serverRepo,
                userRepo = userRepo,
                libraryRepo = libraryRepo,
                libraryQueryService = LibraryQueryService(libraryRepository = libraryRepo, mediaServerRepository = serverRepo),
                seerrService = seerrService,
                seerrInboundWebhookService = seerrInboundWebhookService,
                zombieService = zombieService,
                requestFunnelService = requestFunnelService,
                statsCache = statsCache,
                probeRateLimiter = AdminProbeRateLimiter(maxRequestsPerWindow = maxProbesPerWindow, windowMs = 60_000L),
                client = client,
                webhookPort = webhookPort,
            )
        }

        test("when ENABLE_SEERR_INTEGRATION=false, enforces 401/403 before returning 409 Conflict") {
            newAppEnv(seerrEnabled = false).use { env ->
                val adminLogin = env.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val viewer = env.authService.createAccount("viewer", "Viewer-strong-password-1", role = MiruRole.USER).shouldBeRight()
                val adminKey =
                    env.authService
                        .createApiKey(adminLogin.principal.accountId, "admin-k", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey
                val userKey = env.authService.createApiKey(viewer.account.id, "user-k", role = MiruRole.USER).shouldBeRight().rawKey

                testApplication {
                    application {
                        miruModule(
                            config = env.appConfig,
                            auth = AuthRouteDeps(authService = env.authService),
                            media = MediaRouteDeps(libraryQueryService = env.libraryQueryService),
                            integrations =
                                IntegrationRouteDeps(
                                seerrIntegrationService = env.seerrService,
                                zombieRequestService = env.zombieService,
                                requestFunnelService = env.requestFunnelService,
                                ),
                        )
                    }

                    // 401 unauthenticated
                    client.get("/api/v1/admin/integrations/seerr").status shouldBe HttpStatusCode.Unauthorized
                    // 403 non-admin
                    client
                        .get("/api/v1/admin/integrations/seerr") { header("X-Api-Key", userKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    // 409 Conflict for admin across GET/PUT/DELETE/POST test
                    client
                        .get("/api/v1/admin/integrations/seerr") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldContain "disabled"
                    client
                        .put("/api/v1/admin/integrations/seerr") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"http://seerr.local:5055","apiKey":"k"}""")
                        }.shouldBeProblem(HttpStatusCode.Conflict)
                    client
                        .delete("/api/v1/admin/integrations/seerr") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.Conflict)
                    client
                        .post("/api/v1/admin/integrations/seerr/test") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.Conflict)
                    // Zombie requests route enforces 401 -> 403 -> 409 Conflict even with libraryRoutes mounted
                    client.get("/api/v1/libraries/zombie-requests").status shouldBe HttpStatusCode.Unauthorized
                    client
                        .get("/api/v1/libraries/zombie-requests") { header("X-Api-Key", userKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/libraries/zombie-requests") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldContain "disabled"
                    // Request funnel routes enforce 401 -> 403 -> 409 Conflict when disabled
                    for (path in listOf("/api/v1/stats/request-funnel", "/api/v1/stats/request-funnel/requesters")) {
                        client.get(path).status shouldBe HttpStatusCode.Unauthorized
                        client.get(path) { header("X-Api-Key", userKey) }.status shouldBe HttpStatusCode.Forbidden
                        client
                            .get(path) { header("X-Api-Key", adminKey) }
                            .shouldBeProblem(HttpStatusCode.Conflict)
                            .detail shouldContain "disabled"
                    }
                    // Personal request funnel route enforces 401 -> 409 Conflict for both USER and ADMIN when disabled
                    client.get("/api/v1/stats/request-funnel/me").status shouldBe HttpStatusCode.Unauthorized
                    client
                        .get("/api/v1/stats/request-funnel/me") { header("X-Api-Key", userKey) }
                        .shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldContain "disabled"
                    client
                        .get("/api/v1/stats/request-funnel/me") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldContain "disabled"
                }
            }
        }

        test("when ENABLE_SEERR_INTEGRATION=true, supports CRUD, secret preservation, connection test, rate limiting, and cache clearing") {
            val stubClient = RouteTestClient()
            newAppEnv(seerrEnabled = true, client = stubClient, maxProbesPerWindow = 2).use { env ->
                val adminLogin = env.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val adminKey =
                    env.authService
                        .createApiKey(adminLogin.principal.accountId, "admin-k", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey

                env.mediaRequestRepo
                    .upsertBatch(
                        listOf(
                            MediaRequestCacheRecord(
                                id = "seerr-int-1-1",
                                sourceType = "seerr",
                                sourceInstanceId = "int-1",
                                externalRequestId = "1",
                                requestStatus = CanonicalRequestStatus.APPROVED,
                                mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                                is4k = false,
                                mediaType = CanonicalRequestMediaType.MOVIE,
                                requestedAtMs = 1_000L,
                                syncedAtMs = 2_000L,
                            ),
                        ),
                    ).shouldBeRight()

                testApplication {
                    application {
                        miruModule(
                            config = env.appConfig,
                            auth = AuthRouteDeps(authService = env.authService),
                            integrations =
                                IntegrationRouteDeps(
                                seerrIntegrationService = env.seerrService,
                                integrationProbeRateLimiter = env.probeRateLimiter,
                                ),
                        )
                    }

                    // Initial GET returns unconfigured with Cache-Control: no-store
                    val initialRes = client.get("/api/v1/admin/integrations/seerr") { header("X-Api-Key", adminKey) }
                    initialRes.status shouldBe HttpStatusCode.OK
                    initialRes.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    val initialDto = MiruJson.decodeFromString<SeerrConfigResponse>(initialRes.bodyAsText())
                    initialDto.configured shouldBe false
                    initialDto.hasApiKey shouldBe false
                    initialDto.encryptionKeyConfigured shouldBe true
                    initialDto.cachedRequestCount shouldBe 1L

                    // PUT creates config and never echoes API key
                    val saveRes =
                        client.put("/api/v1/admin/integrations/seerr") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"http://seerr.local:5055/","apiKey":"super-secret-seerr-key","enabled":true}""")
                        }
                    saveRes.status shouldBe HttpStatusCode.OK
                    val saveBody = saveRes.bodyAsText()
                    saveBody shouldNotContain "super-secret-seerr-key"
                    val savedDto = MiruJson.decodeFromString<SeerrConfigResponse>(saveBody)
                    savedDto.configured shouldBe true
                    savedDto.baseUrl shouldBe "http://seerr.local:5055"
                    savedDto.enabled shouldBe true
                    savedDto.hasApiKey shouldBe true

                    // PUT omitting apiKey preserves existing key
                    val updateRes =
                        client.put("/api/v1/admin/integrations/seerr") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"https://requests.example.com","enabled":false}""")
                        }
                    updateRes.status shouldBe HttpStatusCode.OK
                    val updatedDto = MiruJson.decodeFromString<SeerrConfigResponse>(updateRes.bodyAsText())
                    updatedDto.baseUrl shouldBe "https://requests.example.com"
                    updatedDto.enabled shouldBe false
                    updatedDto.hasApiKey shouldBe true

                    // POST /test with empty body uses stored credentials (probe 1 of 2)
                    val testRes =
                        client.post("/api/v1/admin/integrations/seerr/test") {
                            header("X-Api-Key", adminKey)
                        }
                    testRes.status shouldBe HttpStatusCode.OK
                    val testDto = MiruJson.decodeFromString<ExternalIntegrationTestResponse>(testRes.bodyAsText())
                    testDto.ok shouldBe true
                    testDto.version shouldBe "2.4.0"
                    stubClient.lastBaseUrl shouldBe "https://requests.example.com"
                    stubClient.lastApiKey shouldBe "super-secret-seerr-key"

                    // POST /test with draft override + upstream 401 -> 502 Bad Gateway (probe 2 of 2)
                    stubClient.handler = { _, _ -> MiruError.UpstreamAuthError("seerr", "Rejected key").left() }
                    client
                        .post("/api/v1/admin/integrations/seerr/test") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"http://draft.local:5055","apiKey":"draft-key"}""")
                        }.shouldBeProblem(HttpStatusCode.BadGateway)
                    stubClient.lastBaseUrl shouldBe "http://draft.local:5055"
                    stubClient.lastApiKey shouldBe "draft-key"

                    // Probe 3 hits AdminProbeRateLimiter -> 429 with Retry-After
                    val limited =
                        client.post("/api/v1/admin/integrations/seerr/test") {
                            header("X-Api-Key", adminKey)
                        }
                    limited.status shouldBe HttpStatusCode.TooManyRequests
                    limited.headers[HttpHeaders.RetryAfter].shouldNotBeNull()

                    // Invalid clearCache query parameter -> 400
                    client
                        .delete("/api/v1/admin/integrations/seerr?clearCache=maybe") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.BadRequest)

                    // DELETE default clears both config and cached requests
                    client
                        .delete("/api/v1/admin/integrations/seerr") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.NoContent
                    env.mediaRequestRepo.countBySourceType("seerr").shouldBeRight() shouldBe 0L
                }
            }
        }

        test("standby follower allows GET but blocks PUT, DELETE, and POST /test with 503") {
            newAppEnv(seerrEnabled = true).use { env ->
                val adminLogin = env.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val adminKey =
                    env.authService
                        .createApiKey(adminLogin.principal.accountId, "admin-k", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey

                testApplication {
                    application {
                        miruModule(
                            config = env.appConfig,
                            serverOptions = HttpServerOptions(leadershipState = FOLLOWER_LEADERSHIP),
                            auth = AuthRouteDeps(authService = env.authService),
                            integrations = IntegrationRouteDeps(seerrIntegrationService = env.seerrService),
                        )
                    }

                    client
                        .get("/api/v1/admin/integrations/seerr") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.OK

                    client
                        .put("/api/v1/admin/integrations/seerr") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"http://seerr.local:5055","apiKey":"k"}""")
                        }.shouldBeProblem(HttpStatusCode.ServiceUnavailable)

                    client
                        .delete("/api/v1/admin/integrations/seerr") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.ServiceUnavailable)

                    client
                        .post("/api/v1/admin/integrations/seerr/test") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.ServiceUnavailable)
                }
            }
        }

        test("GET /api/v1/libraries/zombie-requests returns unconfigured status, populated items, filters, and 400 validation errors") {
            newAppEnv(seerrEnabled = true).use { env ->
                val adminLogin = env.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val adminKey =
                    env.authService
                        .createApiKey(adminLogin.principal.accountId, "admin-k", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey
                val nowMs = System.currentTimeMillis()
                val dayMs = 86_400_000L

                testApplication {
                    application {
                        miruModule(
                            config = env.appConfig,
                            auth = AuthRouteDeps(authService = env.authService),
                            media = MediaRouteDeps(libraryQueryService = env.libraryQueryService),
                            integrations =
                                IntegrationRouteDeps(
                                seerrIntegrationService = env.seerrService,
                                zombieRequestService = env.zombieService,
                                requestFunnelService = env.requestFunnelService,
                                ),
                        )
                    }

                    // Before Seerr is configured -> 200 OK with seerrConfigured=false and Cache-Control: no-store
                    val unconfRes = client.get("/api/v1/libraries/zombie-requests") { header("X-Api-Key", adminKey) }
                    unconfRes.status shouldBe HttpStatusCode.OK
                    unconfRes.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    val unconf = MiruJson.decodeFromString<ZombieRequestsResponse>(unconfRes.bodyAsText())
                    unconf.seerrConfigured shouldBe false
                    unconf.totalZombieCount shouldBe 0

                    // Configure Seerr and seed server + movie + request available 90d ago
                    client
                        .put("/api/v1/admin/integrations/seerr") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"https://requests.example.com","apiKey":"secret-key","enabled":true}""")
                        }.status shouldBe HttpStatusCode.OK

                    env.serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "srv-z-1",
                                slug = "home-plex",
                                name = "Home Plex",
                                serverType = "PLEX",
                                machineId = "mach-z-1",
                                baseUrl = "http://plex.local:32400",
                                createdAtMs = nowMs,
                                updatedAtMs = nowMs,
                            ),
                        ).shouldBeRight()
                    env.userRepo
                        .upsert(
                            UserRecord(
                                id = "u-req-1",
                                serverId = "srv-z-1",
                                externalUserId = "ext-1",
                                username = "alice",
                                displayName = "Alice",
                                createdAtMs = nowMs,
                                updatedAtMs = nowMs,
                            ),
                        ).shouldBeRight()
                    env.libraryRepo
                        .upsertSection(LibrarySectionRecord("srv-z-1", "1", "Movies", "movie", updatedAtMs = nowMs))
                        .shouldBeRight()
                    env.libraryRepo
                        .upsertMediaItems(
                            listOf(
                                MediaItemCacheRecord(
                                    serverId = "srv-z-1",
                                    ratingKey = "rk-dune",
                                    sectionKey = "1",
                                    mediaType = "movie",
                                    title = "Dune",
                                    year = 2021,
                                    thumbPath = "/library/metadata/rk-dune/thumb",
                                    tech = MediaItemTechRecord(fileSizeBytes = 25_000_000_000L, videoResolution = "4k"),
                                    providerGuid = "tmdb://438631",
                                    addedAtMs = nowMs - 95 * dayMs,
                                    updatedAtMs = nowMs,
                                ),
                            ),
                        ).shouldBeRight()
                    val entityId =
                        env.libraryRepo
                            .resolveMediaEntityIdsByExternalGuids("movie", listOf("tmdb://438631"))
                            .shouldBeRight()["tmdb://438631"]
                            .shouldNotBeNull()
                    env.mediaRequestRepo
                        .upsertBatch(
                            listOf(
                                MediaRequestCacheRecord(
                                    id = "seerr-int-1-55",
                                    sourceType = "seerr",
                                    sourceInstanceId = "int-1",
                                    externalRequestId = "55",
                                    requestStatus = CanonicalRequestStatus.APPROVED,
                                    mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                                    is4k = true,
                                    mediaType = CanonicalRequestMediaType.MOVIE,
                                    tmdbId = 438631L,
                                    mediaEntityId = entityId,
                                    miruUserId = "u-req-1",
                                    requesterDisplayName = "Alice",
                                    requestedAtMs = nowMs - 95 * dayMs,
                                    availableAtMs = nowMs - 90 * dayMs,
                                    syncedAtMs = nowMs,
                                ),
                            ),
                        ).shouldBeRight()

                    val okRes =
                        client.get("/api/v1/libraries/zombie-requests?serverId=home-plex&unwatchedDays=60&scope=anyone&sort=size_desc") {
                            header("X-Api-Key", adminKey)
                        }
                    okRes.status shouldBe HttpStatusCode.OK
                    val okDto = MiruJson.decodeFromString<ZombieRequestsResponse>(okRes.bodyAsText())
                    okDto.seerrConfigured shouldBe true
                    okDto.seerrEnabled shouldBe true
                    okDto.cachedRequestCount shouldBe 1L
                    okDto.totalZombieCount shouldBe 1
                    okDto.totalReclaimableBytes shouldBe 25_000_000_000L
                    okDto.items.size shouldBe 1
                    okDto.items[0].title shouldBe "Dune"
                    okDto.items[0].requesterDisplayName shouldBe "Alice"
                    okDto.items[0].serverName shouldBe "Home Plex"
                    okDto.items[0].thumbUrl shouldBe "/api/v1/media/rk-dune/thumb?serverId=srv-z-1"

                    // Invalid query parameters -> 400 Bad Request
                    client
                        .get("/api/v1/libraries/zombie-requests?unwatchedDays=abc") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.BadRequest)
                    client
                        .get("/api/v1/libraries/zombie-requests?scope=bogus") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.BadRequest)
                }
            }
        }

        test("GET /api/v1/stats/request-funnel and /requesters return unconfigured state, cached populated analytics, and 400 errors") {
            newAppEnv(seerrEnabled = true).use { env ->
                val adminLogin = env.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val adminKey =
                    env.authService
                        .createApiKey(adminLogin.principal.accountId, "admin-k", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey
                val nowMs = System.currentTimeMillis()
                val dayMs = 86_400_000L

                testApplication {
                    application {
                        miruModule(
                            config = env.appConfig,
                            auth = AuthRouteDeps(authService = env.authService),
                            media = MediaRouteDeps(libraryQueryService = env.libraryQueryService),
                            integrations =
                                IntegrationRouteDeps(
                                seerrIntegrationService = env.seerrService,
                                zombieRequestService = env.zombieService,
                                requestFunnelService = env.requestFunnelService,
                                ),
                        )
                    }

                    // Before Seerr is configured -> 200 OK with seerrConfigured=false
                    val unconfRes = client.get("/api/v1/stats/request-funnel") { header("X-Api-Key", adminKey) }
                    unconfRes.status shouldBe HttpStatusCode.OK
                    unconfRes.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    MiruJson.decodeFromString<RequestFunnelResult>(unconfRes.bodyAsText()).seerrConfigured shouldBe false

                    // Configure Seerr and invalidate cache (mirrors production wiring), then seed data
                    client
                        .put("/api/v1/admin/integrations/seerr") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"https://requests.example.com","apiKey":"secret-key","enabled":true}""")
                        }.status shouldBe HttpStatusCode.OK
                    env.statsCache.invalidateAll()

                    env.serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "srv-f-1",
                                slug = "home-plex",
                                name = "Home Plex",
                                serverType = "PLEX",
                                machineId = "mach-f-1",
                                baseUrl = "http://plex.local:32400",
                                createdAtMs = nowMs,
                                updatedAtMs = nowMs,
                            ),
                        ).shouldBeRight()
                    env.userRepo
                        .upsert(
                            UserRecord(
                                id = "u-f-1",
                                serverId = "srv-f-1",
                                externalUserId = "ext-f-1",
                                username = "alice",
                                displayName = "Alice",
                                createdAtMs = nowMs,
                                updatedAtMs = nowMs,
                            ),
                        ).shouldBeRight()
                    env.libraryRepo
                        .upsertSection(
                            LibrarySectionRecord(
                                serverId = "srv-f-1",
                                sectionKey = "1",
                                title = "Movies",
                                sectionType = "movie",
                                itemCount = 1,
                                updatedAtMs = nowMs,
                            ),
                        ).shouldBeRight()
                    env.libraryRepo
                        .upsertMediaItems(
                            listOf(
                                MediaItemCacheRecord(
                                    serverId = "srv-f-1",
                                    sectionKey = "1",
                                    ratingKey = "rk-arrival",
                                    mediaType = "movie",
                                    title = "Arrival",
                                    year = 2016,
                                    tech = MediaItemTechRecord(fileSizeBytes = 18_000_000_000L, videoResolution = "1080"),
                                    providerGuid = "tmdb://329865",
                                    addedAtMs = nowMs - 20 * dayMs,
                                    updatedAtMs = nowMs,
                                ),
                            ),
                        ).shouldBeRight()
                    val entityId =
                        env.libraryRepo
                            .resolveMediaEntityIdsByExternalGuids("movie", listOf("tmdb://329865"))
                            .shouldBeRight()["tmdb://329865"]
                            .shouldNotBeNull()
                    env.mediaRequestRepo
                        .upsertBatch(
                            listOf(
                                MediaRequestCacheRecord(
                                    id = "seerr-int-1-88",
                                    sourceType = "seerr",
                                    sourceInstanceId = "int-1",
                                    externalRequestId = "88",
                                    requestStatus = CanonicalRequestStatus.APPROVED,
                                    mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                                    is4k = false,
                                    mediaType = CanonicalRequestMediaType.MOVIE,
                                    tmdbId = 329865L,
                                    mediaEntityId = entityId,
                                    miruUserId = "u-f-1",
                                    requesterDisplayName = "Alice",
                                    requestedAtMs = nowMs - 21 * dayMs,
                                    availableAtMs = nowMs - 20 * dayMs,
                                    syncedAtMs = nowMs,
                                ),
                            ),
                        ).shouldBeRight()

                    val funnelRes =
                        client.get("/api/v1/stats/request-funnel?range=90d&serverId=home-plex&mediaType=movie") {
                            header("X-Api-Key", adminKey)
                        }
                    funnelRes.status shouldBe HttpStatusCode.OK
                    funnelRes.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    val funnel = MiruJson.decodeFromString<RequestFunnelResult>(funnelRes.bodyAsText())
                    funnel.seerrConfigured shouldBe true
                    funnel.stages.requestedCount shouldBe 1
                    funnel.stages.availableCount shouldBe 1
                    funnel.totalRequestedBytes shouldBe 18_000_000_000L

                    val reqRes =
                        client.get(
                            "/api/v1/stats/request-funnel/requesters?range=90d&serverId=home-plex&sort=size_desc&limit=10&offset=0",
                        ) {
                            header("X-Api-Key", adminKey)
                        }
                    reqRes.status shouldBe HttpStatusCode.OK
                    reqRes.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    val reqs = MiruJson.decodeFromString<RequestFunnelRequestersResult>(reqRes.bodyAsText())
                    reqs.totalRequesters shouldBe 1
                    reqs.requesters[0].displayName shouldBe "Alice"
                    reqs.requesters[0].unwatchedCount shouldBe 1
                    reqs.requesters[0].totalRequestedBytes shouldBe 18_000_000_000L

                    // Invalid query parameters -> 400 Bad Request
                    client
                        .get("/api/v1/stats/request-funnel?range=7d") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.BadRequest)
                    client
                        .get("/api/v1/stats/request-funnel/requesters?limit=abc") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.BadRequest)
                    client
                        .get("/api/v1/stats/request-funnel/requesters?sort=nope") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.BadRequest)
                }
            }
        }

        test("PUT Seerr externalUrl & showExternalUrlToViewers persists without re-entering API key and powers zombie request deep-links") {
            newAppEnv(seerrEnabled = true).use { env ->
                val adminLogin = env.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val adminKey =
                    env.authService
                        .createApiKey(adminLogin.principal.accountId, "admin-k", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey

                val nowMs = System.currentTimeMillis()
                val dayMs = 86_400_000L
                env.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-dl-1",
                            name = "Home Plex",
                            slug = "home-plex",
                            serverType = "plex",
                            machineId = "mach-dl-1",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    ).shouldBeRight()
                env.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-dl-1",
                            sectionKey = "1",
                            title = "Movies",
                            sectionType = "movie",
                            itemCount = 1,
                            updatedAtMs = nowMs,
                        ),
                    ).shouldBeRight()
                env.libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-dl-1",
                                sectionKey = "1",
                                ratingKey = "rk-dune-dl",
                                mediaType = "movie",
                                title = "Dune: Part Two",
                                year = 2024,
                                tech = MediaItemTechRecord(fileSizeBytes = 30_000_000_000L, videoResolution = "4k"),
                                providerGuid = "tmdb://693134",
                                addedAtMs = nowMs - 90 * dayMs,
                                updatedAtMs = nowMs,
                            ),
                        ),
                    ).shouldBeRight()
                val entityId =
                    env.libraryRepo
                        .resolveMediaEntityIdsByExternalGuids("movie", listOf("tmdb://693134"))
                        .shouldBeRight()["tmdb://693134"]
                        .shouldNotBeNull()
                env.mediaRequestRepo
                    .upsertBatch(
                        listOf(
                            MediaRequestCacheRecord(
                                id = "seerr-int-1-901",
                                sourceType = "seerr",
                                sourceInstanceId = "int-1",
                                externalRequestId = "901",
                                requestStatus = CanonicalRequestStatus.APPROVED,
                                mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                                is4k = true,
                                mediaType = CanonicalRequestMediaType.MOVIE,
                                tmdbId = 693134L,
                                mediaEntityId = entityId,
                                requesterDisplayName = "Alice",
                                requestedAtMs = nowMs - 95 * dayMs,
                                availableAtMs = nowMs - 90 * dayMs,
                                syncedAtMs = nowMs,
                            ),
                        ),
                    ).shouldBeRight()

                testApplication {
                    application {
                        miruModule(
                            config = env.appConfig,
                            auth = AuthRouteDeps(authService = env.authService),
                            integrations =
                                IntegrationRouteDeps(
                                seerrIntegrationService = env.seerrService,
                                zombieRequestService = env.zombieService,
                                integrationProbeRateLimiter = env.probeRateLimiter,
                                ),
                        )
                    }

                    // Save initial Seerr config without externalUrl -> zombie seerrUrl must be null (no fallback to baseUrl)
                    val initialSave =
                        client.put("/api/v1/admin/integrations/seerr") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"http://seerr-internal:5055","apiKey":"secret-key-dl","enabled":true}""")
                        }
                    initialSave.status shouldBe HttpStatusCode.OK
                    val initialDto = MiruJson.decodeFromString<SeerrConfigResponse>(initialSave.bodyAsText())
                    initialDto.externalUrl shouldBe null
                    initialDto.showExternalUrlToViewers shouldBe false

                    val noLinkZombies =
                        MiruJson.decodeFromString<ZombieRequestsResponse>(
                            client.get("/api/v1/libraries/zombie-requests") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    noLinkZombies.items.size shouldBe 1
                    noLinkZombies.items[0].tmdbId shouldBe 693134L
                    noLinkZombies.items[0].seerrUrl shouldBe null

                    // Invalid externalUrl -> 400 Bad Request with fieldErrors.externalUrl
                    val badExt =
                        client.put("/api/v1/admin/integrations/seerr") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                """{"baseUrl":"http://seerr-internal:5055","enabled":true,""" +
                                    """"externalUrl":"https://user:pass@seerr.example.com","showExternalUrlToViewers":true}""",
                            )
                        }
                    badExt.status shouldBe HttpStatusCode.BadRequest
                    badExt.bodyAsText() shouldContain "externalUrl"

                    // Set explicit externalUrl + showExternalUrlToViewers=true without re-entering apiKey
                    val withExtRes =
                        client.put("/api/v1/admin/integrations/seerr") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                """{"baseUrl":"http://seerr-internal:5055","enabled":true,""" +
                                    """"externalUrl":"https://requests.example.com/","showExternalUrlToViewers":true}""",
                            )
                        }
                    withExtRes.status shouldBe HttpStatusCode.OK
                    val withExtDto = MiruJson.decodeFromString<SeerrConfigResponse>(withExtRes.bodyAsText())
                    withExtDto.externalUrl shouldBe "https://requests.example.com"
                    withExtDto.showExternalUrlToViewers shouldBe true
                    withExtDto.hasApiKey shouldBe true

                    val linkedZombies =
                        MiruJson.decodeFromString<ZombieRequestsResponse>(
                            client.get("/api/v1/libraries/zombie-requests") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    linkedZombies.items[0].seerrUrl shouldBe "https://requests.example.com/movie/693134"

                    // Clearing externalUrl resets showExternalUrlToViewers=false and removes zombie seerrUrl
                    val clearedRes =
                        client.put("/api/v1/admin/integrations/seerr") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                """{"baseUrl":"http://seerr-internal:5055","enabled":true,""" +
                                    """"externalUrl":"","showExternalUrlToViewers":true}""",
                            )
                        }
                    clearedRes.status shouldBe HttpStatusCode.OK
                    val clearedDto = MiruJson.decodeFromString<SeerrConfigResponse>(clearedRes.bodyAsText())
                    clearedDto.externalUrl shouldBe null
                    clearedDto.showExternalUrlToViewers shouldBe false

                    val unlinkedZombies =
                        MiruJson.decodeFromString<ZombieRequestsResponse>(
                            client.get("/api/v1/libraries/zombie-requests") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    unlinkedZombies.items[0].seerrUrl shouldBe null
                }
            }
        }

        test("GET /api/v1/stats/request-funnel/me enforces auth, unlinked fail-closed, personal privacy, and section RBAC") {
            newAppEnv(seerrEnabled = true).use { env ->
                val adminLogin = env.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val viewer = env.authService.createAccount("alice", "Alice-strong-password-1", role = MiruRole.USER).shouldBeRight()
                val unlinked = env.authService.createAccount("unlinked", "Unlink-strong-password-1", role = MiruRole.USER).shouldBeRight()
                val adminKey =
                    env.authService
                        .createApiKey(adminLogin.principal.accountId, "admin-k", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey
                val aliceKey =
                    env.authService
                        .createApiKey(viewer.account.id, "alice-k", role = MiruRole.USER)
                        .shouldBeRight()
                        .rawKey
                val unlinkedKey =
                    env.authService
                        .createApiKey(unlinked.account.id, "unlinked-k", role = MiruRole.USER)
                        .shouldBeRight()
                        .rawKey

                val nowMs = System.currentTimeMillis()
                val dayMs = 86_400_000L
                env.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-f1",
                            name = "Home Plex",
                            slug = "home-plex",
                            serverType = "plex",
                            machineId = "mach-f1",
                            baseUrl = "http://plex:32400",
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    ).shouldBeRight()
                env.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-f1",
                            sectionKey = "1",
                            title = "Movies",
                            sectionType = "movie",
                            itemCount = 2,
                            updatedAtMs = nowMs,
                        ),
                    ).shouldBeRight()
                env.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-f1",
                            sectionKey = "2",
                            title = "Private Movies",
                            sectionType = "movie",
                            itemCount = 1,
                            updatedAtMs = nowMs,
                        ),
                    ).shouldBeRight()
                env.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-alice",
                            serverId = "srv-f1",
                            externalUserId = "ext-alice",
                            username = "alice",
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    ).shouldBeRight()
                env.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-admin",
                            serverId = "srv-f1",
                            externalUserId = "ext-admin",
                            username = "admin",
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    ).shouldBeRight()
                env.accountRepo.replaceLinkedMediaUserIds(viewer.account.id, setOf("u-alice"), nowMs).shouldBeRight()
                env.accountRepo.replaceLinkedMediaUserIds(adminLogin.principal.accountId, setOf("u-admin"), nowMs).shouldBeRight()
                env.libraryRepo
                    .replaceUserLibraryAccess(
                        serverId = "srv-f1",
                        records =
                            listOf(
                                UserLibraryAccessRecord(
                                    serverId = "srv-f1",
                                    externalUserId = "ext-alice",
                                    allLibraries = false,
                                    sectionKeys = setOf("1"),
                                    updatedAtMs = nowMs,
                                ),
                            ),
                    ).shouldBeRight()
                env.libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-f1",
                                sectionKey = "1",
                                ratingKey = "rk-allowed",
                                mediaType = "movie",
                                title = "Allowed Film",
                                year = 2024,
                                thumbPath = "/library/metadata/rk-allowed/thumb/1",
                                providerGuid = "tmdb://7001",
                                addedAtMs = nowMs - 20 * dayMs,
                                updatedAtMs = nowMs,
                            ),
                            MediaItemCacheRecord(
                                serverId = "srv-f1",
                                sectionKey = "2",
                                ratingKey = "rk-secret",
                                mediaType = "movie",
                                title = "Restricted Film",
                                year = 2025,
                                providerGuid = "tmdb://7002",
                                addedAtMs = nowMs - 10 * dayMs,
                                updatedAtMs = nowMs,
                            ),
                        ),
                    ).shouldBeRight()
                val entityIds =
                    env.libraryRepo
                        .resolveMediaEntityIdsByExternalGuids("movie", listOf("tmdb://7001", "tmdb://7002"))
                        .shouldBeRight()
                env.seerrService!!
                    .saveConfig(baseUrl = "http://seerr.local:5055", apiKey = "secret-key", enabled = true)
                    .shouldBeRight()
                env.mediaRequestRepo
                    .upsertBatch(
                        listOf(
                            MediaRequestCacheRecord(
                                id = "seerr-int-1-301",
                                sourceType = "seerr",
                                sourceInstanceId = "int-1",
                                externalRequestId = "301",
                                requestStatus = CanonicalRequestStatus.APPROVED,
                                mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                                is4k = false,
                                mediaType = CanonicalRequestMediaType.MOVIE,
                                tmdbId = 7001L,
                                mediaEntityId = entityIds.getValue("tmdb://7001"),
                                miruAccountId = viewer.account.id,
                                miruUserId = "u-alice",
                                requestedAtMs = nowMs - 21 * dayMs,
                                availableAtMs = nowMs - 20 * dayMs,
                                syncedAtMs = nowMs,
                            ),
                            MediaRequestCacheRecord(
                                id = "seerr-int-1-302",
                                sourceType = "seerr",
                                sourceInstanceId = "int-1",
                                externalRequestId = "302",
                                requestStatus = CanonicalRequestStatus.APPROVED,
                                mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                                is4k = false,
                                mediaType = CanonicalRequestMediaType.MOVIE,
                                tmdbId = 7002L,
                                mediaEntityId = entityIds.getValue("tmdb://7002"),
                                miruAccountId = viewer.account.id,
                                miruUserId = "u-alice",
                                requestedAtMs = nowMs - 11 * dayMs,
                                availableAtMs = nowMs - 10 * dayMs,
                                syncedAtMs = nowMs,
                            ),
                            MediaRequestCacheRecord(
                                id = "seerr-int-1-303",
                                sourceType = "seerr",
                                sourceInstanceId = "int-1",
                                externalRequestId = "303",
                                requestStatus = CanonicalRequestStatus.APPROVED,
                                mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                                is4k = true,
                                mediaType = CanonicalRequestMediaType.MOVIE,
                                tmdbId = 7002L,
                                mediaEntityId = entityIds.getValue("tmdb://7002"),
                                miruAccountId = adminLogin.principal.accountId,
                                miruUserId = "u-admin",
                                requestedAtMs = nowMs - 8 * dayMs,
                                availableAtMs = nowMs - 7 * dayMs,
                                syncedAtMs = nowMs,
                            ),
                        ),
                    ).shouldBeRight()

                testApplication {
                    application {
                        miruModule(
                            config = env.appConfig,
                            auth = AuthRouteDeps(authService = env.authService),
                            media = MediaRouteDeps(libraryQueryService = env.libraryQueryService),
                            integrations =
                                IntegrationRouteDeps(
                                seerrIntegrationService = env.seerrService,
                                zombieRequestService = env.zombieService,
                                requestFunnelService = env.requestFunnelService,
                                ),
                        )
                    }

                    // 401 unauthenticated
                    client.get("/api/v1/stats/request-funnel/me").status shouldBe HttpStatusCode.Unauthorized

                    // 400 invalid range & invalid limit
                    client
                        .get("/api/v1/stats/request-funnel/me?range=7d") { header("X-Api-Key", aliceKey) }
                        .shouldBeProblem(HttpStatusCode.BadRequest)
                    client
                        .get("/api/v1/stats/request-funnel/me?limit=abc") { header("X-Api-Key", aliceKey) }
                        .shouldBeProblem(HttpStatusCode.BadRequest)
                    client
                        .get("/api/v1/stats/request-funnel/me?limit=0") { header("X-Api-Key", aliceKey) }
                        .shouldBeProblem(HttpStatusCode.BadRequest)
                    client
                        .get("/api/v1/stats/request-funnel/me?limit=101") { header("X-Api-Key", aliceKey) }
                        .shouldBeProblem(HttpStatusCode.BadRequest)

                    // Unlinked user fails closed
                    val unlinkedRes =
                        client.get("/api/v1/stats/request-funnel/me") { header("X-Api-Key", unlinkedKey) }
                    unlinkedRes.status shouldBe HttpStatusCode.OK
                    unlinkedRes.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    val unlinkedBody = MiruJson.decodeFromString<PersonalRequestFunnelResult>(unlinkedRes.bodyAsText())
                    unlinkedBody.hasAnyRequests shouldBe false
                    unlinkedBody.requestedCount shouldBe 0

                    // Linked USER gets only their own requests and restricted section is stripped from waitingToWatch
                    val aliceRes =
                        client.get("/api/v1/stats/request-funnel/me?limit=100") { header("X-Api-Key", aliceKey) }
                    aliceRes.status shouldBe HttpStatusCode.OK
                    aliceRes.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    val aliceBody = MiruJson.decodeFromString<PersonalRequestFunnelResult>(aliceRes.bodyAsText())
                    aliceBody.seerrConfigured shouldBe true
                    aliceBody.hasAnyRequests shouldBe true
                    aliceBody.range shouldBe "all"
                    aliceBody.requestedCount shouldBe 2
                    aliceBody.waitingToWatchTotalCount shouldBe 1
                    aliceBody.waitingToWatch.map { it.requestId } shouldBe listOf(301L)
                    aliceBody.waitingToWatch[0].thumbUrl shouldBe
                        buildThumbUrl("rk-allowed", "/library/metadata/rk-allowed/thumb/1", "srv-f1")

                    // Linked ADMIN gets only their own request (303) and bypasses section restriction
                    val adminRes =
                        client.get("/api/v1/stats/request-funnel/me?range=90d") { header("X-Api-Key", adminKey) }
                    adminRes.status shouldBe HttpStatusCode.OK
                    val adminBody = MiruJson.decodeFromString<PersonalRequestFunnelResult>(adminRes.bodyAsText())
                    adminBody.requestedCount shouldBe 1
                    adminBody.waitingToWatch.map { it.requestId } shouldBe listOf(303L)
                }
            }
        }

        test("Seerr inbound webhook routes enforce feature flag, RBAC, and follower 503 guards") {
            // 1. Disabled feature flag -> 401 -> 403 -> 409 across all inbound webhook routes
            newAppEnv(seerrEnabled = false).use { env ->
                val adminLogin = env.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val viewer = env.authService.createAccount("viewer", "Viewer-strong-password-1", role = MiruRole.USER).shouldBeRight()
                val adminKey =
                    env.authService.createApiKey(adminLogin.principal.accountId, "admin-k", role = MiruRole.ADMIN).shouldBeRight().rawKey
                val userKey = env.authService.createApiKey(viewer.account.id, "user-k", role = MiruRole.USER).shouldBeRight().rawKey

                testApplication {
                    application {
                        miruModule(
                            config = env.appConfig,
                            auth = AuthRouteDeps(authService = env.authService),
                            integrations =
                                IntegrationRouteDeps(
                                    seerrIntegrationService = env.seerrService,
                                    seerrInboundWebhookService = env.seerrInboundWebhookService,
                                ),
                        )
                    }
                    client.get("/api/v1/admin/integrations/seerr/inbound-webhook").status shouldBe HttpStatusCode.Unauthorized
                    client
                        .get("/api/v1/admin/integrations/seerr/inbound-webhook") { header("X-Api-Key", userKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/admin/integrations/seerr/inbound-webhook") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.Conflict)
                    client
                        .post("/api/v1/admin/integrations/seerr/inbound-webhook/auto-configure") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"miruBaseUrl":"http://miru:8080"}""")
                        }.shouldBeProblem(HttpStatusCode.Conflict)
                    client
                        .put("/api/v1/admin/integrations/seerr/inbound-webhook") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"miruBaseUrl":"http://miru:8080"}""")
                        }.shouldBeProblem(HttpStatusCode.Conflict)
                    client
                        .post("/api/v1/admin/integrations/seerr/inbound-webhook/test") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.Conflict)
                    client
                        .post("/api/v1/admin/integrations/seerr/inbound-webhook/rotate-secret") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.Conflict)
                    client
                        .delete("/api/v1/admin/integrations/seerr/inbound-webhook") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.Conflict)
                }
            }

            // 2. Follower blocks all inbound webhook mutations with 503
            newAppEnv(seerrEnabled = true).use { env ->
                val adminLogin = env.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val adminKey =
                    env.authService.createApiKey(adminLogin.principal.accountId, "admin-k", role = MiruRole.ADMIN).shouldBeRight().rawKey

                testApplication {
                    application {
                        miruModule(
                            config = env.appConfig,
                            serverOptions = HttpServerOptions(leadershipState = FOLLOWER_LEADERSHIP),
                            auth = AuthRouteDeps(authService = env.authService),
                            integrations =
                                IntegrationRouteDeps(
                                    seerrIntegrationService = env.seerrService,
                                    seerrInboundWebhookService = env.seerrInboundWebhookService,
                                ),
                        )
                    }
                    client
                        .get("/api/v1/admin/integrations/seerr/inbound-webhook") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.OK
                    client
                        .post("/api/v1/admin/integrations/seerr/inbound-webhook/auto-configure") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"miruBaseUrl":"http://miru:8080"}""")
                        }.shouldBeProblem(HttpStatusCode.ServiceUnavailable)
                    client
                        .put("/api/v1/admin/integrations/seerr/inbound-webhook") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"miruBaseUrl":"http://miru:8080"}""")
                        }.shouldBeProblem(HttpStatusCode.ServiceUnavailable)
                    client
                        .post("/api/v1/admin/integrations/seerr/inbound-webhook/test") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.ServiceUnavailable)
                    client
                        .post("/api/v1/admin/integrations/seerr/inbound-webhook/rotate-secret") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.ServiceUnavailable)
                    client
                        .delete("/api/v1/admin/integrations/seerr/inbound-webhook") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.ServiceUnavailable)
                }
            }
        }

        test("Seerr inbound webhook routes support auto-configure, conflict guard, reconfigure, test, rotate, and delete cleanup") {
            val webhookPort =
                RouteTestSeerrWebhookPort(
                    remote =
                        SeerrWebhookAgentSettings(
                            enabled = true,
                            webhookUrl = "https://discord.com/api/webhooks/1/2",
                        ),
                )
            newAppEnv(seerrEnabled = true, webhookPort = webhookPort, maxProbesPerWindow = 5).use { env ->
                val adminLogin = env.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val adminKey =
                    env.authService.createApiKey(adminLogin.principal.accountId, "admin-k", role = MiruRole.ADMIN).shouldBeRight().rawKey

                testApplication {
                    application {
                        miruModule(
                            config = env.appConfig,
                            auth = AuthRouteDeps(authService = env.authService),
                            integrations =
                                IntegrationRouteDeps(
                                    seerrIntegrationService = env.seerrService,
                                    seerrInboundWebhookService = env.seerrInboundWebhookService,
                                    integrationProbeRateLimiter = env.probeRateLimiter,
                                ),
                        )
                    }

                    // Configure Seerr first
                    client
                        .put("/api/v1/admin/integrations/seerr") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"http://seerr.local:5055","apiKey":"seerr-key-1","enabled":true}""")
                        }.status shouldBe HttpStatusCode.OK

                    // Status detects active non-Miru webhook
                    val statusRes = client.get("/api/v1/admin/integrations/seerr/inbound-webhook") { header("X-Api-Key", adminKey) }
                    statusRes.status shouldBe HttpStatusCode.OK
                    statusRes.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    val statusDto = MiruJson.decodeFromString<SeerrInboundWebhookStatusResponse>(statusRes.bodyAsText())
                    statusDto.configured shouldBe true
                    statusDto.remoteEnabled shouldBe true
                    statusDto.remoteUrlHost shouldBe "discord.com"
                    statusDto.remoteMatchesMiru shouldBe false

                    // Auto-configure without overwriteExisting -> 409 Conflict
                    client
                        .post("/api/v1/admin/integrations/seerr/inbound-webhook/auto-configure") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"miruBaseUrl":"http://miru:8080","overwriteExisting":false}""")
                        }.shouldBeProblem(HttpStatusCode.Conflict)

                    // Auto-configure with overwriteExisting=true -> 201 Created
                    val autoRes =
                        client.post("/api/v1/admin/integrations/seerr/inbound-webhook/auto-configure") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"miruBaseUrl":"http://miru:8080","overwriteExisting":true,"sendTest":true}""")
                        }
                    autoRes.status shouldBe HttpStatusCode.Created
                    val autoDto = MiruJson.decodeFromString<AutoConfigureSeerrInboundWebhookResponse>(autoRes.bodyAsText())
                    autoDto.endpoint.classifierKey shouldBe "seerr"
                    autoDto.endpoint.receiverBaseUrl shouldBe "http://miru:8080"
                    autoDto.testResult?.ok shouldBe true

                    // PUT reconfigures base URL
                    val putRes =
                        client.put("/api/v1/admin/integrations/seerr/inbound-webhook") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"miruBaseUrl":"https://miru.example.com","sendTest":false}""")
                        }
                    putRes.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<AutoConfigureSeerrInboundWebhookResponse>(putRes.bodyAsText())
                        .endpoint.receiverBaseUrl shouldBe "https://miru.example.com"

                    // POST /test succeeds
                    val testRes =
                        client.post("/api/v1/admin/integrations/seerr/inbound-webhook/test") {
                            header("X-Api-Key", adminKey)
                        }
                    testRes.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<TestSeerrInboundWebhookResponse>(testRes.bodyAsText()).testResult.ok shouldBe true

                    // POST /rotate-secret rotates Bearer token without exposing raw secret
                    val rotRes =
                        client.post("/api/v1/admin/integrations/seerr/inbound-webhook/rotate-secret") {
                            header("X-Api-Key", adminKey)
                        }
                    rotRes.status shouldBe HttpStatusCode.OK
                    val rotDto = MiruJson.decodeFromString<InboundWebhookEndpointDto>(rotRes.bodyAsText())
                    rotDto.id shouldBe autoDto.endpoint.id

                    // DELETE removes local endpoint and disables Seerr's webhook
                    val delRes =
                        client.delete("/api/v1/admin/integrations/seerr/inbound-webhook") {
                            header("X-Api-Key", adminKey)
                        }
                    delRes.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<RemoveSeerrInboundWebhookResponse>(delRes.bodyAsText()).removed shouldBe true
                    webhookPort.remote.enabled shouldBe false

                    // Re-configure then delete the entire Seerr integration -> onBeforeDelete cleans up remote webhook too
                    client
                        .post("/api/v1/admin/integrations/seerr/inbound-webhook/auto-configure") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"miruBaseUrl":"http://miru:8080","sendTest":false}""")
                        }.status shouldBe HttpStatusCode.Created
                    webhookPort.remote.enabled shouldBe true

                    client
                        .delete("/api/v1/admin/integrations/seerr") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.NoContent
                    webhookPort.remote.enabled shouldBe false
                }
            }
        }

        test("Seerr inbound webhook GET enforces AdminProbeRateLimiter") {
            newAppEnv(seerrEnabled = true, maxProbesPerWindow = 1).use { env ->
                val adminLogin = env.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val adminKey =
                    env.authService.createApiKey(adminLogin.principal.accountId, "admin-k", role = MiruRole.ADMIN).shouldBeRight().rawKey

                testApplication {
                    application {
                        miruModule(
                            config = env.appConfig,
                            auth = AuthRouteDeps(authService = env.authService),
                            integrations =
                                IntegrationRouteDeps(
                                    seerrIntegrationService = env.seerrService,
                                    seerrInboundWebhookService = env.seerrInboundWebhookService,
                                    integrationProbeRateLimiter = env.probeRateLimiter,
                                ),
                        )
                    }
                    client
                        .get("/api/v1/admin/integrations/seerr/inbound-webhook") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.OK
                    client
                        .get("/api/v1/admin/integrations/seerr/inbound-webhook") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.TooManyRequests
                }
            }
        }
    }) {
    @Suppress("LongParameterList")
    private class TestEnv(
        val dir: java.nio.file.Path,
        val handle: app.hononeko.miru.persistence.DatabaseHandle,
        val appConfig: AppConfig,
        val authService: AuthService,
        val accountRepo: ExposedAuthAccountRepository,
        val mediaRequestRepo: ExposedMediaRequestRepository,
        val serverRepo: ExposedMediaServerRepository,
        val userRepo: ExposedUserRepository,
        val libraryRepo: ExposedLibraryRepository,
        val libraryQueryService: LibraryQueryService,
        val seerrService: SeerrIntegrationService?,
        val seerrInboundWebhookService: SeerrInboundWebhookService?,
        val zombieService: ZombieRequestService?,
        val requestFunnelService: RequestFunnelService?,
        val statsCache: StatsResultCache,
        val probeRateLimiter: AdminProbeRateLimiter,
        val client: RouteTestClient,
        val webhookPort: RouteTestSeerrWebhookPort,
    ) : AutoCloseable {
        override fun close() {
            statsCache.close()
            handle.close()
            dir.toFile().deleteRecursively()
        }
    }
}
