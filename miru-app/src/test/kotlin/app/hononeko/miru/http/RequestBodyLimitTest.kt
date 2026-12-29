package app.hononeko.miru.http

import app.hononeko.miru.DEFAULT_JSON_BODY_LIMIT_BYTES
import app.hononeko.miru.MiruJson
import app.hononeko.miru.artwork.AvatarImageValidator
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthRateLimiter
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.AuthRateLimitConfig
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.port.CreateTautulliUploadResponse
import app.hononeko.miru.importer.port.TautulliImportReport
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedGuardrailRuleRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedStreamTerminationAuditRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookDeliveryRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookTargetRepository
import app.hononeko.miru.adapter.plex.PlexMediaServerAdapter
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.service.StreamControlService
import app.hononeko.miru.service.WebhookService
import app.hononeko.miru.webhook.delivery.WebhookDispatcher
import app.hononeko.miru.webhook.delivery.createWebhookHttpClient
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.OperationsRouteDeps
import app.hononeko.miru.runtime.StreamingRouteDeps

private const val TEST_SESSION_SECRET = "body-limit-test-session-signing-secret-32"
private const val TEST_ENCRYPTION_KEY = "body-limit-test-encryption-key-32-chars!"
private const val AVATAR_TEST_BYTES = 100 * 1024
private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

private class BodyLimitHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val appConfig: AppConfig,
    val authService: AuthService,
    val webhookService: WebhookService,
    val streamControlService: StreamControlService,
    val importerService: TautulliImporterService,
    private val webhookScope: CoroutineScope,
    private val webhookHttpClient: HttpClient,
    private val plexHttpClient: HttpClient,
) : AutoCloseable {
    override fun close() {
        webhookScope.cancel()
        webhookHttpClient.close()
        plexHttpClient.close()
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createBodyLimitHarness(): BodyLimitHarness {
    val dir = Files.createTempDirectory("miru-body-limit-test-")
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val authConfig =
        AuthConfig(
            mode = AuthMode.LOCAL,
            sessionSecret = TEST_SESSION_SECRET,
            rateLimit =
                AuthRateLimitConfig(
                    loginMaxPerIp = 100,
                    loginMaxFailuresPerAccount = 100,
                    setupMaxPerIp = 100,
                ),
        )
    val userRepo = ExposedUserRepository(handle)
    val historyRepo = ExposedPlaybackHistoryRepository(handle)
    val serverRepo = ExposedMediaServerRepository(handle)
    val accountRepo = ExposedAuthAccountRepository(handle)
    val authService =
        AuthService(
            accountRepository = accountRepo,
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = userRepo,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = authConfig,
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth = authConfig,
            security = SecurityConfig(encryptionKey = TEST_ENCRYPTION_KEY),
        )
    val webhookScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val webhookClient = createWebhookHttpClient(MockEngine { respond("ok", HttpStatusCode.OK) })
    val dispatcher =
        WebhookDispatcher(
            httpClientProvider = { webhookClient },
            deliveryRepository = ExposedWebhookDeliveryRepository(handle),
            encryptionKey = TEST_ENCRYPTION_KEY,
            appVersion = "test",
            scope = webhookScope,
        )
    val webhookService =
        WebhookService(
            targetRepository = ExposedWebhookTargetRepository(handle),
            deliveryRepository = ExposedWebhookDeliveryRepository(handle),
            dispatcher = dispatcher,
            encryptionKey = TEST_ENCRYPTION_KEY,
        )
    val plexClient = createPlexHttpClient(MockEngine { respond("", HttpStatusCode.OK) })
    val streamControlService =
        StreamControlService(
            adapter = PlexMediaServerAdapter(PlexConfig(baseUrl = "http://plex.local:32400", token = "test-plex-token"), plexClient),
            activeSessionRepository = ExposedActiveSessionRepository(handle),
            userRepository = userRepo,
            guardrailRuleRepository = ExposedGuardrailRuleRepository(handle),
            auditRepository = ExposedStreamTerminationAuditRepository(handle),
            guardrailsConfig = appConfig.guardrails,
            authAccountRepository = accountRepo,
        )
    val importerService =
        TautulliImporterService(
            importPort =
                MiruCanonicalHistoryImportPort(
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    playbackHistoryRepository = historyRepo,
                ),
        )
    return BodyLimitHarness(
        tempDir = dir,
        dbHandle = handle,
        appConfig = appConfig,
        authService = authService,
        webhookService = webhookService,
        streamControlService = streamControlService,
        importerService = importerService,
        webhookScope = webhookScope,
        webhookHttpClient = webhookClient,
        plexHttpClient = plexClient,
    )
}

private fun ApplicationTestBuilder.setupApp(
    harness: BodyLimitHarness,
    jsonMaxBodyBytes: Long = DEFAULT_JSON_BODY_LIMIT_BYTES,
    tautulliMaxUploadBytes: Long = MAX_TAUTULLI_UPLOAD_BYTES,
) {
    application {
        miruModule(
            config = harness.appConfig,
            serverOptions = HttpServerOptions(jsonMaxBodyBytes = jsonMaxBodyBytes),
            auth =
                AuthRouteDeps(
                authService = harness.authService,
                authRateLimiter = AuthRateLimiter(harness.appConfig.auth.rateLimit),
                ),
            streaming = StreamingRouteDeps(streamControlService = harness.streamControlService),
            operations =
                OperationsRouteDeps(
                webhookService = harness.webhookService,
                tautulliImporterService = harness.importerService,
                tautulliMaxUploadBytes = tautulliMaxUploadBytes,
                ),
        )
    }
}

/**
 * Pads a valid JSON object string with trailing spaces before the closing brace so its UTF-8
 * encoding is exactly [targetBytes].
 */
private fun paddedJsonObject(
    baseJson: String,
    targetBytes: Int,
): ByteArray {
    val trimmed = baseJson.trim()
    require(trimmed.endsWith("}")) { "Expected JSON object ending with '}'" }
    val raw = trimmed.toByteArray(Charsets.UTF_8)
    val padCount = targetBytes - raw.size
    require(padCount >= 0) { "Base JSON (${raw.size} bytes) already exceeds target $targetBytes bytes" }
    val padded = trimmed.dropLast(1) + " ".repeat(padCount) + "}"
    return padded.toByteArray(Charsets.UTF_8).also {
        require(it.size == targetBytes)
    }
}

private fun pngBytes(size: Int): ByteArray = PNG_MAGIC + ByteArray(size - PNG_MAGIC.size) { (it + 1).toByte() }

private fun HttpRequestBuilder.jsonBytesBody(
    bytes: ByteArray,
    declareLength: Boolean,
) {
    contentType(ContentType.Application.Json)
    if (declareLength) {
        setBody(bytes)
    } else {
        setBody(ByteReadChannel(bytes))
    }
}

private suspend fun HttpResponse.assertPayloadTooLargeProblem(expectedDetailFragment: String) {
    val problem = shouldBeProblem(status = HttpStatusCode.PayloadTooLarge)
    problem.type shouldBe "https://miru.hononeko.app/errors/payload-too-large"
    problem.title shouldBe "Payload Too Large"
    problem.detail shouldContain expectedDetailFragment
    problem.errors.shouldBeNull()
}

private fun createLargeTautulliDbBytes(
    tempDir: Path,
    minBytes: Int,
): ByteArray {
    val dbFile = tempDir.resolve("large-tautulli.db")
    DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate("CREATE TABLE users (user_id INTEGER, username TEXT, friendly_name TEXT)")
            stmt.executeUpdate(
                "CREATE TABLE session_history (id INTEGER PRIMARY KEY, reference_id INTEGER, started INTEGER, stopped INTEGER, " +
                    "rating_key TEXT, user_id INTEGER, user TEXT, paused_counter INTEGER, view_offset INTEGER, media_type TEXT)",
            )
            stmt.executeUpdate("CREATE TABLE session_history_metadata (id INTEGER PRIMARY KEY, title TEXT, duration INTEGER)")
            stmt.executeUpdate("CREATE TABLE session_history_media_info (id INTEGER PRIMARY KEY, transcode_decision TEXT)")
            stmt.executeUpdate("INSERT INTO users VALUES (1, 'alice', 'Alice')")
            var id = 1
            while (Files.size(dbFile) < minBytes) {
                val started = 1_700_000_000L + id * 100L
                val stopped = started + 1800L
                val paddingTitle = "Dune Part $id " + "x".repeat(512)
                stmt.executeUpdate(
                    "INSERT INTO session_history VALUES ($id, ${100 + id}, $started, $stopped, 'rk-$id', 1, 'alice', 0, 1700, 'movie')",
                )
                stmt.executeUpdate("INSERT INTO session_history_metadata VALUES ($id, '$paddingTitle', 1800)")
                stmt.executeUpdate("INSERT INTO session_history_media_info VALUES ($id, 'direct play')")
                id++
            }
        }
    }
    return Files.readAllBytes(dbFile).also { require(it.size >= minBytes) }
}

class RequestBodyLimitTest :
    FunSpec({
        test("POST /api/v1/auth/setup accepts exact 64 KiB JSON body and rejects 64 KiB + 1 with 413") {
            val limit = DEFAULT_JSON_BODY_LIMIT_BYTES.toInt()
            val setupPayload = """{"username":"admin","password":"Admin-password-1234"}"""

            // Oversized (both declared Content-Length and chunked stream without Content-Length) returns 413
            for (declareLength in listOf(true, false)) {
                createBodyLimitHarness().use { harness ->
                    testApplication {
                        setupApp(harness)
                        val resp =
                            client.post("/api/v1/auth/setup") {
                                jsonBytesBody(paddedJsonObject(setupPayload, limit + 1), declareLength = declareLength)
                            }
                        resp.assertPayloadTooLargeProblem("64 KiB")
                    }
                }
            }

            // Exact 64 KiB passes RequestBodyLimit and creates the initial admin
            createBodyLimitHarness().use { harness ->
                testApplication {
                    setupApp(harness)
                    val exactResp =
                        client.post("/api/v1/auth/setup") {
                            jsonBytesBody(paddedJsonObject(setupPayload, limit), declareLength = true)
                        }
                    exactResp.shouldHaveStatus(HttpStatusCode.Created)
                }
            }
        }

        test("POST /api/v1/auth/login accepts exact 64 KiB JSON body and rejects 64 KiB + 1 with 413") {
            val limit = DEFAULT_JSON_BODY_LIMIT_BYTES.toInt()
            val loginPayload = """{"username":"admin","password":"Admin-password-1234"}"""

            createBodyLimitHarness().use { harness ->
                harness.authService.setupInitialAdmin("admin", "Admin-password-1234").shouldBeRight()
                testApplication {
                    setupApp(harness)

                    val exactResp =
                        client.post("/api/v1/auth/login") {
                            jsonBytesBody(paddedJsonObject(loginPayload, limit), declareLength = true)
                        }
                    exactResp.shouldHaveStatus(HttpStatusCode.OK)

                    for (declareLength in listOf(true, false)) {
                        val oversizedResp =
                            client.post("/api/v1/auth/login") {
                                jsonBytesBody(paddedJsonObject(loginPayload, limit + 1), declareLength = declareLength)
                            }
                        oversizedResp.assertPayloadTooLargeProblem("64 KiB")
                    }
                }
            }
        }

        test("authenticated JSON and text endpoints accept up to 64 KiB and reject 64 KiB + 1 with 413") {
            val limit = DEFAULT_JSON_BODY_LIMIT_BYTES.toInt()
            createBodyLimitHarness().use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-password-1234").shouldBeRight()
                val adminKey =
                    harness.authService
                        .createApiKey(accountId = admin.principal.accountId, name = "admin-key", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey

                val profileJson = """{"displayName":"Admin User"}"""
                val webhookJson =
                    """{"name":"Discord","url":"https://192.168.1.50/hook","subscribedEvents":["transcode.started"]}"""
                val terminateJson = """{"reason":"Too large"}"""

                testApplication {
                    setupApp(harness)

                    // Exact 64 KiB accepted on authenticated profile & webhook JSON endpoints
                    client
                        .patch("/api/v1/auth/me/profile") {
                            header("X-Api-Key", adminKey)
                            jsonBytesBody(paddedJsonObject(profileJson, limit), declareLength = true)
                        }.shouldHaveStatus(HttpStatusCode.OK)

                    client
                        .post("/api/v1/admin/webhooks") {
                            header("X-Api-Key", adminKey)
                            jsonBytesBody(paddedJsonObject(webhookJson, limit), declareLength = true)
                        }.shouldHaveStatus(HttpStatusCode.Created)

                    // 64 KiB + 1 rejected (declared and streamed) on JSON endpoints
                    for (declareLength in listOf(true, false)) {
                        client
                            .patch("/api/v1/auth/me/profile") {
                                header("X-Api-Key", adminKey)
                                jsonBytesBody(paddedJsonObject(profileJson, limit + 1), declareLength = declareLength)
                            }.assertPayloadTooLargeProblem("64 KiB")

                        client
                            .post("/api/v1/admin/webhooks") {
                                header("X-Api-Key", adminKey)
                                jsonBytesBody(paddedJsonObject(webhookJson, limit + 1), declareLength = declareLength)
                            }.assertPayloadTooLargeProblem("64 KiB")

                        // Streamed receiveText() endpoint also maps PayloadTooLargeException directly to 413
                        client
                            .post("/api/v1/streams/session-1/terminate") {
                                header("X-Api-Key", adminKey)
                                jsonBytesBody(paddedJsonObject(terminateJson, limit + 1), declareLength = declareLength)
                            }.assertPayloadTooLargeProblem("64 KiB")
                    }
                }
            }
        }

        test("avatar PUT endpoints keep their 512 KiB bound and 413 errors.avatar contract, while similar paths stay 64 KiB-bounded") {
            createBodyLimitHarness().use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-password-1234").shouldBeRight()
                val adminKey =
                    harness.authService
                        .createApiKey(accountId = admin.principal.accountId, name = "admin-key", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey
                val member =
                    harness.authService
                        .createAccount("member", "Member-password-1234", role = MiruRole.USER)
                        .shouldBeRight()

                testApplication {
                    setupApp(harness)

                    val mediumPng = pngBytes(AVATAR_TEST_BYTES) // > 64 KiB, < 512 KiB
                    val maxPng = pngBytes(AvatarImageValidator.MAX_AVATAR_BYTES)
                    val tooBigPng = pngBytes(AvatarImageValidator.MAX_AVATAR_BYTES + 1)

                    for (avatarPath in listOf("/api/v1/auth/me/avatar", "/api/v1/admin/accounts/${member.account.id}/avatar")) {
                        client
                            .put(avatarPath) {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Image.PNG)
                                setBody(mediumPng)
                            }.shouldHaveStatus(HttpStatusCode.OK)

                        client
                            .put(avatarPath) {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Image.PNG)
                                setBody(maxPng)
                            }.shouldHaveStatus(HttpStatusCode.OK)

                        for (declareLength in listOf(true, false)) {
                            client
                                .put(avatarPath) {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Image.PNG)
                                    if (declareLength) setBody(tooBigPng) else setBody(ByteReadChannel(tooBigPng))
                                }.shouldBeProblem(status = HttpStatusCode.PayloadTooLarge, field = "avatar")
                        }
                    }

                    // Matched non-PUT route stays capped at 64 KiB; unmatched paths return 404 without reading the body
                    val oversizedJson = ByteArray(DEFAULT_JSON_BODY_LIMIT_BYTES.toInt() + 1) { ' '.code.toByte() }
                    for (path in listOf(
                        "/api/v1/admin/accounts/avatar",
                        "/api/v1/admin/accounts//avatar",
                        "/api/v1/admin/accounts/a/b/avatar",
                    )
                    ) {
                        client
                            .put(path) {
                                header("X-Api-Key", adminKey)
                                setBody(oversizedJson)
                            }.status shouldBe HttpStatusCode.NotFound
                    }
                    client
                        .delete("/api/v1/auth/me/avatar") {
                            header("X-Api-Key", adminKey)
                            setBody(oversizedJson)
                        }.assertPayloadTooLargeProblem("64 KiB")
                }
            }
        }

        test("Tautulli import accepts valid SQLite uploads larger than 64 KiB and preserves its detailed 413 message") {
            createBodyLimitHarness().use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-password-1234").shouldBeRight()
                val adminKey =
                    harness.authService
                        .createApiKey(accountId = admin.principal.accountId, name = "admin-key", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey
                val largeDbBytes = createLargeTautulliDbBytes(harness.tempDir, minBytes = 96 * 1024)
                val fileHeaders =
                    Headers.build {
                        val disposition = listOf("form-data", "name=\"file\"", "filename=\"tautulli.db\"").joinToString("; ")
                        append(HttpHeaders.ContentDisposition, disposition)
                    }

                // > 64 KiB upload succeeds under default limits
                testApplication {
                    setupApp(harness)
                    val okResp =
                        client.post("/api/v1/admin/imports/tautulli?dryRun=true") {
                            header("X-Api-Key", adminKey)
                            setBody(MultiPartFormDataContent(formData { append("file", largeDbBytes, fileHeaders) }))
                        }
                    okResp.shouldHaveStatus(HttpStatusCode.OK)
                    MiruJson.decodeFromString<TautulliImportReport>(okResp.bodyAsText()).dryRun shouldBe true
                }

                // Default 256 MiB + 16 MiB multipart cap rejects declared oversized Content-Length immediately without buffering
                testApplication {
                    setupApp(harness)
                    val overDefaultLimit = MAX_TAUTULLI_UPLOAD_BYTES + MULTIPART_OVERHEAD_BYTES + 1L
                    val problemResp =
                        client.post("/api/v1/admin/imports/tautulli?dryRun=true") {
                            header("X-Api-Key", adminKey)
                            setBody(
                                object : io.ktor.http.content.OutgoingContent.WriteChannelContent() {
                                    override val contentType: ContentType = ContentType.MultiPart.FormData
                                    override val contentLength: Long = overDefaultLimit

                                    override suspend fun writeTo(channel: io.ktor.utils.io.ByteWriteChannel) = Unit
                                },
                            )
                        }
                    val problem = problemResp.shouldBeProblem(status = HttpStatusCode.PayloadTooLarge, field = "file")
                    problem.detail shouldContain "256 MiB"
                }

                // > tautulliMaxUploadBytes + 16 MiB hits RequestBodyLimit and preserves the detailed Tautulli 413 message
                testApplication {
                    setupApp(harness, tautulliMaxUploadBytes = 1024L)
                    val oversizedBytes = ByteArray(17 * 1024 * 1024) { 3 }
                    val problemResp =
                        client.post("/api/v1/admin/imports/tautulli?dryRun=true") {
                            header("X-Api-Key", adminKey)
                            setBody(MultiPartFormDataContent(formData { append("file", oversizedBytes, fileHeaders) }))
                        }
                    val problem = problemResp.shouldBeProblem(status = HttpStatusCode.PayloadTooLarge, field = "file")
                    problem.detail shouldContain "1 KiB"
                    problem.detail shouldContain "VACUUM"
                }
            }
        }

        test("respects custom jsonMaxBodyBytes override and finds nested PayloadTooLargeException causes") {
            createBodyLimitHarness().use { harness ->
                testApplication {
                    setupApp(harness, jsonMaxBodyBytes = 512L)
                    val oversizedResp =
                        client.post("/api/v1/auth/setup") {
                            jsonBytesBody(
                                paddedJsonObject("""{"username":"admin","password":"Admin-password-1234"}""", 513),
                                declareLength = true,
                            )
                        }
                    oversizedResp.assertPayloadTooLargeProblem("512 bytes")
                }

                testApplication {
                    application {
                        miruModule(config = harness.appConfig)
                        routing {
                            get("/test/wrapped-payload-too-large") {
                                throw BadRequestException(
                                    "wrapped",
                                    PayloadTooLargeException(DEFAULT_JSON_BODY_LIMIT_BYTES),
                                )
                            }
                            post("/test/streamed-length") {
                                call.request.contentLength().shouldBeNull()
                                val text = call.receiveText()
                                call.respondEither(arrow.core.Either.Right(mapOf("size" to text.length)))
                            }
                        }
                    }
                    client.get("/test/wrapped-payload-too-large").assertPayloadTooLargeProblem("64 KiB")
                    client
                        .post("/test/streamed-length") {
                            jsonBytesBody(
                                paddedJsonObject("""{"ok":true}""", DEFAULT_JSON_BODY_LIMIT_BYTES.toInt()),
                                declareLength = false,
                            )
                        }.shouldHaveStatus(HttpStatusCode.OK)
                }
            }
        }

        test("chunked Tautulli PUT chunks allow 8 MiB + 64 KiB while JSON import sub-endpoints stay capped at 64 KiB") {
            createBodyLimitHarness().use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-password-1234").shouldBeRight()
                val adminKey =
                    harness.authService
                        .createApiKey(accountId = admin.principal.accountId, name = "admin-key", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey

                testApplication {
                    setupApp(harness)

                    val createJson = """{"fileName":"tautulli.db","contentEncoding":"identity"}"""
                    val createResp =
                        client.post("/api/v1/admin/imports/tautulli/uploads") {
                            header("X-Api-Key", adminKey)
                            jsonBytesBody(paddedJsonObject(createJson, DEFAULT_JSON_BODY_LIMIT_BYTES.toInt()), declareLength = true)
                        }
                    createResp.shouldHaveStatus(HttpStatusCode.Created)
                    val upload = MiruJson.decodeFromString<CreateTautulliUploadResponse>(createResp.bodyAsText())

                    // JSON sub-endpoints remain capped at 64 KiB
                    val overJsonLimit = DEFAULT_JSON_BODY_LIMIT_BYTES.toInt() + 1
                    client
                        .post("/api/v1/admin/imports/tautulli/uploads") {
                            header("X-Api-Key", adminKey)
                            jsonBytesBody(paddedJsonObject(createJson, overJsonLimit), declareLength = true)
                        }.assertPayloadTooLargeProblem("64 KiB")
                    client
                        .post("/api/v1/admin/imports/tautulli/uploads/${upload.uploadId}/finalize") {
                            header("X-Api-Key", adminKey)
                            jsonBytesBody(paddedJsonObject("""{}""", overJsonLimit), declareLength = true)
                        }.assertPayloadTooLargeProblem("64 KiB")
                    client
                        .post("/api/v1/admin/imports/tautulli/uploads/${upload.uploadId}/run") {
                            header("X-Api-Key", adminKey)
                            jsonBytesBody(paddedJsonObject("""{"dryRun":true}""", overJsonLimit), declareLength = true)
                        }.assertPayloadTooLargeProblem("64 KiB")

                    // Unmatched PUT path returns 404 without reading the body
                    client
                        .put("/api/v1/admin/imports/tautulli/uploads/${upload.uploadId}/other/0") {
                            header("X-Api-Key", adminKey)
                            setBody(ByteArray(overJsonLimit) { 1 })
                        }.status shouldBe HttpStatusCode.NotFound

                    // Chunk > 64 KiB and <= 8 MiB succeeds
                    val mediumChunk = ByteArray(128 * 1024) { 1 }
                    client
                        .put("/api/v1/admin/imports/tautulli/uploads/${upload.uploadId}/chunks/0") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.OctetStream)
                            setBody(mediumChunk)
                        }.shouldHaveStatus(HttpStatusCode.OK)

                    // Chunk = 8 MiB + 1 passes RequestBodyLimit (8 MiB + 64 KiB) and hits manager's 8 MiB limit
                    val overMaxChunk = ByteArray(TautulliImportJobManager.MAX_CHUNK_BYTES.toInt() + 1) { 2 }
                    client
                        .put("/api/v1/admin/imports/tautulli/uploads/${upload.uploadId}/chunks/1") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.OctetStream)
                            setBody(overMaxChunk)
                        }.shouldBeProblem(status = HttpStatusCode.PayloadTooLarge, field = "chunk")

                    // Chunk > 8 MiB + 64 KiB is stopped immediately by RequestBodyLimit
                    val overBodyLimit = ByteArray(TautulliImportJobManager.MAX_CHUNK_BYTES.toInt() + 64 * 1024 + 1) { 3 }
                    client
                        .put("/api/v1/admin/imports/tautulli/uploads/${upload.uploadId}/chunks/1") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.OctetStream)
                            setBody(overBodyLimit)
                        }.assertPayloadTooLargeProblem("KiB")
                }
            }
        }

        test("routeBodyLimit overrides default body cap declaratively per route without hardcoded path matching") {
            createBodyLimitHarness().use { harness ->
                testApplication {
                    application {
                        miruModule(config = harness.appConfig, serverOptions = HttpServerOptions(jsonMaxBodyBytes = 128L))
                        routing {
                            routeBodyLimit(
                                maxBytes = 1024L,
                                onPayloadTooLarge = {
                                    app.hononeko.miru.domain.error.MiruError.PayloadTooLarge(
                                        maxBytes = 1024L,
                                        field = "payload",
                                        message = "Custom route payload limit exceeded",
                                    )
                                },
                            ) {
                                post("/test/custom-limit/{bucket}/upload") {
                                    val body = call.receiveText()
                                    call.respondEither(arrow.core.Either.Right(mapOf("length" to body.length)))
                                }
                            }
                            post("/test/custom-limit/default/upload") {
                                val body = call.receiveText()
                                call.respondEither(arrow.core.Either.Right(mapOf("length" to body.length)))
                            }
                            post("/test/default-limit") {
                                val body = call.receiveText()
                                call.respondEither(arrow.core.Either.Right(mapOf("length" to body.length)))
                            }
                        }
                    }

                    // Route with routeBodyLimit accepts > 128 bytes up to 1024 bytes
                    client
                        .post("/test/custom-limit/alpha/upload") {
                            setBody("a".repeat(512))
                        }.shouldHaveStatus(HttpStatusCode.OK)

                    // Exceeding routeBodyLimit uses route's custom 413 error formatter
                    val customTooLarge =
                        client
                            .post("/test/custom-limit/alpha/upload") {
                                setBody("a".repeat(1025))
                            }.shouldBeProblem(status = HttpStatusCode.PayloadTooLarge, field = "payload")
                    customTooLarge.detail shouldContain "Custom route payload limit exceeded"

                    // Constant default-limit sibling is never shadowed by the parameterized routeBodyLimit route
                    client
                        .post("/test/custom-limit/default/upload") {
                            setBody("a".repeat(129))
                        }.assertPayloadTooLargeProblem("128 bytes")
                    client
                        .post("/test/custom-limit/default/upload") {
                            setBody("a".repeat(128))
                        }.shouldHaveStatus(HttpStatusCode.OK)

                    // Empty parameter segment does not match routeBodyLimit and returns 404
                    client
                        .post("/test/custom-limit//upload") {
                            setBody("a".repeat(200))
                        }.status shouldBe HttpStatusCode.NotFound

                    // Default route stays bounded at 128 bytes
                    client
                        .post("/test/default-limit") {
                            setBody("a".repeat(129))
                        }.assertPayloadTooLargeProblem("128 bytes")
                }
            }
        }

        test("already-handled 401/403/CSRF requests with oversized Content-Length do not trigger 413 or double-logging") {
            createBodyLimitHarness().use { harness ->
                harness.authService.setupInitialAdmin("admin", "Admin-password-1234").shouldBeRight()
                val member =
                    harness.authService
                        .createAccount("member", "Member-password-1234", role = MiruRole.USER)
                        .shouldBeRight()
                val memberKey =
                    harness.authService
                        .createApiKey(accountId = member.account.id, name = "member-key", role = MiruRole.USER)
                        .shouldBeRight()
                        .rawKey
                val oversized = paddedJsonObject("""{"displayName":"Too Big"}""", DEFAULT_JSON_BODY_LIMIT_BYTES.toInt() + 1)
                val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>()
                appender.start()
                val errorLogger =
                    org.slf4j.LoggerFactory.getLogger("app.hononeko.miru.http.ErrorMapper") as ch.qos.logback.classic.Logger
                val previousLevel = errorLogger.level
                errorLogger.level = ch.qos.logback.classic.Level.DEBUG
                errorLogger.addAppender(appender)
                try {
                    testApplication {
                        setupApp(harness)

                        client
                            .patch("/api/v1/auth/me/profile") {
                                jsonBytesBody(oversized, declareLength = true)
                            }.shouldBeProblem(status = HttpStatusCode.Unauthorized)

                        client
                            .post("/api/v1/admin/webhooks") {
                                header("X-Api-Key", memberKey)
                                jsonBytesBody(oversized, declareLength = true)
                            }.shouldBeProblem(status = HttpStatusCode.Forbidden)

                        client
                            .post("/api/v1/auth/login") {
                                header(HttpHeaders.Origin, "https://evil.example")
                                jsonBytesBody(oversized, declareLength = true)
                            }.shouldBeProblem(status = HttpStatusCode.Forbidden)
                    }
                    appender.list.filter { it.formattedMessage.contains("(413)") } shouldBe emptyList()
                    appender.list.size shouldBe 3
                } finally {
                    errorLogger.level = previousLevel
                    errorLogger.detachAppender(appender)
                    appender.stop()
                }
            }
        }
    })
