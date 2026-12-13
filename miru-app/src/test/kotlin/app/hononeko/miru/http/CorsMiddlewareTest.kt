package app.hononeko.miru.http

import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.miruModule
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication

class CorsMiddlewareTest :
    FunSpec({
        fun testConfig(origins: List<String>): AppConfig =
            AppConfig(
                server = ServerConfig(host = "127.0.0.1", port = 8080, corsAllowedOrigins = origins),
                database = DatabaseConfig.Sqlite(path = ":memory:"),
                session = SessionConfig(),
                auth =
                    AuthConfig(
                        mode = AuthMode.NONE,
                        sessionSecret = "0123456789abcdef0123456789abcdef",
                    ),
            )

        test("does not emit CORS headers when MIRU_CORS_ALLOWED_ORIGINS is empty") {
            testApplication {
                application { miruModule(config = testConfig(emptyList())) }

                val response =
                    client.get("/healthz") {
                        header(HttpHeaders.Origin, "https://miru.example.com")
                    }
                response.status shouldBe HttpStatusCode.OK
                response.headers[HttpHeaders.AccessControlAllowOrigin] shouldBe null
                response.headers[HttpHeaders.AccessControlAllowCredentials] shouldBe null
            }
        }

        test("allows exact configured origins with credentials and enforces scheme isolation") {
            testApplication {
                application {
                    miruModule(
                        config =
                            testConfig(
                                listOf(
                                    "HTTPS://Miru.Example.COM:443",
                                    "http://localhost:5173",
                                    "http://[::1]:5173",
                                ),
                            ),
                    )
                }

                // Exact HTTPS origin matches (even when configured with uppercase scheme & :443)
                val allowed =
                    client.get("/healthz") {
                        header(HttpHeaders.Origin, "https://miru.example.com")
                    }
                allowed.status shouldBe HttpStatusCode.OK
                allowed.headers[HttpHeaders.AccessControlAllowOrigin] shouldBe "https://miru.example.com"
                allowed.headers[HttpHeaders.AccessControlAllowCredentials] shouldBe "true"

                // Preflight for IPv6 localhost origin succeeds
                val preflight =
                    client.options("/healthz") {
                        header(HttpHeaders.Origin, "http://[::1]:5173")
                        header(HttpHeaders.AccessControlRequestMethod, "POST")
                        header(HttpHeaders.AccessControlRequestHeaders, "Content-Type")
                    }
                preflight.status shouldBe HttpStatusCode.OK
                preflight.headers[HttpHeaders.AccessControlAllowOrigin] shouldBe "http://[::1]:5173"
                preflight.headers[HttpHeaders.AccessControlAllowCredentials] shouldBe "true"

                // Plaintext http:// scheme downgrade is rejected when only https:// was configured
                val downgrade =
                    client.options("/healthz") {
                        header(HttpHeaders.Origin, "http://miru.example.com")
                        header(HttpHeaders.AccessControlRequestMethod, "GET")
                    }
                downgrade.status shouldBe HttpStatusCode.Forbidden
                downgrade.headers[HttpHeaders.AccessControlAllowOrigin] shouldBe null

                // Arbitrary third-party origin is rejected
                val evil =
                    client.options("/healthz") {
                        header(HttpHeaders.Origin, "https://evil.example.com")
                        header(HttpHeaders.AccessControlRequestMethod, "GET")
                    }
                evil.status shouldBe HttpStatusCode.Forbidden
                evil.headers[HttpHeaders.AccessControlAllowOrigin] shouldBe null
            }
        }

        test("fails closed in miruModule when programmatic ServerConfig contains wildcard or malformed origins") {
            for (badOrigin in listOf("*", "https://*", "https://*.example.com", "app.local", "https://example.com/path")) {
                shouldThrow<IllegalArgumentException> {
                    testApplication {
                        application { miruModule(config = testConfig(listOf(badOrigin))) }
                        startApplication()
                    }
                }
            }
        }
    })
