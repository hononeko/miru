package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.port.TautulliImportReport
import app.hononeko.miru.importer.port.tautulliUploadTooLarge
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.cookie
import io.ktor.client.request.forms.ChannelProvider
import io.ktor.client.request.forms.FormBuilder
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.domain.error.formatBinarySize
import app.hononeko.miru.domain.error.toProblemDetails
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.OperationsRouteDeps

private class AdminImportHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val appConfig: AppConfig,
    val authService: AuthService,
    val historyRepo: ExposedPlaybackHistoryRepository,
    val importerService: TautulliImporterService,
) : AutoCloseable {
    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createAdminImportHarness(): AdminImportHarness {
    val dir = Files.createTempDirectory("miru-admin-import-test-")
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val authConfig =
        AuthConfig(
            mode = AuthMode.LOCAL,
            sessionSecret = "super-secret-session-signing-key-32-chars",
        )
    val userRepo = ExposedUserRepository(handle)
    val historyRepo = ExposedPlaybackHistoryRepository(handle)
    val serverRepo = ExposedMediaServerRepository(handle)
    val authService =
        AuthService(
            accountRepository = ExposedAuthAccountRepository(handle),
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
    return AdminImportHarness(
        tempDir = dir,
        dbHandle = handle,
        appConfig = appConfig,
        authService = authService,
        historyRepo = historyRepo,
        importerService = importerService,
    )
}

private fun createSampleTautulliBytes(tempDir: Path): ByteArray {
    val dbFile = tempDir.resolve("upload-fixture.db")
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
            stmt.executeUpdate(
                "INSERT INTO session_history VALUES (1, 100, 1700000000, 1700001800, 'rk-1', 1, 'alice', 0, 1700, 'movie')",
            )
            stmt.executeUpdate("INSERT INTO session_history_metadata VALUES (1, 'Dune', 1800)")
            stmt.executeUpdate("INSERT INTO session_history_media_info VALUES (1, 'direct play')")
        }
    }
    return Files.readAllBytes(dbFile)
}

class AdminImportRoutesTest :
    FunSpec({
        test("enforces admin RBAC, supports dryRun and idempotent multipart import, and validates bad uploads") {
            createAdminImportHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                harness.authService.createAccount("viewer", "Viewer-password-123", role = MiruRole.USER).shouldBeRight()
                val userLogin = harness.authService.login("viewer", "Viewer-password-123").shouldBeRight()
                val dbBytes = createSampleTautulliBytes(harness.tempDir)

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            operations =
                                OperationsRouteDeps(
                                tautulliImporterService = harness.importerService,
                                tautulliTempDir = harness.tempDir.resolve("tautulli-uploads"),
                                ),
                        )
                    }

                    // 401 when unauthenticated
                    client.post("/api/v1/admin/imports/tautulli").status shouldBe HttpStatusCode.Unauthorized

                    // 403 for non-admin USER
                    val forbiddenResp =
                        client.post("/api/v1/admin/imports/tautulli") {
                            cookie(SESSION_COOKIE_NAME, userLogin.signedToken)
                        }
                    forbiddenResp.status shouldBe HttpStatusCode.Forbidden

                    // 400 when missing file part
                    val missingFileResp =
                        client.post("/api/v1/admin/imports/tautulli") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            setBody(
                                MultiPartFormDataContent(
                                    formData {
                                        append("dryRun", "true")
                                    },
                                ),
                            )
                        }
                    missingFileResp.status shouldBe HttpStatusCode.BadRequest
                    missingFileResp.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson

                    // 400 when non-SQLite bytes uploaded
                    val invalidFileResp =
                        client.post("/api/v1/admin/imports/tautulli?dryRun=true") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            setBody(
                                MultiPartFormDataContent(
                                    formData {
                                        append(
                                            "file",
                                            "not-a-sqlite-db".toByteArray(),
                                            fileDispositionHeaders("bad.db"),
                                        )
                                    },
                                ),
                            )
                        }
                    invalidFileResp.status shouldBe HttpStatusCode.BadRequest
                    invalidFileResp.bodyAsText() shouldContain "Invalid SQLite"

                    // 200 dryRun=true -> no DB writes
                    val dryResp =
                        client.post("/api/v1/admin/imports/tautulli?dryRun=true") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            setBody(
                                MultiPartFormDataContent(
                                    formData {
                                        appendTautulliFile(dbBytes)
                                    },
                                ),
                            )
                        }
                    dryResp.status shouldBe HttpStatusCode.OK
                    val dryReport = MiruJson.decodeFromString<TautulliImportReport>(dryResp.bodyAsText())
                    dryReport.dryRun shouldBe true
                    dryReport.usersDiscovered shouldBe 1
                    dryReport.usersUpserted shouldBe 0
                    dryReport.historyImported shouldBe 1
                    dryReport.historySkippedDuplicate shouldBe 0
                    harness.historyRepo.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 0L

                    // 200 real import via form field dryRun=false
                    val importResp =
                        client.post("/api/v1/admin/imports/tautulli") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            setBody(
                                MultiPartFormDataContent(
                                    formData {
                                        append("dryRun", "false")
                                        appendTautulliFile(dbBytes)
                                    },
                                ),
                            )
                        }
                    importResp.status shouldBe HttpStatusCode.OK
                    val importReport = MiruJson.decodeFromString<TautulliImportReport>(importResp.bodyAsText())
                    importReport.dryRun shouldBe false
                    importReport.usersUpserted shouldBe 1
                    importReport.historyImported shouldBe 1
                    importReport.historySkippedDuplicate shouldBe 0
                    harness.historyRepo.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 1L

                    // 200 repeat import -> idempotent (0 imported, 1 skipped)
                    val repeatResp =
                        client.post("/api/v1/admin/imports/tautulli") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            setBody(
                                MultiPartFormDataContent(
                                    formData {
                                        appendTautulliFile(dbBytes)
                                    },
                                ),
                            )
                        }
                    repeatResp.status shouldBe HttpStatusCode.OK
                    val repeatReport = MiruJson.decodeFromString<TautulliImportReport>(repeatResp.bodyAsText())
                    repeatReport.historyImported shouldBe 0
                    repeatReport.historySkippedDuplicate shouldBe 1
                }
            }
        }

        test("rejects an oversized Tautulli upload with 413 problem details, whether or not its length is declared") {
            createAdminImportHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                // Beyond the limit plus Ktor's 16 MiB multipart headroom, so the Content-Length check applies.
                val oversized = ByteArray(17 * 1024 * 1024) { 7 }

                val uploadTempDir = Files.createDirectories(harness.tempDir.resolve("tautulli-uploads"))

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            operations =
                                OperationsRouteDeps(
                                tautulliImporterService = harness.importerService,
                                tautulliMaxUploadBytes = 1024L,
                                tautulliTempDir = uploadTempDir,
                                ),
                        )
                    }

                    // Content-Length is known: rejected before the body is read.
                    val declaredResp =
                        client.post("/api/v1/admin/imports/tautulli?dryRun=true") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            setBody(MultiPartFormDataContent(formData { appendTautulliFile(oversized) }))
                        }
                    declaredResp.assertPayloadTooLarge(limitText = "1 KiB")

                    // Streamed without a Content-Length: rejected while copying the file part.
                    val streamedResp =
                        client.post("/api/v1/admin/imports/tautulli?dryRun=true") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            setBody(
                                MultiPartFormDataContent(
                                    formData { appendStreamedTautulliFile(size = 4L * 1024L) },
                                ),
                            )
                        }
                    streamedResp.assertPayloadTooLarge(limitText = "1 KiB")

                    harness.historyRepo.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 0L
                    tautulliTempFiles(uploadTempDir) shouldBe emptySet()
                }
            }
        }

        test("accepts uploads above Ktor's 50 MiB multipart default and returns 413 above 256 MiB, never 500") {
            createAdminImportHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            operations =
                                OperationsRouteDeps(
                                tautulliImporterService = harness.importerService,
                                tautulliTempDir = harness.tempDir.resolve("tautulli-uploads"),
                                ),
                        )
                    }

                    // 60 MiB of non-SQLite bytes passes the size limits and reaches SQLite validation.
                    val midSizeResp =
                        client.post("/api/v1/admin/imports/tautulli?dryRun=true") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            setBody(
                                MultiPartFormDataContent(
                                    formData { appendStreamedTautulliFile(size = 60L * 1024L * 1024L) },
                                ),
                            )
                        }
                    midSizeResp.status shouldBe HttpStatusCode.BadRequest
                    midSizeResp.bodyAsText() shouldContain "Invalid SQLite"

                    // Just over 256 MiB, streamed: a clear 413, as for the reported 565 MB database.
                    val oversizedResp =
                        client.post("/api/v1/admin/imports/tautulli?dryRun=true") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            setBody(
                                MultiPartFormDataContent(
                                    formData { appendStreamedTautulliFile(size = MAX_TAUTULLI_UPLOAD_BYTES + 1024L * 1024L) },
                                ),
                            )
                        }
                    oversizedResp.assertPayloadTooLarge(limitText = "256 MiB")
                }
            }
        }

        test("maps PayloadTooLarge to a 413 problem with the file field error") {
            val problem = tautulliUploadTooLarge(MAX_TAUTULLI_UPLOAD_BYTES, receivedBytes = 565L * 1000L * 1000L).toProblemDetails()
            problem.status shouldBe 413
            problem.title shouldBe "Payload Too Large"
            problem.type shouldBe "https://miru.hononeko.app/errors/payload-too-large"
            problem.detail shouldContain "538.8 MiB"
            problem.detail shouldContain "256 MiB"
            problem.detail shouldContain "VACUUM"
            problem.errors shouldBe mapOf("file" to "must be <= 256 MiB")
        }

        test("turns only Ktor's multipart limit failure into a 413") {
            val boundary = """\r\n--boundary"""
            val limitFailure =
                IOException("Limit of 268500992 bytes exceeded while searching for \"$boundary\"")
            multipartLimitError(limitFailure, MAX_TAUTULLI_UPLOAD_BYTES)?.maxBytes shouldBe MAX_TAUTULLI_UPLOAD_BYTES
            multipartLimitError(IOException("wrapped", limitFailure), 1024L)?.field shouldBe "file"
            multipartLimitError(IOException("Connection reset by peer"), MAX_TAUTULLI_UPLOAD_BYTES) shouldBe null
            multipartLimitError(IOException(), MAX_TAUTULLI_UPLOAD_BYTES) shouldBe null
        }

        test("formats sizes as whole MiB, KiB, or bytes") {
            formatBinarySize(MAX_TAUTULLI_UPLOAD_BYTES) shouldBe "256 MiB"
            formatBinarySize(1024L) shouldBe "1 KiB"
            formatBinarySize(1536L * 1024L) shouldBe "1536 KiB"
            formatBinarySize(1000L) shouldBe "1000 bytes"
            formatBinarySize(1025L) shouldBe "1025 bytes"
        }

        test("reads the dryRun and serverId form fields, and rejects an invalid dryRun field") {
            createAdminImportHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                val dbBytes = createSampleTautulliBytes(harness.tempDir)

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            operations = OperationsRouteDeps(tautulliImporterService = harness.importerService),
                        )
                    }

                    val invalidDryRunResp =
                        client.post("/api/v1/admin/imports/tautulli") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            setBody(
                                MultiPartFormDataContent(
                                    formData {
                                        append("dryRun", "maybe")
                                        appendTautulliFile(dbBytes)
                                    },
                                ),
                            )
                        }
                    invalidDryRunResp.status shouldBe HttpStatusCode.BadRequest
                    invalidDryRunResp.bodyAsText() shouldContain "dryRun"

                    val formFieldsResp =
                        client.post("/api/v1/admin/imports/tautulli") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            setBody(
                                MultiPartFormDataContent(
                                    formData {
                                        append("dryRun", "true")
                                        append("serverId", "  ")
                                        appendTautulliFile(dbBytes)
                                    },
                                ),
                            )
                        }
                    formFieldsResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<TautulliImportReport>(formFieldsResp.bodyAsText()).dryRun shouldBe true
                    harness.historyRepo.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 0L

                    // Oversized non-file FormItem -> 400 Bad Request Problem Details
                    val oversizedFormResp =
                        client.post("/api/v1/admin/imports/tautulli") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            setBody(
                                MultiPartFormDataContent(
                                    formData {
                                        append("serverId", "x".repeat(MAX_MULTIPART_FORM_FIELD_LENGTH + 1))
                                        appendTautulliFile(dbBytes)
                                    },
                                ),
                            )
                        }
                    oversizedFormResp.status shouldBe HttpStatusCode.BadRequest
                    oversizedFormResp.bodyAsText() shouldContain "serverId"
                }
            }
        }
    })

private fun fileDispositionHeaders(filename: String): Headers =
    Headers.build {
        val disposition = listOf("form-data", "name=\"file\"", "filename=\"$filename\"").joinToString("; ")
        append(HttpHeaders.ContentDisposition, disposition)
    }

private val tautulliFileHeaders = fileDispositionHeaders("tautulli.db")

private fun FormBuilder.appendTautulliFile(bytes: ByteArray) {
    append("file", bytes, tautulliFileHeaders)
}

/** Appends a file part of [size] bytes with no declared length, so the request is sent chunked. */
@OptIn(DelicateCoroutinesApi::class)
private fun FormBuilder.appendStreamedTautulliFile(size: Long) {
    append(
        "file",
        ChannelProvider(size = null) {
            GlobalScope
                .writer {
                    val chunk = ByteArray(64 * 1024) { 1 }
                    var remaining = size
                    while (remaining > 0) {
                        val length = minOf(remaining, chunk.size.toLong()).toInt()
                        channel.writeFully(chunk, 0, length)
                        remaining -= length
                    }
                }.channel
        },
        tautulliFileHeaders,
    )
}

private suspend fun HttpResponse.assertPayloadTooLarge(limitText: String) {
    status shouldBe HttpStatusCode.PayloadTooLarge
    contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
    val problem = MiruJson.decodeFromString<ProblemDetails>(bodyAsText())
    problem.status shouldBe 413
    problem.type shouldBe "https://miru.hononeko.app/errors/payload-too-large"
    problem.detail shouldContain limitText
    problem.errors shouldBe mapOf("file" to "must be <= $limitText")
}

private fun tautulliTempFiles(dir: Path): Set<String> =
    Files.list(dir).use { paths ->
        paths
            .map { it.fileName.toString() }
            .filter { it.startsWith("miru-tautulli-") }
            .toList()
            .toSet()
    }
