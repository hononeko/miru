package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.IntegrationsConfig
import app.hononeko.miru.config.SeerrIntegrationConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.TautulliCompatConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.health.HealthResponse
import app.hononeko.miru.health.NamedReadinessCheck
import app.hononeko.miru.health.ReadinessResponse
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.resolveAppVersion
import app.hononeko.miru.service.http.ReleaseCheckService
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.service.http.createReleaseCheckHttpClient
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readLine
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.OperationsRouteDeps
import app.hononeko.miru.runtime.StreamingRouteDeps

class SystemRoutesTest :
    FunSpec({
        val testConfig =
            AppConfig(
                server = ServerConfig(host = "127.0.0.1", port = 8080),
                database = DatabaseConfig.Sqlite(":memory:"),
                session = SessionConfig(),
                auth = AuthConfig(mode = AuthMode.NONE),
            )

        test("healthz returns 200 OK with service metadata") {
            testApplication {
                application {
                    miruModule(config = testConfig, serverOptions = HttpServerOptions(appVersion = "0.1.0-test"))
                }

                val response = client.get("/healthz")
                response.status shouldBe HttpStatusCode.OK
                val body = MiruJson.decodeFromString<HealthResponse>(response.bodyAsText())
                body.status shouldBe "ok"
                body.service shouldBe "miru"
                body.version shouldBe "0.1.0-test"
            }
        }

        test("readyz returns 200 OK when all registered checks pass") {
            testApplication {
                application {
                    miruModule(
                        config = testConfig,
                        serverOptions =
                            HttpServerOptions(
                            readinessChecks =
                            listOf(
                                NamedReadinessCheck("database") { Either.Right(Unit) },
                                NamedReadinessCheck("plex") { Either.Right(Unit) },
                            ),
                            ),
                    )
                }

                val response = client.get("/readyz")
                response.status shouldBe HttpStatusCode.OK
                val body = MiruJson.decodeFromString<ReadinessResponse>(response.bodyAsText())
                body.status shouldBe "ready"
                body.checks["database"]?.status shouldBe "healthy"
                body.checks["plex"]?.status shouldBe "healthy"
            }
        }

        test("readyz returns 503 when a dependency fails and sanitizes internal error details") {
            testApplication {
                application {
                    miruModule(
                        config = testConfig,
                        serverOptions =
                            HttpServerOptions(
                            readinessChecks =
                            listOf(
                                NamedReadinessCheck("database") { Either.Right(Unit) },
                                NamedReadinessCheck("plex") {
                                    Either.Left(
                                        MiruError.UpstreamUnavailable(
                                            provider = "plex",
                                            message = "Connection refused with token=secret123",
                                        ),
                                    )
                                },
                                NamedReadinessCheck("exploding") {
                                    error("unexpected boom")
                                },
                            ),
                            ),
                    )
                }

                val response = client.get("/readyz")
                response.status shouldBe HttpStatusCode.ServiceUnavailable
                val raw = response.bodyAsText()
                raw shouldNotContain "secret123"
                raw shouldNotContain "unexpected boom"

                val body = MiruJson.decodeFromString<ReadinessResponse>(raw)
                body.status shouldBe "not_ready"
                body.checks["database"]?.status shouldBe "healthy"
                body.checks["plex"]?.status shouldBe "unhealthy"
                body.checks["exploding"]?.status shouldBe "unhealthy"
            }
        }

        test("serves OpenAPI 3.1 specification at /api/v1/openapi.yaml") {
            testApplication {
                application {
                    miruModule(config = testConfig)
                }

                val response = client.get("/api/v1/openapi.yaml")
                response.status shouldBe HttpStatusCode.OK
                response.contentType()?.withoutParameters().toString() shouldBe "application/yaml"
                val yaml = response.bodyAsText()
                yaml shouldContain "openapi: 3.1.0"
                yaml shouldContain "/healthz:"
                yaml shouldContain "/readyz:"
                yaml shouldContain "ProblemDetails:"
            }
        }

        test("real-time pipeline starts with the application and stops on shutdown") {
            val realtime =
                object : RealtimeLifecycle {
                    val started = AtomicInteger()
                    val stopped = AtomicInteger()

                    override fun start() {
                        started.incrementAndGet()
                    }

                    override suspend fun stop() {
                        stopped.incrementAndGet()
                    }
                }

            testApplication {
                application {
                    miruModule(
                        config = testConfig,
                        serverOptions =
                            HttpServerOptions(
                            appVersion = "0.1.0-test",
                            realtime = realtime,
                            ),
                    )
                }

                client.get("/healthz").status shouldBe HttpStatusCode.OK
                realtime.started.get() shouldBe 1
                realtime.stopped.get() shouldBe 0
            }

            realtime.started.get() shouldBe 1
            realtime.stopped.get() shouldBe 1
        }

        test("resolveAppVersion prioritizes miru.version, then MIRU_BUILD_VERSION, then MIRU_VERSION, then manifest, then dev") {
            resolveAppVersion(
                systemPropertyVersion = " 3.0.0 ",
                buildVersion = "2.6.1",
                envVersion = "2.2.1",
                manifestVersion = "0.9.0",
            ) shouldBe "3.0.0"
            resolveAppVersion(
                systemPropertyVersion = "   ",
                buildVersion = " 2.6.1 ",
                envVersion = "2.2.1",
                manifestVersion = "0.9.0",
            ) shouldBe "2.6.1"
            resolveAppVersion(
                buildVersion = "   ",
                envVersion = " 1.2.3 ",
                manifestVersion = "0.9.0",
            ) shouldBe "1.2.3"
            resolveAppVersion(envVersion = "   ", manifestVersion = " 0.9.0 ") shouldBe "0.9.0"
            resolveAppVersion(envVersion = null, manifestVersion = "0.9.0") shouldBe "0.9.0"
            resolveAppVersion(envVersion = null, manifestVersion = "  ") shouldBe "dev"
            resolveAppVersion(envVersion = null, manifestVersion = null) shouldBe "dev"
            resolveAppVersion().isNotBlank() shouldBe true
        }

        test("HTTP compression gzips large API responses while leaving SSE streams and image payloads uncompressed") {
            val dir = Files.createTempDirectory("miru-compression-test-")
            val dbPath = dir.resolve("comp.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val userRepo = ExposedUserRepository(handle)
                val authService =
                    AuthService(
                        accountRepository = ExposedAuthAccountRepository(handle),
                        sessionRepository = ExposedAuthSessionRepository(handle),
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = userRepo,
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = AuthConfig(mode = AuthMode.NONE),
                    )
                val streamsService =
                    StreamsAndUsersService(
                        activeSessionRepository = ExposedActiveSessionRepository(handle),
                        userRepository = userRepo,
                        playbackHistoryRepository = ExposedPlaybackHistoryRepository(handle),
                    )
                val largeImageBytes = ByteArray(2048) { idx -> (idx % 251).toByte() }

                testApplication {
                    application {
                        miruModule(
                            config = testConfig,
                            auth = AuthRouteDeps(authService = authService),
                            streaming = StreamingRouteDeps(streamsAndUsersService = streamsService),
                        )
                        routing {
                            get("/api/v1/test-image") {
                                call.respondBytes(
                                    bytes = largeImageBytes,
                                    contentType = io.ktor.http.ContentType.Image.PNG,
                                    status = HttpStatusCode.OK,
                                )
                            }
                        }
                    }

                    val openapiCompressed =
                        client.get("/api/v1/openapi.yaml") {
                            header(HttpHeaders.AcceptEncoding, "gzip")
                        }
                    openapiCompressed.status shouldBe HttpStatusCode.OK
                    openapiCompressed.headers[HttpHeaders.ContentEncoding] shouldBe "gzip"
                    val gunzipped =
                        GZIPInputStream(ByteArrayInputStream(openapiCompressed.bodyAsBytes()))
                            .bufferedReader()
                            .use { it.readText() }
                    gunzipped shouldContain "openapi: 3.1.0"

                    val imageResp =
                        client.get("/api/v1/test-image") {
                            header(HttpHeaders.AcceptEncoding, "gzip, deflate")
                        }
                    imageResp.status shouldBe HttpStatusCode.OK
                    imageResp.headers[HttpHeaders.ContentEncoding].shouldBeNull()
                    imageResp.bodyAsBytes() shouldBe largeImageBytes

                    withTimeout(5_000L) {
                        client
                            .prepareGet("/api/v1/streams/events") {
                                header(HttpHeaders.AcceptEncoding, "gzip, deflate")
                            }.execute { response ->
                                response.status shouldBe HttpStatusCode.OK
                                response.headers[HttpHeaders.ContentEncoding].shouldBeNull()
                                val channel = response.bodyAsChannel()
                                val firstLine = channel.readLine()
                                firstLine shouldBe "event: snapshot"
                            }
                    }
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("GET /api/v1/admin/system/update enforces ADMIN RBAC and returns release update status") {
            val dir = Files.createTempDirectory("miru-system-update-test-")
            val dbPath = dir.resolve("update.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val releaseClient =
                createReleaseCheckHttpClient(
                    engine =
                        MockEngine {
                            respond(
                                content =
                                    """
                                    {
                                      "tag_name": "v1.7.0",
                                      "name": "Miru v1.7.0",
                                      "body": "## What's New\n- Release badge",
                                      "html_url": "https://github.com/hononeko/miru/releases/tag/v1.7.0",
                                      "published_at": "2026-11-30T12:00:00Z",
                                      "draft": false,
                                      "prerelease": false
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        },
                )
            try {
                val localAuthConfig =
                    AuthConfig(
                        mode = AuthMode.LOCAL,
                        sessionSecret = "system-routes-test-session-secret-32c",
                    )
                val authService =
                    AuthService(
                        accountRepository = ExposedAuthAccountRepository(handle),
                        sessionRepository = ExposedAuthSessionRepository(handle),
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = localAuthConfig,
                    )
                val (adminKey, userKey) =
                    runBlocking {
                        val admin = authService.setupInitialAdmin("admin", "AdminPassword123!").shouldBeRight()
                        val viewer = authService.createAccount("viewer", "ViewerPassword123!", role = MiruRole.USER).shouldBeRight()
                        val aKey =
                            authService
                                .createApiKey(admin.principal.accountId, "admin-key", role = MiruRole.ADMIN)
                                .shouldBeRight()
                                .rawKey
                        val uKey =
                            authService
                                .createApiKey(viewer.account.id, "viewer-key", role = MiruRole.USER)
                                .shouldBeRight()
                                .rawKey
                        aKey to uKey
                    }
                val releaseService =
                    ReleaseCheckService(
                        currentVersion = "1.6.0",
                        enabled = true,
                        httpClientProvider = { releaseClient },
                    )
                runBlocking {
                    releaseService.refreshUpdateStatus(force = true).shouldBeRight()
                }
                val localConfig = testConfig.copy(auth = localAuthConfig)

                testApplication {
                    application {
                        miruModule(
                            config = localConfig,
                            serverOptions = HttpServerOptions(appVersion = "1.6.0"),
                            auth = AuthRouteDeps(authService = authService),
                            operations = OperationsRouteDeps(releaseCheckService = releaseService),
                        )
                    }

                    val unauth = client.get("/api/v1/admin/system/update")
                    unauth.status shouldBe HttpStatusCode.Unauthorized
                    unauth.contentType()?.withoutParameters().toString() shouldBe "application/problem+json"

                    val forbidden =
                        client.get("/api/v1/admin/system/update") {
                            header("X-Api-Key", userKey)
                        }
                    forbidden.status shouldBe HttpStatusCode.Forbidden
                    forbidden.contentType()?.withoutParameters().toString() shouldBe "application/problem+json"

                    val ok =
                        client.get("/api/v1/admin/system/update") {
                            header("X-Api-Key", adminKey)
                        }
                    ok.status shouldBe HttpStatusCode.OK
                    ok.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    val body = MiruJson.decodeFromString<SystemUpdateStatusResponse>(ok.bodyAsText())
                    body.currentVersion shouldBe "1.6.0"
                    body.updateAvailable shouldBe true
                    val release = body.latestRelease.shouldNotBeNull()
                    release.version shouldBe "1.7.0"
                    release.tagName shouldBe "v1.7.0"
                    release.name shouldBe "Miru v1.7.0"
                    release.htmlUrl shouldBe "https://github.com/hononeko/miru/releases/tag/v1.7.0"
                }
            } finally {
                releaseClient.close()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("GET /api/v1/system/capabilities requires auth and returns non-sensitive feature flags with no-store") {
            val dir = Files.createTempDirectory("miru-system-capabilities-test-")
            val dbPath = dir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val localAuthConfig =
                    AuthConfig(
                        mode = AuthMode.LOCAL,
                        sessionSecret = "system-capabilities-test-secret-32c!",
                    )
                val authService =
                    AuthService(
                        accountRepository = ExposedAuthAccountRepository(handle),
                        sessionRepository = ExposedAuthSessionRepository(handle),
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = localAuthConfig,
                    )
                val (adminKey, userKey) =
                    runBlocking {
                        val admin = authService.setupInitialAdmin("admin", "AdminPassword123!").shouldBeRight()
                        val viewer = authService.createAccount("viewer", "ViewerPassword123!", role = MiruRole.USER).shouldBeRight()
                        val aKey =
                            authService
                                .createApiKey(admin.principal.accountId, "admin-key", role = MiruRole.ADMIN)
                                .shouldBeRight()
                                .rawKey
                        val uKey =
                            authService
                                .createApiKey(viewer.account.id, "viewer-key", role = MiruRole.USER)
                                .shouldBeRight()
                                .rawKey
                        aKey to uKey
                    }

                // 1. Defaults: both optional features are false
                testApplication {
                    application {
                        miruModule(
                            config = testConfig.copy(auth = localAuthConfig),
                            auth = AuthRouteDeps(authService = authService),
                        )
                    }

                    val unauth = client.get("/api/v1/system/capabilities")
                    unauth.status shouldBe HttpStatusCode.Unauthorized
                    unauth.contentType()?.withoutParameters().toString() shouldBe "application/problem+json"

                    for (key in listOf(userKey, adminKey)) {
                        val ok =
                            client.get("/api/v1/system/capabilities") {
                                header("X-Api-Key", key)
                            }
                        ok.status shouldBe HttpStatusCode.OK
                        ok.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                        val body = MiruJson.decodeFromString<SystemCapabilitiesResponse>(ok.bodyAsText())
                        body.features.seerrIntegration shouldBe false
                        body.features.tautulliCompatApi shouldBe false
                    }
                }

                // 2. Enabled flags reflected accurately
                testApplication {
                    application {
                        miruModule(
                            config =
                                testConfig.copy(
                                    auth = localAuthConfig,
                                    tautulliCompat = TautulliCompatConfig(enabled = true),
                                    integrations = IntegrationsConfig(seerr = SeerrIntegrationConfig(enabled = true)),
                                ),
                            auth = AuthRouteDeps(authService = authService),
                        )
                    }

                    val ok =
                        client.get("/api/v1/system/capabilities") {
                            header("X-Api-Key", userKey)
                        }
                    ok.status shouldBe HttpStatusCode.OK
                    ok.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    val body = MiruJson.decodeFromString<SystemCapabilitiesResponse>(ok.bodyAsText())
                    body.features.seerrIntegration shouldBe true
                    body.features.tautulliCompatApi shouldBe true
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
