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
import app.hononeko.miru.config.TautulliImportConfig
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.port.CreateTautulliUploadRequest
import app.hononeko.miru.importer.port.CreateTautulliUploadResponse
import app.hononeko.miru.importer.port.FinalizeTautulliUploadResponse
import app.hononeko.miru.importer.port.RunTautulliImportRequest
import app.hononeko.miru.importer.port.TautulliImportJobResponse
import app.hononeko.miru.importer.port.TautulliImportJobStatus
import app.hononeko.miru.importer.port.TautulliImportPhase
import app.hononeko.miru.importer.port.TautulliUploadChunkResponse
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
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.zip.GZIPOutputStream
import kotlin.time.Duration.Companion.seconds
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.OperationsRouteDeps

private class ChunkedRoutesHarness(
    val tempDir: Path,
    val stagingDir: Path,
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

private fun createChunkedRoutesHarness(maxUploadBytes: Long = 10L * 1024L * 1024L): ChunkedRoutesHarness {
    val dir = Files.createTempDirectory("miru-chunked-import-routes-")
    val stagingDir = dir.resolve("staging")
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val authConfig =
        AuthConfig(
            mode = AuthMode.LOCAL,
            sessionSecret = "chunked-import-route-secret-key-32-chars",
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
            tautulliImport = TautulliImportConfig(maxUploadBytes = maxUploadBytes, tmpDir = stagingDir.toString()),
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
    return ChunkedRoutesHarness(
        tempDir = dir,
        stagingDir = stagingDir,
        dbHandle = handle,
        appConfig = appConfig,
        authService = authService,
        historyRepo = historyRepo,
        importerService = importerService,
    )
}

private fun sampleSqliteDbBytes(tempDir: Path): ByteArray {
    val dbFile = tempDir.resolve("sample-chunked.db")
    DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate("CREATE TABLE users (user_id INTEGER, username TEXT, friendly_name TEXT)")
            stmt.executeUpdate(
                "CREATE TABLE session_history (id INTEGER PRIMARY KEY, reference_id INTEGER, started INTEGER, " +
                    "stopped INTEGER, rating_key TEXT, user_id INTEGER, user TEXT, paused_counter INTEGER, " +
                    "view_offset INTEGER, media_type TEXT)",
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

private fun gzip(bytes: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(bytes) }
    return out.toByteArray()
}

private suspend fun HttpClient.pollJobToTerminal(
    cookie: String,
    jobId: String,
): TautulliImportJobResponse =
    withTimeout(10.seconds) {
        var result: TautulliImportJobResponse? = null
        while (result == null) {
            val resp =
                get("/api/v1/admin/imports/tautulli/jobs/$jobId") {
                    cookie(SESSION_COOKIE_NAME, cookie)
                }
            resp.status shouldBe HttpStatusCode.OK
            val snapshot = MiruJson.decodeFromString<TautulliImportJobResponse>(resp.bodyAsText())
            if (snapshot.status != TautulliImportJobStatus.RUNNING) {
                result = snapshot
            } else {
                delay(15)
            }
        }
        result
    }

class TautulliChunkedImportRoutesTest :
    FunSpec({
        test("enforces admin RBAC and validates path parameters across all 6 chunked import endpoints") {
            createChunkedRoutesHarness().use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                harness.authService.createAccount("viewer", "Viewer-password-123", role = MiruRole.USER).shouldBeRight()
                val user = harness.authService.login("viewer", "Viewer-password-123").shouldBeRight()

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            operations = OperationsRouteDeps(tautulliImporterService = harness.importerService),
                        )
                    }

                    // 401 when unauthenticated
                    client.post("/api/v1/admin/imports/tautulli/uploads").status shouldBe HttpStatusCode.Unauthorized
                    client.put("/api/v1/admin/imports/tautulli/uploads/u1/chunks/0").status shouldBe HttpStatusCode.Unauthorized
                    client.post("/api/v1/admin/imports/tautulli/uploads/u1/finalize").status shouldBe HttpStatusCode.Unauthorized
                    client.delete("/api/v1/admin/imports/tautulli/uploads/u1").status shouldBe HttpStatusCode.Unauthorized
                    client.post("/api/v1/admin/imports/tautulli/uploads/u1/run").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/admin/imports/tautulli/jobs/j1").status shouldBe HttpStatusCode.Unauthorized

                    // 403 for USER role
                    val endpoints =
                        listOf(
                            client.post("/api/v1/admin/imports/tautulli/uploads") {
                                cookie(SESSION_COOKIE_NAME, user.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody("""{"fileName":"t.db","contentEncoding":"identity"}""")
                            },
                            client.put("/api/v1/admin/imports/tautulli/uploads/u1/chunks/0") {
                                cookie(SESSION_COOKIE_NAME, user.signedToken)
                                contentType(ContentType.Application.OctetStream)
                                setBody(byteArrayOf(1, 2))
                            },
                            client.post("/api/v1/admin/imports/tautulli/uploads/u1/finalize") {
                                cookie(SESSION_COOKIE_NAME, user.signedToken)
                            },
                            client.delete("/api/v1/admin/imports/tautulli/uploads/u1") {
                                cookie(SESSION_COOKIE_NAME, user.signedToken)
                            },
                            client.post("/api/v1/admin/imports/tautulli/uploads/u1/run") {
                                cookie(SESSION_COOKIE_NAME, user.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody("""{"dryRun":true}""")
                            },
                            client.get("/api/v1/admin/imports/tautulli/jobs/j1") {
                                cookie(SESSION_COOKIE_NAME, user.signedToken)
                            },
                        )
                    endpoints.forEach { it.status shouldBe HttpStatusCode.Forbidden }

                    // 400 on non-numeric or negative chunk index
                    client
                        .put("/api/v1/admin/imports/tautulli/uploads/u1/chunks/abc") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            contentType(ContentType.Application.OctetStream)
                            setBody(byteArrayOf(1))
                        }.shouldBeProblem(status = HttpStatusCode.BadRequest, field = "index")
                    client
                        .put("/api/v1/admin/imports/tautulli/uploads/u1/chunks/-1") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            contentType(ContentType.Application.OctetStream)
                            setBody(byteArrayOf(1))
                        }.shouldBeProblem(status = HttpStatusCode.BadRequest, field = "index")
                }
            }
        }

        test("completes gzipped multi-chunk upload, reuses staged upload from dry-run to commit, and supports idempotency") {
            createChunkedRoutesHarness().use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                val rawDb = sampleSqliteDbBytes(harness.tempDir)
                val gzDb = gzip(rawDb)

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            operations = OperationsRouteDeps(tautulliImporterService = harness.importerService),
                        )
                    }

                    // 1. Create gzip upload
                    val createResp =
                        client.post("/api/v1/admin/imports/tautulli/uploads") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateTautulliUploadRequest(
                                        fileName = "tautulli.db",
                                        contentEncoding = "gzip",
                                        totalSizeBytes = rawDb.size.toLong(),
                                    ),
                                ),
                            )
                        }
                    createResp.status shouldBe HttpStatusCode.Created
                    val created = MiruJson.decodeFromString<CreateTautulliUploadResponse>(createResp.bodyAsText())
                    created.maxChunkBytes shouldBe TautulliImportJobManager.MAX_CHUNK_BYTES

                    // 2. Upload in 2 sequential chunks
                    val split = gzDb.size / 2
                    val c0 =
                        client.put("/api/v1/admin/imports/tautulli/uploads/${created.uploadId}/chunks/0") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            contentType(ContentType.Application.OctetStream)
                            setBody(gzDb.copyOfRange(0, split))
                        }
                    c0.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<TautulliUploadChunkResponse>(c0.bodyAsText()).receivedBytes shouldBe split.toLong()

                    val c1 =
                        client.put("/api/v1/admin/imports/tautulli/uploads/${created.uploadId}/chunks/1") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            contentType(ContentType.Application.OctetStream)
                            setBody(gzDb.copyOfRange(split, gzDb.size))
                        }
                    c1.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<TautulliUploadChunkResponse>(c1.bodyAsText()).receivedBytes shouldBe gzDb.size.toLong()

                    // 3. Finalize (gunzips and validates SQLite header)
                    val finalizeResp =
                        client.post("/api/v1/admin/imports/tautulli/uploads/${created.uploadId}/finalize") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }
                    finalizeResp.status shouldBe HttpStatusCode.OK
                    val finalized = MiruJson.decodeFromString<FinalizeTautulliUploadResponse>(finalizeResp.bodyAsText())
                    finalized.ready shouldBe true
                    finalized.uncompressedBytes shouldBe rawDb.size.toLong()

                    // 4. Dry-run job via POST /run (202 Accepted) + poll GET /jobs/{jobId}
                    val dryRunResp =
                        client.post("/api/v1/admin/imports/tautulli/uploads/${created.uploadId}/run") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(RunTautulliImportRequest(dryRun = true)))
                        }
                    dryRunResp.status shouldBe HttpStatusCode.Accepted
                    val dryAccepted = MiruJson.decodeFromString<TautulliImportJobResponse>(dryRunResp.bodyAsText())
                    val dryFinished = client.pollJobToTerminal(admin.signedToken, dryAccepted.jobId)
                    dryFinished.status shouldBe TautulliImportJobStatus.COMPLETED
                    dryFinished.progress.phase shouldBe TautulliImportPhase.DONE
                    val dryReport = dryFinished.report.shouldNotBeNull()
                    dryReport.dryRun shouldBe true
                    dryReport.historyImported shouldBe 1
                    harness.historyRepo.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 0L

                    // 5. Commit reusing the SAME staged upload (no re-upload!)
                    val commitResp =
                        client.post("/api/v1/admin/imports/tautulli/uploads/${created.uploadId}/run") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(RunTautulliImportRequest(dryRun = false)))
                        }
                    commitResp.status shouldBe HttpStatusCode.Accepted
                    val commitAccepted = MiruJson.decodeFromString<TautulliImportJobResponse>(commitResp.bodyAsText())
                    val commitFinished = client.pollJobToTerminal(admin.signedToken, commitAccepted.jobId)
                    commitFinished.status shouldBe TautulliImportJobStatus.COMPLETED
                    val commitReport = commitFinished.report.shouldNotBeNull()
                    commitReport.dryRun shouldBe false
                    commitReport.historyImported shouldBe 1
                    harness.historyRepo.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 1L

                    // Staged file was deleted automatically after commit
                    Files.list(harness.stagingDir).use { it.toList() }.shouldBeEmpty()
                    client
                        .delete("/api/v1/admin/imports/tautulli/uploads/${created.uploadId}") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.status shouldBe HttpStatusCode.NotFound
                }
            }
        }

        test("rejects zip-bomb with 413 and supports DELETE cancel cleanup") {
            createChunkedRoutesHarness(maxUploadBytes = 64L * 1024L).use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                val rawDb = sampleSqliteDbBytes(harness.tempDir)

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            operations = OperationsRouteDeps(tautulliImporterService = harness.importerService),
                        )
                    }

                    // Zip-bomb rejected at finalize with 413 ProblemDetails
                    val bomb = gzip(ByteArray(128 * 1024) { 7 })
                    val bombCreate =
                        client.post("/api/v1/admin/imports/tautulli/uploads") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"fileName":"bomb.db.gz","contentEncoding":"gzip"}""")
                        }
                    bombCreate.status shouldBe HttpStatusCode.Created
                    val bombUpload = MiruJson.decodeFromString<CreateTautulliUploadResponse>(bombCreate.bodyAsText())
                    client.put("/api/v1/admin/imports/tautulli/uploads/${bombUpload.uploadId}/chunks/0") {
                        cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        contentType(ContentType.Application.OctetStream)
                        setBody(bomb)
                    }.status shouldBe HttpStatusCode.OK
                    client
                        .post("/api/v1/admin/imports/tautulli/uploads/${bombUpload.uploadId}/finalize") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.shouldBeProblem(status = HttpStatusCode.PayloadTooLarge, field = "file")
                    Files.list(harness.stagingDir).use { it.toList() }.shouldBeEmpty()

                    // Create + upload + DELETE -> 204 No Content and removes staged file
                    val u2Resp =
                        client.post("/api/v1/admin/imports/tautulli/uploads") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"fileName":"cancel.db","contentEncoding":"identity","totalSizeBytes":${rawDb.size}}""")
                        }
                    val u2 = MiruJson.decodeFromString<CreateTautulliUploadResponse>(u2Resp.bodyAsText())
                    client.put("/api/v1/admin/imports/tautulli/uploads/${u2.uploadId}/chunks/0") {
                        cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        contentType(ContentType.Application.OctetStream)
                        setBody(rawDb)
                    }.status shouldBe HttpStatusCode.OK

                    client
                        .delete("/api/v1/admin/imports/tautulli/uploads/${u2.uploadId}") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.status shouldBe HttpStatusCode.NoContent
                    Files.list(harness.stagingDir).use { it.toList() }.shouldBeEmpty()
                }
            }
        }
    })
