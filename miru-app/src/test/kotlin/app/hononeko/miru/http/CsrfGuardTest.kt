package app.hononeko.miru.http

import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.service.PasswordHasher
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import app.hononeko.miru.runtime.AuthRouteDeps

class CsrfGuardTest :
    FunSpec({
        data class Harness(
            val config: AppConfig,
            val authService: AuthService,
            val closeDb: () -> Unit,
        ) : AutoCloseable {
            override fun close() = closeDb()
        }

        fun createHarness(
            authMode: AuthMode = AuthMode.LOCAL,
            corsAllowedOrigins: List<String> = emptyList(),
            trustProxyHeaders: Boolean = false,
        ): Harness {
            val dbConfig = DatabaseConfig.Sqlite(path = ":memory:")
            val handle = DatabaseFactory.createAndMigrate(dbConfig).shouldBeRight()
            val tx = ExposedTransactionRunner(handle)
            val authConfig =
                AuthConfig(
                    mode = authMode,
                    sessionSecret = "0123456789abcdef0123456789abcdef",
                )
            val fastHasher =
                object : PasswordHasher {
                    override fun hash(password: String): String = "test-hash:$password"

                    override fun verify(
                        password: String,
                        encodedHash: String,
                    ): Boolean = encodedHash == "test-hash:$password"
                }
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
            val config =
                AppConfig(
                    server =
                        ServerConfig(
                            host = "127.0.0.1",
                            port = 8080,
                            corsAllowedOrigins = corsAllowedOrigins,
                            trustProxyHeaders = trustProxyHeaders,
                        ),
                    database = dbConfig,
                    session = SessionConfig(),
                    auth = authConfig,
                )
            return Harness(config = config, authService = authService, closeDb = { handle.close() })
        }

        test("rejects cross-site and same-site sibling-subdomain cookie POSTs while allowing same-origin and API key requests (MRU-186)") {
            createHarness().use { harness ->
                val setup =
                    runBlocking {
                        harness.authService.setupInitialAdmin("admin", "AdminPassword123!").shouldBeRight()
                    }
                val sessionCookie = setup.signedToken
                val apiKey =
                    runBlocking {
                        harness.authService
                            .createApiKey(setup.principal.accountId, "ci-key", role = MiruRole.ADMIN)
                            .shouldBeRight()
                            .rawKey
                    }

                testApplication {
                    application { miruModule(config = harness.config, auth = AuthRouteDeps(authService = harness.authService)) }

                    // 1. OIDC logout returns 405 on GET and 409 when OIDC is disabled on POST
                    client.get("/api/v1/auth/oidc/logout") { cookie(SESSION_COOKIE_NAME, sessionCookie) }.status shouldBe
                        HttpStatusCode.MethodNotAllowed
                    client.post("/api/v1/auth/oidc/logout") { cookie(SESSION_COOKIE_NAME, sessionCookie) }.status shouldBe
                        HttpStatusCode.Conflict

                    // 2. Cross-site Sec-Fetch-Site blocks bodyless cookie POST (logout) and keeps session alive
                    val crossSiteLogout =
                        client.post("/api/v1/auth/logout") {
                            cookie(SESSION_COOKIE_NAME, sessionCookie)
                            header("Sec-Fetch-Site", "cross-site")
                            header(HttpHeaders.Origin, "https://evil.example.com")
                        }
                    crossSiteLogout.status shouldBe HttpStatusCode.Forbidden

                    // 3. Same-site sibling subdomain (Sec-Fetch-Site: same-site) is ALSO blocked
                    val sameSiteSubdomain =
                        client.post("/api/v1/auth/logout") {
                            cookie(SESSION_COOKIE_NAME, sessionCookie)
                            header("Sec-Fetch-Site", "same-site")
                            header(HttpHeaders.Origin, "https://blog.miru.example.com")
                        }
                    sameSiteSubdomain.status shouldBe HttpStatusCode.Forbidden

                    // 4. Foreign Origin without Sec-Fetch-Site (older browser) and Origin: null are blocked
                    client
                        .post("/api/v1/auth/logout") {
                            cookie(SESSION_COOKIE_NAME, sessionCookie)
                            header(HttpHeaders.Origin, "https://evil.example.com")
                        }.status shouldBe HttpStatusCode.Forbidden
                    client
                        .post("/api/v1/auth/logout") {
                            cookie(SESSION_COOKIE_NAME, sessionCookie)
                            header(HttpHeaders.Origin, "null")
                        }.status shouldBe HttpStatusCode.Forbidden

                    // 5. Foreign Referer without Sec-Fetch-Site or Origin is blocked
                    client
                        .post("/api/v1/auth/logout") {
                            cookie(SESSION_COOKIE_NAME, sessionCookie)
                            header(HttpHeaders.Referrer, "https://evil.example.com/attack.html")
                        }.status shouldBe HttpStatusCode.Forbidden

                    // 5b. Double-slash, dot-segment, and percent-encoded /api prefixes cannot bypass CSRF
                    for (bypassUrl in listOf(
                        "http://localhost//api/v1/auth/logout",
                        "/%61pi/v1/auth/logout",
                        "/ignored/../api/v1/auth/logout",
                    )) {
                        client
                            .post(bypassUrl) {
                                cookie(SESSION_COOKIE_NAME, sessionCookie)
                                header("Sec-Fetch-Site", "cross-site")
                                header(HttpHeaders.Origin, "https://evil.example.com")
                            }.status shouldBe HttpStatusCode.Forbidden
                    }

                    // 6. Session is still completely valid after all blocked CSRF attempts
                    client.get("/api/v1/auth/me") { cookie(SESSION_COOKIE_NAME, sessionCookie) }.status shouldBe
                        HttpStatusCode.OK

                    // 7. X-Api-Key and Authorization: Bearer bypass CSRF guard even with foreign Origin
                    val apiKeyCreate =
                        client.post("/api/v1/admin/api-keys") {
                            header("X-Api-Key", apiKey)
                            header("Sec-Fetch-Site", "cross-site")
                            header(HttpHeaders.Origin, "https://external-tool.example.com")
                            contentType(ContentType.Application.Json)
                            setBody("""{"name":"tool-key","role":"USER"}""")
                        }
                    apiKeyCreate.status shouldBe HttpStatusCode.Created

                    val bearerCreate =
                        client.post("/api/v1/admin/api-keys") {
                            header(HttpHeaders.Authorization, "Bearer $apiKey")
                            header("Sec-Fetch-Site", "cross-site")
                            header(HttpHeaders.Origin, "https://external-tool.example.com")
                            contentType(ContentType.Application.Json)
                            setBody("""{"name":"bearer-key","role":"USER"}""")
                        }
                    bearerCreate.status shouldBe HttpStatusCode.Created

                    // 8. Same-origin Sec-Fetch-Site: same-origin succeeds and revokes the session
                    val okLogout =
                        client.post("/api/v1/auth/logout") {
                            cookie(SESSION_COOKIE_NAME, sessionCookie)
                            header("Sec-Fetch-Site", "same-origin")
                            header(HttpHeaders.Origin, "http://localhost")
                        }
                    okLogout.status shouldBe HttpStatusCode.NoContent
                    client.get("/api/v1/auth/me") { cookie(SESSION_COOKIE_NAME, sessionCookie) }.status shouldBe
                        HttpStatusCode.Unauthorized
                }
            }
        }

        test("allows explicitly configured CORS origins and trusted reverse-proxy same-origin requests, and guards AUTH_MODE=NONE") {
            createHarness(
                authMode = AuthMode.NONE,
                corsAllowedOrigins = listOf("https://ui.miru.example.com"),
                trustProxyHeaders = true,
            ).use { harness ->
                testApplication {
                    application { miruModule(config = harness.config, auth = AuthRouteDeps(authService = harness.authService)) }

                    // Cross-site request from disallowed origin is blocked even in AUTH_MODE=NONE
                    client
                        .post("/api/v1/admin/api-keys") {
                            header("Sec-Fetch-Site", "cross-site")
                            header(HttpHeaders.Origin, "https://evil.example.com")
                            contentType(ContentType.Application.Json)
                            setBody("""{"name":"csrf-none","role":"ADMIN"}""")
                        }.status shouldBe HttpStatusCode.Forbidden

                    // Explicitly allowlisted CORS origin succeeds
                    client
                        .post("/api/v1/admin/api-keys") {
                            header("Sec-Fetch-Site", "cross-site")
                            header(HttpHeaders.Origin, "https://ui.miru.example.com")
                            contentType(ContentType.Application.Json)
                            setBody("""{"name":"cors-allowed","role":"USER"}""")
                        }.status shouldBe HttpStatusCode.Created
                }
            }

            createHarness(
                authMode = AuthMode.NONE,
                corsAllowedOrigins = emptyList(),
                trustProxyHeaders = true,
            ).use { harness ->
                testApplication {
                    application { miruModule(config = harness.config, auth = AuthRouteDeps(authService = harness.authService)) }

                    // Same-origin behind trusted reverse proxy (no Sec-Fetch-Site, Origin matches X-Forwarded-Proto/Host) succeeds
                    client
                        .post("/api/v1/admin/api-keys") {
                            header("X-Forwarded-Proto", "http, https")
                            header("X-Forwarded-Host", "spoof.example.com, miru.internal.example")
                            header(HttpHeaders.Origin, "https://miru.internal.example")
                            contentType(ContentType.Application.Json)
                            setBody("""{"name":"proxy-same-origin","role":"USER"}""")
                        }.status shouldBe HttpStatusCode.Created

                    // Same-origin Referer without Sec-Fetch-Site or Origin succeeds
                    client
                        .post("/api/v1/admin/api-keys") {
                            header("Forwarded", "proto=https;host=miru.internal.example")
                            header(HttpHeaders.Referrer, "https://miru.internal.example/admin")
                            contentType(ContentType.Application.Json)
                            setBody("""{"name":"referer-same-origin","role":"USER"}""")
                        }.status shouldBe HttpStatusCode.Created

                    // Sec-Fetch-Site: none (direct user action / non-browser) succeeds
                    client
                        .post("/api/v1/admin/api-keys") {
                            header("Sec-Fetch-Site", "none")
                            contentType(ContentType.Application.Json)
                            setBody("""{"name":"fetch-none","role":"USER"}""")
                        }.status shouldBe HttpStatusCode.Created

                    // Quoted Forwarded header with explicit port matches Referer with port
                    client
                        .post("/api/v1/admin/api-keys") {
                            header("Forwarded", """for=10.0.0.1;proto="https";host="miru.internal.example:8443"""")
                            header(HttpHeaders.Referrer, "https://miru.internal.example:8443/settings")
                            contentType(ContentType.Application.Json)
                            setBody("""{"name":"forwarded-quoted-port","role":"USER"}""")
                        }.status shouldBe HttpStatusCode.Created

                    // Sec-Fetch-Site: cross-site without Origin, invalid Referer, and empty Bearer token are blocked
                    client
                        .post("/api/v1/admin/api-keys") {
                            header("Sec-Fetch-Site", "cross-site")
                            contentType(ContentType.Application.Json)
                            setBody("""{"name":"no-origin","role":"USER"}""")
                        }.status shouldBe HttpStatusCode.Forbidden

                    client
                        .post("/api/v1/admin/api-keys") {
                            header(HttpHeaders.Referrer, "not a valid uri")
                            contentType(ContentType.Application.Json)
                            setBody("""{"name":"bad-referer","role":"USER"}""")
                        }.status shouldBe HttpStatusCode.Forbidden

                    client
                        .post("/api/v1/admin/api-keys") {
                            header(HttpHeaders.Authorization, "Bearer ")
                            header("Sec-Fetch-Site", "cross-site")
                            header(HttpHeaders.Origin, "https://evil.example.com")
                            contentType(ContentType.Application.Json)
                            setBody("""{"name":"empty-bearer","role":"USER"}""")
                        }.status shouldBe HttpStatusCode.Forbidden

                    // Invalid X-Forwarded-Proto falls back to local scheme
                    client
                        .post("/api/v1/admin/api-keys") {
                            header("X-Forwarded-Proto", "ftp")
                            header("X-Forwarded-Host", "miru.internal.example")
                            header(HttpHeaders.Origin, "http://miru.internal.example")
                            contentType(ContentType.Application.Json)
                            setBody("""{"name":"invalid-xfp","role":"USER"}""")
                        }.status shouldBe HttpStatusCode.Created
                }
            }
        }
    })
