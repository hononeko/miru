package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.Argon2Params
import app.hononeko.miru.auth.Argon2idPasswordHasher
import app.hononeko.miru.auth.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.IntegrationsConfig
import app.hononeko.miru.config.SeerrIntegrationConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalIntegrationTestResult
import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaRequestPage
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.ExternalRequestStatus
import app.hononeko.miru.integration.MediaRequestClientPort
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.SeerrRequestCacheRecord
import app.hononeko.miru.persistence.repository.ExposedApiKeyRepository
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.repository.ExposedExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.ExposedSeerrRequestRepository
import app.hononeko.miru.persistence.repository.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.service.ExternalIntegrationService
import app.hononeko.miru.service.SeerrIntegrationService
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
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

private val FOLLOWER_LEADERSHIP =
    object : LeadershipState {
        private val flow = MutableStateFlow(false).asStateFlow()
        override val isLeader: Boolean = false
        override val state: StateFlow<Boolean> = flow
    }

class ExternalIntegrationRoutesTest :
    FunSpec({
        fun newAppEnv(
            seerrEnabled: Boolean,
            client: RouteTestClient = RouteTestClient(),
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
            val appConfig =
                AppConfig(
                    server = ServerConfig(host = "127.0.0.1", port = 8080),
                    database = DatabaseConfig.Sqlite(dbPath),
                    session = SessionConfig(),
                    auth = authConfig,
                    security = SecurityConfig(encryptionKey = ROUTE_TEST_ENCRYPTION_KEY),
                    integrations = IntegrationsConfig(seerr = SeerrIntegrationConfig(enabled = seerrEnabled)),
                )
            val seerrRepo = ExposedSeerrRequestRepository(handle)
            val externalService =
                ExternalIntegrationService(
                    repository = ExposedExternalIntegrationRepository(handle),
                    encryptionKey = ROUTE_TEST_ENCRYPTION_KEY,
                    validateSsrfDns = false,
                )
            val seerrService =
                if (seerrEnabled) {
                    SeerrIntegrationService(
                        externalIntegrationService = externalService,
                        seerrRequestRepository = seerrRepo,
                        mediaRequestClient = client,
                        encryptionKey = ROUTE_TEST_ENCRYPTION_KEY,
                    )
                } else {
                    null
                }
            return TestEnv(
                dir = dir,
                handle = handle,
                appConfig = appConfig,
                authService = authService,
                seerrRepo = seerrRepo,
                seerrService = seerrService,
                probeRateLimiter = AdminProbeRateLimiter(maxRequestsPerWindow = maxProbesPerWindow, windowMs = 60_000L),
                client = client,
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
                            authService = env.authService,
                            seerrIntegrationService = env.seerrService,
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

                env.seerrRepo
                    .upsertBatch(
                        listOf(
                            SeerrRequestCacheRecord(
                                requestId = 1L,
                                requestStatus = ExternalRequestStatus.APPROVED,
                                mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                                is4k = false,
                                mediaType = ExternalMediaType.MOVIE,
                                requestedAtMs = 1_000L,
                                syncedAtMs = 2_000L,
                            ),
                        ),
                    ).shouldBeRight()

                testApplication {
                    application {
                        miruModule(
                            config = env.appConfig,
                            authService = env.authService,
                            seerrIntegrationService = env.seerrService,
                            integrationProbeRateLimiter = env.probeRateLimiter,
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
                    env.seerrRepo.count().shouldBeRight() shouldBe 0L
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
                            authService = env.authService,
                            seerrIntegrationService = env.seerrService,
                            leadershipState = FOLLOWER_LEADERSHIP,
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
    }) {
    private class TestEnv(
        val dir: java.nio.file.Path,
        val handle: app.hononeko.miru.persistence.DatabaseHandle,
        val appConfig: AppConfig,
        val authService: AuthService,
        val seerrRepo: ExposedSeerrRequestRepository,
        val seerrService: SeerrIntegrationService?,
        val probeRateLimiter: AdminProbeRateLimiter,
        val client: RouteTestClient,
    ) : AutoCloseable {
        override fun close() {
            handle.close()
            dir.toFile().deleteRecursively()
        }
    }
}
