package app.hononeko.miru.http

import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.config.AuthMode
import io.mockk.coEvery
import io.mockk.mockk
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.auth.installMiruAuthForTests
import app.hononeko.miru.importer.port.CreateJellystatUploadRequest
import app.hononeko.miru.importer.port.CreateJellystatUploadResponse
import app.hononeko.miru.importer.port.FinalizeJellystatUploadResponse
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.JellystatBackupFormat
import app.hononeko.miru.importer.port.JellystatDirectImporter
import app.hononeko.miru.importer.port.JellystatImportJobPort
import app.hononeko.miru.importer.port.JellystatImportJobResponse
import app.hononeko.miru.importer.port.JellystatImportJobStatus
import app.hononeko.miru.importer.port.JellystatImportOptions
import app.hononeko.miru.importer.port.JellystatImportPhase
import app.hononeko.miru.importer.port.JellystatImportProgress
import app.hononeko.miru.importer.port.JellystatImportReport
import app.hononeko.miru.importer.port.JellystatUploadChunkResponse
import app.hononeko.miru.importer.port.RunJellystatImportRequest
import app.hononeko.miru.leadership.LeadershipState
import arrow.core.Either
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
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
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.nio.file.Path

private fun sampleReport(dryRun: Boolean = false): JellystatImportReport =
    JellystatImportReport(
        dryRun = dryRun,
        serverId = "jf-1",
        suggestedServerId = "jf-1",
        detectedFormat = JellystatBackupFormat.JSONL,
        usersDiscovered = 1,
        usersUpserted = 1,
        historyRowsRead = 2,
        historyImported = 2,
        historySkippedDuplicate = 0,
        malformedRows = 0,
        warnings = emptyList(),
    )

private fun fakeJobResponse(
    jobId: String,
    uploadId: String,
    dryRun: Boolean,
): JellystatImportJobResponse =
    JellystatImportJobResponse(
        jobId = jobId,
        uploadId = uploadId,
        dryRun = dryRun,
        status = JellystatImportJobStatus.RUNNING,
        progress = JellystatImportProgress(phase = JellystatImportPhase.OPENING),
        startedAtMs = 1_700_000_000_000L,
    )

private class StubJellystatJobManager : JellystatImportJobPort {
    override suspend fun createUpload(
        fileName: String,
        contentEncoding: String,
        totalSizeBytes: Long?,
    ): Either<MiruError, CreateJellystatUploadResponse> =
        Either.Right(
            CreateJellystatUploadResponse(
                uploadId = "js-up-1",
                maxChunkBytes = 8L * 1024L * 1024L,
                maxUncompressedBytes = 1024L * 1024L * 1024L,
                expiresAtMs = 99999L,
            ),
        )

    override suspend fun appendChunk(
        uploadId: String,
        chunkIndex: Int,
        reader: ImportChunkReader,
        declaredLength: Long?,
    ): Either<MiruError, JellystatUploadChunkResponse> {
        val buf = ByteArray(1024)
        var total = 0L
        while (!reader.isClosedForRead) {
            val read = reader.readAvailable(buf, 0, buf.size)
            if (read < 0) break
            total += read
        }
        return Either.Right(JellystatUploadChunkResponse(uploadId, chunkIndex, total))
    }

    override suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizeJellystatUploadResponse> =
        Either.Right(
            FinalizeJellystatUploadResponse(
                uploadId = uploadId,
                ready = true,
                uncompressedBytes = 42L,
                detectedFormat = JellystatBackupFormat.JSONL,
                suggestedServerId = "jf-1",
            ),
        )

    override suspend fun deleteUpload(uploadId: String): Either<MiruError, Unit> = Either.Right(Unit)

    override suspend fun startJob(
        uploadId: String,
        dryRun: Boolean,
        serverId: String?,
        upgradeSparsePlays: Boolean,
        deduplicateExistingPlays: Boolean,
        actorAccountId: String?,
    ): Either<MiruError, JellystatImportJobResponse> = Either.Right(fakeJobResponse("js-job-1", uploadId, dryRun))

    override fun getJob(jobId: String): Either<MiruError, JellystatImportJobResponse> =
        Either.Right(fakeJobResponse(jobId, "js-up-1", dryRun = true))

    override suspend fun cancelOrDeleteJob(jobId: String): Either<MiruError, Unit> = Either.Right(Unit)
}

class JellystatImportRoutesUnitTest :
    FunSpec({
        val admin =
            MiruPrincipal(
                accountId = "admin-1",
                username = "admin",
                role = MiruRole.ADMIN,
                linkedMediaUserIds = emptySet(),
                authSource = AuthSource.NO_AUTH,
            )
        val viewer =
            MiruPrincipal(
                accountId = "user-1",
                username = "viewer",
                role = MiruRole.USER,
                linkedMediaUserIds = emptySet(),
                authSource = AuthSource.NO_AUTH,
            )
        val adminAuthService = mockk<AuthService>()
        coEvery { adminAuthService.resolveNoAuthAdmin() } returns Either.Right(admin)
        val viewerAuthService = mockk<AuthService>()
        coEvery { viewerAuthService.resolveNoAuthAdmin() } returns Either.Right(viewer)

        test("serves direct multipart and chunked Jellystat import routes for ADMIN and rejects USER") {
            val directImporter =
                object : JellystatDirectImporter {
                    override suspend fun import(
                        file: Path,
                        options: JellystatImportOptions,
                        onProgress: (JellystatImportProgress) -> Unit,
                    ): Either<MiruError, JellystatImportReport> = Either.Right(sampleReport(options.dryRun))
                }

            testApplication {
                application {
                    install(ContentNegotiation) { json(MiruJson) }
                    installMiruAuthForTests(authService = adminAuthService, authMode = AuthMode.NONE)
                    routing {
                        adminImportRoutes(
                            jellystatImporterService = directImporter,
                            jellystatImportJobManager = StubJellystatJobManager(),
                            leadershipState = LeadershipState.ALWAYS_LEADER,
                        )
                    }
                }

                // Direct multipart happy path
                val mpResp =
                    client.submitFormWithBinaryData(
                        url = "/api/v1/admin/imports/jellystat?dryRun=true",
                        formData =
                            formData {
                                append(
                                    "file",
                                    "{}".toByteArray(),
                                    Headers.build {
                                        append(HttpHeaders.ContentDisposition, "filename=\"backup.jsonl\"")
                                    },
                                )
                            },
                    )
                mpResp.status shouldBe HttpStatusCode.OK
                MiruJson.decodeFromString<JellystatImportReport>(mpResp.bodyAsText()).dryRun shouldBe true

                // Direct multipart rejects non-multipart body
                client.post("/api/v1/admin/imports/jellystat") {
                    contentType(ContentType.Application.Json)
                    setBody("{}")
                }.status shouldBe HttpStatusCode.BadRequest

                // Chunked flow
                val createResp =
                    client.post("/api/v1/admin/imports/jellystat/uploads") {
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(CreateJellystatUploadRequest("backup.jsonl", "identity", 10L)))
                    }
                createResp.status shouldBe HttpStatusCode.Created
                MiruJson.decodeFromString<CreateJellystatUploadResponse>(createResp.bodyAsText()).uploadId shouldBe "js-up-1"

                client.put("/api/v1/admin/imports/jellystat/uploads/js-up-1/chunks/bad").status shouldBe HttpStatusCode.BadRequest

                val chunkResp =
                    client.put("/api/v1/admin/imports/jellystat/uploads/js-up-1/chunks/0") {
                        contentType(ContentType.Application.OctetStream)
                        setBody("hello".toByteArray())
                    }
                chunkResp.status shouldBe HttpStatusCode.OK
                MiruJson.decodeFromString<JellystatUploadChunkResponse>(chunkResp.bodyAsText()).receivedBytes shouldBe 5L

                val finResp = client.post("/api/v1/admin/imports/jellystat/uploads/js-up-1/finalize")
                finResp.status shouldBe HttpStatusCode.OK
                MiruJson.decodeFromString<FinalizeJellystatUploadResponse>(finResp.bodyAsText()).suggestedServerId shouldBe "jf-1"

                val runResp =
                    client.post("/api/v1/admin/imports/jellystat/uploads/js-up-1/run") {
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(RunJellystatImportRequest(dryRun = true, serverId = "jf-1")))
                    }
                runResp.status shouldBe HttpStatusCode.Accepted
                MiruJson.decodeFromString<JellystatImportJobResponse>(runResp.bodyAsText()).jobId shouldBe "js-job-1"

                client.get("/api/v1/admin/imports/jellystat/jobs/js-job-1").status shouldBe HttpStatusCode.OK
                client.delete("/api/v1/admin/imports/jellystat/jobs/js-job-1").status shouldBe HttpStatusCode.NoContent
                client.delete("/api/v1/admin/imports/jellystat/uploads/js-up-1").status shouldBe HttpStatusCode.NoContent
            }

            // USER principal gets 403
            testApplication {
                application {
                    install(ContentNegotiation) { json(MiruJson) }
                    installMiruAuthForTests(authService = viewerAuthService, authMode = AuthMode.NONE)
                    routing {
                        adminImportRoutes(
                            jellystatImportJobManager = StubJellystatJobManager(),
                            leadershipState = LeadershipState.ALWAYS_LEADER,
                        )
                    }
                }
                client.post("/api/v1/admin/imports/jellystat/uploads") {
                    contentType(ContentType.Application.Json)
                    setBody(MiruJson.encodeToString(CreateJellystatUploadRequest("b.jsonl")))
                }.status shouldBe HttpStatusCode.Forbidden
            }
        }
    })
