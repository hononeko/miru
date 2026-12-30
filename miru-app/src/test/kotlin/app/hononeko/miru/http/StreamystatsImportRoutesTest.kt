package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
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
import app.hononeko.miru.importer.port.CreateStreamystatsUploadRequest
import app.hononeko.miru.importer.port.CreateStreamystatsUploadResponse
import app.hononeko.miru.importer.port.FinalizeStreamystatsUploadResponse
import app.hononeko.miru.importer.port.RunStreamystatsImportRequest
import app.hononeko.miru.importer.port.StreamystatsImportJobResponse
import app.hononeko.miru.importer.port.StreamystatsImportJobStatus
import app.hononeko.miru.importer.port.StreamystatsImportReport
import app.hononeko.miru.importer.port.StreamystatsInspectResponse
import app.hononeko.miru.importer.port.StreamystatsUploadChunkResponse
import app.hononeko.miru.importer.streamystats.StreamystatsImportJobManager
import app.hononeko.miru.importer.streamystats.StreamystatsImporterService
import app.hononeko.miru.leadership.MutableLeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.OperationsRouteDeps
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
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
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds

private const val ROUTE_SAMPLE_JSON =
    """{
  "exportInfo": {"version": "2.11.0", "serverId": "ss-1", "serverName": "JF"},
  "counts": {"sessions": 2},
  "server": {"id": "ss-1", "name": "JF", "jellyfinSystemId": "SYS123"},
  "userMerges": {"retiredUsers": [{"sourceUserId":"old","targetUserId":"u1"}], "accounts": [{"id":"u1","name":"Alice"}]},
  "sessions": [
    {
      "id": "r1",
      "serverId": "ss-1",
      "userId": "u1",
      "userName": "alice",
      "itemId": "item-1",
      "itemName": "Inception",
      "playDuration": 1800,
      "startTime": "2025-05-01T10:00:00Z",
      "endTime": "2025-05-01T10:30:00Z",
      "completed": true,
      "isInferred": false,
      "rawData": {"Type": "Movie"}
    },
    {
      "id": "i1",
      "serverId": "ss-1",
      "userId": "u1",
      "userName": "alice",
      "itemId": "item-2",
      "itemName": "Inferred Movie",
      "lastActivityDate": "2025-05-02T10:00:00Z",
      "completed": true,
      "isInferred": true,
      "rawData": {"Type": "Movie"}
    }
  ]
}"""

class StreamystatsImportRoutesTest :
    FunSpec({
        test("enforces RBAC, serves full chunked upload/inspect/run/poll/delete flow, and supports multipart upload") {
            val dir = Files.createTempDirectory("miru-streamystats-routes-")
            val stagingDir = dir.resolve("staging")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val authConfig =
                    AuthConfig(
                        mode = AuthMode.LOCAL,
                        sessionSecret = TestCredentials.sessionSecret(),
                    )
                val authService =
                    AuthService(
                        accountRepository = ExposedAuthAccountRepository(handle),
                        sessionRepository = ExposedAuthSessionRepository(handle),
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                    )
                val admin = authService.setupInitialAdmin("admin", TestCredentials.password()).shouldBeRight()
                val viewerPassword = TestCredentials.password()
                authService.createAccount("viewer", viewerPassword, role = MiruRole.USER).shouldBeRight()
                val viewerSession = authService.login("viewer", viewerPassword).shouldBeRight()

                val service =
                    StreamystatsImporterService(
                        importPort =
                            MiruCanonicalHistoryImportPort(
                                mediaServerRepository = ExposedMediaServerRepository(handle),
                                userRepository = ExposedUserRepository(handle),
                                playbackHistoryRepository = ExposedPlaybackHistoryRepository(handle),
                            ),
                    )
                val manager =
                    StreamystatsImportJobManager(
                        streamystatsImporterService = service,
                        stagingDir = stagingDir,
                        maxUncompressedBytes = 10L * 1024L * 1024L,
                    )
                manager.start()

                val appConfig =
                    AppConfig(
                        server = ServerConfig(host = "127.0.0.1", port = 8080),
                        database = DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()),
                        session = SessionConfig(),
                        auth = authConfig,
                        tautulliImport = TautulliImportConfig(maxUploadBytes = 10L * 1024L * 1024L, tmpDir = stagingDir.toString()),
                    )

                try {
                    testApplication {
                        application {
                            miruModule(
                                config = appConfig,
                                auth = AuthRouteDeps(authService = authService),
                                operations =
                                    OperationsRouteDeps(
                                        streamystatsImporterService = service,
                                        streamystatsImportJobManager = manager,
                                        tautulliMaxUploadBytes = 10L * 1024L * 1024L,
                                        tautulliTempDir = stagingDir,
                                    ),
                            )
                        }

                        // Unauthenticated -> 401; USER -> 403
                        client.post("/api/v1/admin/imports/streamystats/uploads") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateStreamystatsUploadRequest("b.json")))
                        }.status shouldBe HttpStatusCode.Unauthorized
                        client.post("/api/v1/admin/imports/streamystats/uploads") {
                            cookie(SESSION_COOKIE_NAME, viewerSession.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateStreamystatsUploadRequest("b.json")))
                        }.status shouldBe HttpStatusCode.Forbidden

                        // Chunked upload -> finalize -> inspect -> dry-run -> commit -> delete job
                        val rawBytes = ROUTE_SAMPLE_JSON.toByteArray(Charsets.UTF_8)
                        val createRes =
                            client.post("/api/v1/admin/imports/streamystats/uploads") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody(
                                    MiruJson.encodeToString(
                                        CreateStreamystatsUploadRequest("b.json", "identity", rawBytes.size.toLong()),
                                    ),
                                )
                            }
                        createRes.status shouldBe HttpStatusCode.Created
                        val upload = MiruJson.decodeFromString<CreateStreamystatsUploadResponse>(createRes.bodyAsText())

                        // Bad chunk index -> 400
                        client.put("/api/v1/admin/imports/streamystats/uploads/${upload.uploadId}/chunks/bad") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            setBody(rawBytes)
                        }.status shouldBe HttpStatusCode.BadRequest

                        val chunkRes =
                            client.put("/api/v1/admin/imports/streamystats/uploads/${upload.uploadId}/chunks/0") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                contentType(ContentType.Application.OctetStream)
                                setBody(rawBytes)
                            }
                        chunkRes.status shouldBe HttpStatusCode.OK
                        MiruJson.decodeFromString<StreamystatsUploadChunkResponse>(chunkRes.bodyAsText()).receivedBytes shouldBe
                            rawBytes.size.toLong()

                        val finRes =
                            client.post("/api/v1/admin/imports/streamystats/uploads/${upload.uploadId}/finalize") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            }
                        finRes.status shouldBe HttpStatusCode.OK
                        MiruJson.decodeFromString<FinalizeStreamystatsUploadResponse>(finRes.bodyAsText()).ready shouldBe true

                        val inspectRes =
                            client.post("/api/v1/admin/imports/streamystats/uploads/${upload.uploadId}/inspect") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            }
                        inspectRes.status shouldBe HttpStatusCode.OK
                        val inspected = MiruJson.decodeFromString<StreamystatsInspectResponse>(inspectRes.bodyAsText())
                        inspected.totalSessionsScanned shouldBe 2L
                        inspected.inferredPlayCount shouldBe 1L
                        inspected.retiredMergedUsersCount shouldBe 1

                        val runRes =
                            client.post("/api/v1/admin/imports/streamystats/uploads/${upload.uploadId}/run") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody(MiruJson.encodeToString(RunStreamystatsImportRequest(dryRun = true)))
                            }
                        runRes.status shouldBe HttpStatusCode.Accepted
                        var job = MiruJson.decodeFromString<StreamystatsImportJobResponse>(runRes.bodyAsText())
                        job =
                            withTimeout(10.seconds) {
                                while (job.status == StreamystatsImportJobStatus.RUNNING) {
                                    delay(25)
                                    val poll =
                                        client.get("/api/v1/admin/imports/streamystats/jobs/${job.jobId}") {
                                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                        }
                                    poll.status shouldBe HttpStatusCode.OK
                                    job = MiruJson.decodeFromString(poll.bodyAsText())
                                }
                                job
                            }
                        job.status shouldBe StreamystatsImportJobStatus.COMPLETED
                        job.report?.historyImported shouldBe 1
                        job.report?.inferredPlaysSkipped shouldBe 1

                        client.delete("/api/v1/admin/imports/streamystats/jobs/${job.jobId}") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.status shouldBe HttpStatusCode.NoContent
                        client.delete("/api/v1/admin/imports/streamystats/uploads/${upload.uploadId}") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.status shouldBe HttpStatusCode.NoContent

                        // One-shot multipart POST /api/v1/admin/imports/streamystats
                        val mpRes =
                            client.submitFormWithBinaryData(
                                url = "/api/v1/admin/imports/streamystats",
                                formData =
                                    formData {
                                        append("dryRun", "false")
                                        append("includeInferred", "true")
                                        append(
                                            "file",
                                            rawBytes,
                                            Headers.build {
                                                append(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                                                append(HttpHeaders.ContentDisposition, "filename=\"backup.json\"")
                                            },
                                        )
                                    },
                            ) {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            }
                        mpRes.status shouldBe HttpStatusCode.OK
                        val mpReport = MiruJson.decodeFromString<StreamystatsImportReport>(mpRes.bodyAsText())
                        mpReport.historyImported shouldBe 2
                        mpReport.inferredPlaysEmitted shouldBe 1
                    }
                } finally {
                    manager.stop()
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("rejects requests with 503 while instance is a standby follower") {
            val dir = Files.createTempDirectory("miru-streamystats-follower-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = TestCredentials.sessionSecret())
                val authService =
                    AuthService(
                        accountRepository = ExposedAuthAccountRepository(handle),
                        sessionRepository = ExposedAuthSessionRepository(handle),
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                    )
                val admin = authService.setupInitialAdmin("admin", TestCredentials.password()).shouldBeRight()
                val service =
                    StreamystatsImporterService(
                        importPort =
                            MiruCanonicalHistoryImportPort(
                                mediaServerRepository = ExposedMediaServerRepository(handle),
                                userRepository = ExposedUserRepository(handle),
                                playbackHistoryRepository = ExposedPlaybackHistoryRepository(handle),
                            ),
                    )
                val manager = StreamystatsImportJobManager(service, dir.resolve("staging"))
                val appConfig =
                    AppConfig(
                        server = ServerConfig(host = "127.0.0.1", port = 8080),
                        database = DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()),
                        session = SessionConfig(),
                        auth = authConfig,
                    )
                val standby = MutableLeadershipState(initialLeader = false)
                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            serverOptions = HttpServerOptions(leadershipState = standby),
                            auth = AuthRouteDeps(authService = authService),
                            operations =
                                OperationsRouteDeps(
                                    streamystatsImporterService = service,
                                    streamystatsImportJobManager = manager,
                                ),
                        )
                    }
                    val res =
                        client.post("/api/v1/admin/imports/streamystats/uploads") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateStreamystatsUploadRequest("b.json")))
                        }
                    res.status shouldBe HttpStatusCode.ServiceUnavailable
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
