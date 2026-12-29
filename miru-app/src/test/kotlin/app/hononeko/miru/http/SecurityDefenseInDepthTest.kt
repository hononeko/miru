package app.hononeko.miru.http

import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.service.PasswordHasher
import app.hononeko.miru.oidc.client.OidcClient
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.OidcConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.scheduler.CronExpression
import app.hononeko.miru.scheduler.engine.sanitizeJobErrorDetail
import app.hononeko.miru.service.ReleaseCheckService
import app.hononeko.miru.service.http.ReleaseCheckService
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions

class SecurityDefenseInDepthTest :
    FunSpec({
        val fastHasher =
            object : PasswordHasher {
                override fun hash(password: String): String = "test-hash:$password"

                override fun verify(
                    password: String,
                    encodedHash: String,
                ): Boolean = encodedHash == "test-hash:$password"
            }

        test("strips query strings from ProblemDetails.instance and sets default Cache-Control: no-store on /api/* (MRU-193)") {
            testApplication {
                application {
                    installSecurityHeaders(buildWebContentSecurityPolicy())
                    routing {
                        get("/api/v1/test-error") {
                            call.respondError(MiruError.Unauthorized("Missing credentials"))
                        }
                        get("/api/v1/test-ok") {
                            call.respondText("ok")
                        }
                        get("/api/v1/media/42/thumb") {
                            call.response.header(HttpHeaders.CacheControl, "private, max-age=3600")
                            call.respondText("img")
                        }
                    }
                }

                val errResp = client.get("/api/v1/test-error?apikey=super-secret&code=abc&state=xyz")
                errResp.status shouldBe HttpStatusCode.Unauthorized
                errResp.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                val errBody = errResp.bodyAsText()
                errBody shouldContain """"instance":"/api/v1/test-error""""
                errBody shouldNotContain "super-secret"
                errBody shouldNotContain "code=abc"

                val okResp = client.get("/api/v1/test-ok")
                okResp.headers[HttpHeaders.CacheControl] shouldBe "no-store"

                val artResp = client.get("/api/v1/media/42/thumb")
                artResp.headers[HttpHeaders.CacheControl] shouldBe "private, max-age=3600"
            }
        }

        test("StaticWebRoutes blocks symlinks escaping STATIC_WEB_DIR for both files and precompressed siblings (MRU-193)") {
            val outsideDir = Files.createTempDirectory("miru-outside-")
            val staticDir = Files.createTempDirectory("miru-static-")
            try {
                val secretFile = outsideDir.resolve("secret.txt")
                Files.writeString(secretFile, "TOP_SECRET_OUTSIDE")
                Files.writeString(staticDir.resolve("index.html"), "<html>ok</html>")
                Files.writeString(staticDir.resolve("app.js"), "console.log('ok');")
                Files.createSymbolicLink(staticDir.resolve("escape.txt"), secretFile)
                Files.createSymbolicLink(staticDir.resolve("app.js.gz"), secretFile)

                testApplication {
                    application {
                        routing {
                            staticWebRoutes(staticDir.toString())
                        }
                    }

                    // Symlink escaping root must NOT be served
                    val escaped = client.get("/escape.txt")
                    escaped.status shouldBe HttpStatusCode.NotFound
                    escaped.bodyAsText() shouldNotContain "TOP_SECRET_OUTSIDE"

                    // Symlinked .gz sibling escaping root must be ignored; original safe app.js is served
                    val js =
                        client.get("/app.js") {
                            header(HttpHeaders.AcceptEncoding, "gzip")
                        }
                    js.status shouldBe HttpStatusCode.OK
                    js.headers[HttpHeaders.ContentEncoding] shouldBe null
                    js.bodyAsText() shouldBe "console.log('ok');"
                }
            } finally {
                staticDir.toFile().deleteRecursively()
                outsideDir.toFile().deleteRecursively()
            }
        }

        test("POST /api/v1/auth/setup enforces leaderOnly and createApiKey rejects disabled accounts (MRU-193)") {
            val dbConfig = DatabaseConfig.Sqlite(path = ":memory:")
            val handle = DatabaseFactory.createAndMigrate(dbConfig).shouldBeRight()
            try {
                val tx = ExposedTransactionRunner(handle)
                val authConfig =
                    AuthConfig(
                        mode = AuthMode.LOCAL,
                        sessionSecret = "0123456789abcdef0123456789abcdef",
                    )
                val authService =
                    AuthService(
                        authConfig = authConfig,
                        accountRepository = ExposedAuthAccountRepository(handle),
                        sessionRepository = ExposedAuthSessionRepository(handle),
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        preferencesRepository = ExposedUserPreferencesRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        passwordHasher = fastHasher,
                        transactionRunner = tx,
                    )
                val appConfig =
                    AppConfig(
                        server = ServerConfig(host = "127.0.0.1", port = 8080),
                        database = dbConfig,
                        session = SessionConfig(),
                        auth = authConfig,
                    )
                val follower =
                    object : LeadershipState {
                        override val isLeader: Boolean = false
                        override val state: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
                    }

                // Follower rejects first-run setup with 503 + Retry-After
                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            serverOptions = HttpServerOptions(leadershipState = follower),
                            auth = AuthRouteDeps(authService = authService),
                        )
                    }
                    val resp =
                        client.post("/api/v1/auth/setup") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetupAdminRequest("admin", "AdminPassword123!")))
                        }
                    resp.status shouldBe HttpStatusCode.ServiceUnavailable
                    resp.headers[HttpHeaders.RetryAfter] shouldBe "2"
                }

                // Disabled account cannot have new API keys created
                runBlocking {
                    val admin = authService.setupInitialAdmin("admin", "AdminPassword123!").shouldBeRight()
                    val viewer = authService.createAccount("viewer", "ViewerPassword123!", role = MiruRole.USER).shouldBeRight()
                    authService
                        .updateAccount(
                            id = viewer.account.id,
                            actingAccountId = admin.principal.accountId,
                            disabled = true,
                        ).shouldBeRight()
                    authService
                        .createApiKey(viewer.account.id, "disabled-key", MiruRole.USER)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.Conflict>()
                }
            } finally {
                handle.close()
            }
        }

        test(
            "OidcClient validates discovery endpoints, disables redirects, expires JWKS by TTL, " +
                "and throttles unknown-kid refresh (MRU-193)",
        ) {
            val oidcConfig =
                OidcConfig(
                    enabled = true,
                    issuerUrl = "https://idp.miru.test/o/miru",
                    clientId = "miru-app",
                    clientSecret = "super-secret",
                    redirectUri = "https://miru.test/api/v1/auth/oidc/callback",
                )

            // 1. Rejects discovery document with non-HTTP endpoint URL (javascript: or userinfo)
            val badDiscoveryEngine =
                MockEngine {
                    respond(
                        content =
                            """
                            {
                              "issuer": "https://idp.miru.test/o/miru",
                              "authorization_endpoint": "javascript:alert(1)",
                              "token_endpoint": "https://idp.miru.test/o/miru/token",
                              "jwks_uri": "https://idp.miru.test/o/miru/jwks"
                            }
                            """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            OidcClient(config = oidcConfig, engine = badDiscoveryEngine).use { client ->
                runBlocking {
                    val err = client.getDiscovery().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                    err.message shouldContain "authorization_endpoint"
                }
            }

            // 2. Does not follow HTTP redirects on discovery
            val redirectEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.Found,
                        headers = headersOf(HttpHeaders.Location, "http://169.254.169.254/latest/meta-data/"),
                    )
                }
            OidcClient(config = oidcConfig, engine = redirectEngine).use { client ->
                runBlocking {
                    val err = client.getDiscovery().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    err.message shouldContain "302"
                }
            }

            // 3. JWKS cache respects TTL and throttles repeated unknown-kid forced refreshes
            val nowMs = AtomicLong(1_000_000L)
            val jwksCalls = AtomicInteger(0)
            val jwksEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/o/miru/.well-known/openid-configuration" ->
                            respond(
                                content =
                                    """
                                    {
                                      "issuer": "https://idp.miru.test/o/miru",
                                      "authorization_endpoint": "https://idp.miru.test/o/miru/authorize",
                                      "token_endpoint": "https://idp.miru.test/o/miru/token",
                                      "jwks_uri": "https://idp.miru.test/o/miru/jwks"
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "application/json"),
                            )

                        "/o/miru/jwks" -> {
                            jwksCalls.incrementAndGet()
                            respond(
                                content = """{"keys":[]}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                        }

                        else -> error("Unexpected path: ${req.url}")
                    }
                }
            OidcClient(
                config = oidcConfig,
                engine = jwksEngine,
                clock = { nowMs.get() },
                jwksCacheTtlMs = 60_000L,
                unknownKidRefreshCooldownMs = 30_000L,
            ).use { client ->
                val fakeJwtHeader =
                    java.util.Base64
                        .getUrlEncoder()
                        .withoutPadding()
                        .encodeToString("""{"alg":"RS256","kid":"missing-kid"}""".toByteArray())
                val fakeJwtPayload =
                    java.util.Base64
                        .getUrlEncoder()
                        .withoutPadding()
                        .encodeToString("""{"iss":"https://idp.miru.test/o/miru"}""".toByteArray())
                val fakeJwt = "$fakeJwtHeader.$fakeJwtPayload.sig"

                runBlocking {
                    // First verification: initial fetch + 1 forced unknown-kid refresh = 2 JWKS calls
                    client.verifyIdToken(fakeJwt, expectedNonce = null).shouldBeLeft()
                    jwksCalls.get() shouldBe 2

                    // Within cooldown (5s later): unknown-kid refresh is throttled (still 2 calls)
                    nowMs.addAndGet(5_000L)
                    client.verifyIdToken(fakeJwt, expectedNonce = null).shouldBeLeft()
                    jwksCalls.get() shouldBe 2

                    // After TTL (65s later): normal TTL refresh happens + forced refresh cooldown has also elapsed
                    nowMs.addAndGet(65_000L)
                    client.verifyIdToken(fakeJwt, expectedNonce = null).shouldBeLeft()
                    jwksCalls.get() shouldBe 4
                }
            }
        }

        test("enforces cron max length, job error sanitization, and strict GitHub release URLs (MRU-193)") {
            // CronExpression caps length at 128 chars
            val longCron = "*/5 * * * * " + " ".repeat(150) + "*"
            CronExpression.parse(longCron).shouldBeLeft()
            CronExpression.parse("1,".repeat(70) + " * * * *").shouldBeLeft()

            // ScheduledJobService error sanitization strips newlines/control chars and truncates
            val sanitized = sanitizeJobErrorDetail("Line1\r\nLine2\t\u0000" + "x".repeat(400))
            sanitized shouldNotContain "\n"
            sanitized shouldNotContain "\r"
            sanitized.length shouldBe 256
            sanitizeJobErrorDetail("   ", fallback = "IllegalStateException") shouldBe "IllegalStateException"

            // ReleaseCheckService rejects control chars / non-443 / userinfo in html_url
            val badReleaseEngine =
                MockEngine {
                    respond(
                        content =
                            """
                            {
                              "tag_name": "v2.5.0",
                              "html_url": "https://github.com/hononeko/miru/releases/tag/v2.5.0\nEvil",
                              "published_at": "2026-12-01T00:00:00Z",
                              "body": "Notes"
                            }
                            """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            val mockClient = HttpClient(badReleaseEngine)
            try {
                val releaseService =
                    ReleaseCheckService(
                        currentVersion = "2.4.0",
                        enabled = true,
                        httpClientProvider = { mockClient },
                    )
                runBlocking {
                    releaseService.refreshUpdateStatus(force = true).shouldBeRight()
                    val status = releaseService.getUpdateStatus().shouldBeRight()
                    status.latestRelease?.htmlUrl shouldBe ReleaseCheckService.DEFAULT_RELEASES_HTML_URL
                }
            } finally {
                mockClient.close()
            }
        }

        test("OidcClient maps BlockedOutboundHostException issuerUrl detail and redacts code/codeVerifier on token errors") {
            val secretCode = app.hononeko.miru.auth.TestCredentials.apiKey("oidc-code")
            val secretVerifier = app.hononeko.miru.auth.TestCredentials.apiKey("oidc-verifier")
            val oidcConfig =
                OidcConfig(
                    enabled = true,
                    issuerUrl = "https://idp.miru.test/o/miru",
                    clientId = "miru-app",
                    clientSecret = app.hononeko.miru.auth.TestCredentials.apiKey("oidc-client-secret"),
                    redirectUri = "https://miru.test/api/v1/auth/oidc/callback",
                )
            val blockedEngine =
                MockEngine {
                    throw app.hononeko.miru.domain.BlockedOutboundHostException(
                        MiruError.ValidationError(
                            message = "OIDC endpoint blocked",
                            fieldErrors = mapOf("issuerUrl" to "target IP address is in a blocked range"),
                        ),
                    )
                }
            OidcClient(config = oidcConfig, engine = blockedEngine).use { client ->
                runBlocking {
                    val err = client.getDiscovery().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                    err.message shouldContain "discovery"
                    err.message shouldContain "target IP address is in a blocked range"
                    err.message shouldNotContain "issuerUrl"
                }
            }

            val tokenErrEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/o/miru/.well-known/openid-configuration" ->
                            respond(
                                content =
                                    """
                                    {
                                      "issuer": "https://idp.miru.test/o/miru",
                                      "authorization_endpoint": "https://idp.miru.test/o/miru/authorize",
                                      "token_endpoint": "https://idp.miru.test/o/miru/token",
                                      "jwks_uri": "https://idp.miru.test/o/miru/jwks"
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                        "/o/miru/token" ->
                            throw java.io.IOException("connection failed for code=$secretCode verifier=$secretVerifier")
                        else -> error("Unexpected path: ${req.url}")
                    }
                }
            OidcClient(config = oidcConfig, engine = tokenErrEngine).use { client ->
                runBlocking {
                    val err =
                        client
                            .exchangeCode(secretCode, secretVerifier)
                            .shouldBeLeft()
                            .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    err.message shouldNotContain secretCode
                    err.message shouldNotContain secretVerifier
                    err.message shouldContain "***"
                }
            }
        }
    })
