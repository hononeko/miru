package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.TautulliImportConfig
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.playbackreporting.PlaybackReportingImportJobManager
import app.hononeko.miru.importer.playbackreporting.PlaybackReportingImporterService
import app.hononeko.miru.importer.port.CreatePlaybackReportingUploadRequest
import app.hononeko.miru.importer.port.CreatePlaybackReportingUploadResponse
import app.hononeko.miru.importer.port.FinalizePlaybackReportingUploadResponse
import app.hononeko.miru.importer.port.PlaybackReportingFormat
import app.hononeko.miru.importer.port.PlaybackReportingImportJobResponse
import app.hononeko.miru.importer.port.PlaybackReportingImportJobStatus
import app.hononeko.miru.importer.port.PlaybackReportingImportReport
import app.hononeko.miru.importer.port.PlaybackReportingUploadChunkResponse
import app.hononeko.miru.importer.port.RunPlaybackReportingImportRequest
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaGraphReadRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.OperationsRouteDeps
import app.hononeko.miru.auth.TestCredentials
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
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

private class PlaybackReportingRoutesHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val appConfig: AppConfig,
    val authService: AuthService,
    val historyRepo: ExposedPlaybackHistoryRepository,
    val serverRepo: ExposedMediaServerRepository,
    val importerService: PlaybackReportingImporterService,
    val jobManager: PlaybackReportingImportJobManager,
) : AutoCloseable {
    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createHarness(): PlaybackReportingRoutesHarness {
    val dir = Files.createTempDirectory("miru-pr-routes-")
    val stagingDir = dir.resolve("staging")
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val authConfig =
        AuthConfig(
            mode = AuthMode.LOCAL,
            sessionSecret = TestCredentials.sessionSecret(seed = "pr-routes-session"),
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
            tautulliImport = TautulliImportConfig(maxUploadBytes = 10L * 1024L * 1024L, tmpDir = stagingDir.toString()),
        )
    val importerService =
        PlaybackReportingImporterService(
            importPort =
                MiruCanonicalHistoryImportPort(
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    playbackHistoryRepository = historyRepo,
                    mediaGraphReadRepository = ExposedMediaGraphReadRepository(handle),
                ),
        )
    val jobManager = PlaybackReportingImportJobManager(importerService = importerService, stagingDir = stagingDir)
    return PlaybackReportingRoutesHarness(
        tempDir = dir,
        dbHandle = handle,
        appConfig = appConfig,
        authService = authService,
        historyRepo = historyRepo,
        serverRepo = serverRepo,
        importerService = importerService,
        jobManager = jobManager,
    )
}

private fun samplePlaybackDbBytes(tempDir: Path): ByteArray {
    val dbFile = tempDir.resolve("playback_reporting.db")
    DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate(
                "CREATE TABLE PlaybackActivity (DateCreated DATETIME NOT NULL, UserId TEXT, ItemId TEXT, " +
                    "ItemType TEXT, ItemName TEXT, PlaybackMethod TEXT, ClientName TEXT, DeviceName TEXT, PlayDuration INT)",
            )
            stmt.executeUpdate(
                "INSERT INTO PlaybackActivity VALUES ('2025-01-15 20:00:00', 'u-1', 'i-1', 'Movie', 'Dune', " +
                    "'DirectPlay', 'Jellyfin Web', 'Chrome', 3600)",
            )
        }
    }
    return Files.readAllBytes(dbFile)
}

private fun gzip(bytes: ByteArray): ByteArray =
    ByteArrayOutputStream().use { out ->
        GZIPOutputStream(out).use { it.write(bytes) }
        out.toByteArray()
    }

class PlaybackReportingImportRoutesTest :
    FunSpec({
        test("enforces admin RBAC and supports direct multipart SQLite and chunked gzipped TSV import end-to-end") {
            createHarness().use { harness ->
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "jf-1",
                            name = "Home Jellyfin",
                            serverType = "jellyfin",
                            machineId = "mach-jf-1",
                            baseUrl = "http://jellyfin.local:8096",
                            encryptedToken = null,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                val adminPassword = TestCredentials.password(seed = "admin")
                val viewerPassword = TestCredentials.password(seed = "viewer")
                val admin = harness.authService.setupInitialAdmin("admin", adminPassword).shouldBeRight()
                harness.authService.createAccount("viewer", viewerPassword, role = MiruRole.USER).shouldBeRight()
                val viewer = harness.authService.login("viewer", viewerPassword).shouldBeRight()
                val dbBytes = samplePlaybackDbBytes(harness.tempDir)
                val tsvGz =
                    gzip(
                        (
                            listOf(
                                "2025-02-10 18:00:00",
                                "u-2",
                                "i-2",
                                "Episode",
                                "Andor - s01e02 - That Would Be Me",
                                "Transcode (v:h264 a:aac)",
                                "Infuse",
                                "iPad",
                                "1800",
                            ).joinToString("\t") + "\n"
                        ).toByteArray(Charsets.UTF_8),
                    )

                harness.jobManager.start()
                try {
                    testApplication {
                        application {
                            miruModule(
                                config = harness.appConfig,
                                auth = AuthRouteDeps(authService = harness.authService),
                                operations =
                                    OperationsRouteDeps(
                                        playbackReportingImporterService = harness.importerService,
                                        playbackReportingImportJobManager = harness.jobManager,
                                        tautulliMaxUploadBytes = 10L * 1024L * 1024L,
                                        tautulliTempDir = harness.tempDir,
                                    ),
                            )
                        }

                        // Unauthenticated and USER RBAC checks
                        client.post("/api/v1/admin/imports/playback-reporting/uploads").status shouldBe HttpStatusCode.Unauthorized
                        client
                            .post("/api/v1/admin/imports/playback-reporting/uploads") {
                                cookie(SESSION_COOKIE_NAME, viewer.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody(MiruJson.encodeToString(CreatePlaybackReportingUploadRequest("a.tsv")))
                            }.status shouldBe HttpStatusCode.Forbidden

                        // Direct multipart dry-run and commit
                        val directResp =
                            client.post("/api/v1/admin/imports/playback-reporting") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                setBody(
                                    MultiPartFormDataContent(
                                        formData {
                                            append("serverId", "jf-1")
                                            append("sourceTimezone", "America/New_York")
                                            append("dryRun", "false")
                                            append(
                                                "file",
                                                dbBytes,
                                                Headers.build {
                                                    append(HttpHeaders.ContentType, "application/octet-stream")
                                                    append(HttpHeaders.ContentDisposition, "filename=\"playback_reporting.db\"")
                                                },
                                            )
                                        },
                                    ),
                                )
                            }
                        directResp.status shouldBe HttpStatusCode.OK
                        val directReport = MiruJson.decodeFromString<PlaybackReportingImportReport>(directResp.bodyAsText())
                        directReport.format shouldBe PlaybackReportingFormat.SQLITE
                        directReport.historyImported shouldBe 1

                        // Chunked gzipped TSV upload + finalize + async run + poll + cleanup
                        val createResp =
                            client.post("/api/v1/admin/imports/playback-reporting/uploads") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody(
                                    MiruJson.encodeToString(
                                        CreatePlaybackReportingUploadRequest(
                                            fileName = "backup.tsv.gz",
                                            contentEncoding = "gzip",
                                        ),
                                    ),
                                )
                            }
                        createResp.status shouldBe HttpStatusCode.Created
                        val upload = MiruJson.decodeFromString<CreatePlaybackReportingUploadResponse>(createResp.bodyAsText())

                        val chunkResp =
                            client.put("/api/v1/admin/imports/playback-reporting/uploads/${upload.uploadId}/chunks/0") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                contentType(ContentType.Application.OctetStream)
                                setBody(tsvGz)
                            }
                        chunkResp.status shouldBe HttpStatusCode.OK
                        MiruJson.decodeFromString<PlaybackReportingUploadChunkResponse>(chunkResp.bodyAsText()).receivedBytes shouldBe
                            tsvGz.size.toLong()

                        val finResp =
                            client.post("/api/v1/admin/imports/playback-reporting/uploads/${upload.uploadId}/finalize") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            }
                        finResp.status shouldBe HttpStatusCode.OK
                        val finalized = MiruJson.decodeFromString<FinalizePlaybackReportingUploadResponse>(finResp.bodyAsText())
                        finalized.format shouldBe PlaybackReportingFormat.TSV

                        val runResp =
                            client.post("/api/v1/admin/imports/playback-reporting/uploads/${upload.uploadId}/run") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody(
                                    MiruJson.encodeToString(
                                        RunPlaybackReportingImportRequest(
                                            dryRun = false,
                                            serverId = "jf-1",
                                            sourceTimezone = "UTC",
                                        ),
                                    ),
                                )
                            }
                        runResp.status shouldBe HttpStatusCode.Accepted
                        val started = MiruJson.decodeFromString<PlaybackReportingImportJobResponse>(runResp.bodyAsText())
                        val finished =
                            withTimeout(10.seconds) {
                                var completed: PlaybackReportingImportJobResponse? = null
                                while (completed == null) {
                                    val pollResp =
                                        client.get("/api/v1/admin/imports/playback-reporting/jobs/${started.jobId}") {
                                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                        }
                                    pollResp.status shouldBe HttpStatusCode.OK
                                    val snap = MiruJson.decodeFromString<PlaybackReportingImportJobResponse>(pollResp.bodyAsText())
                                    if (snap.status != PlaybackReportingImportJobStatus.RUNNING) {
                                        completed = snap
                                    } else {
                                        delay(15)
                                    }
                                }
                                completed
                            }
                        finished.status shouldBe PlaybackReportingImportJobStatus.COMPLETED
                        finished.report?.format shouldBe PlaybackReportingFormat.TSV
                        finished.report?.historyImported shouldBe 1

                        client
                            .delete("/api/v1/admin/imports/playback-reporting/jobs/${started.jobId}") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            }.status shouldBe HttpStatusCode.NoContent

                        val persisted = harness.historyRepo.query(HistoryFilter(serverId = "jf-1")).shouldBeRight()
                        persisted.items shouldHaveSize 2
                    }
                } finally {
                    harness.jobManager.stop()
                }
            }
        }
    })
