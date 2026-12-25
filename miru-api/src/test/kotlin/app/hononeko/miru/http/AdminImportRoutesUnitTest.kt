package app.hononeko.miru.http

import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.http.auth.installMiruAuthForTests
import app.hononeko.miru.importer.port.CreateTautulliUploadRequest
import app.hononeko.miru.importer.port.CreateTautulliUploadResponse
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.TautulliImportJobPort
import app.hononeko.miru.importer.port.TautulliUploadChunkResponse
import arrow.core.Either
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import io.mockk.coEvery
import io.mockk.mockk
import java.io.ByteArrayOutputStream

class AdminImportRoutesUnitTest :
    FunSpec({
        test("ByteReadChannel.asImportChunkReader streams arbitrary payloads into caller buffers without Ktor leakage") {
            val payload = ByteArray(10_000) { idx -> ((idx * 31) and 0xFF).toByte() }
            val reader = ByteReadChannel(payload).asImportChunkReader()
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(257)
            while (true) {
                val read = reader.readAvailable(buffer, 0, buffer.size)
                if (read < 0) break
                out.write(buffer, 0, read)
            }
            out.toByteArray() shouldBe payload
            reader.isClosedForRead shouldBe true

            // Empty channel returns -1 immediately; zero-length request on open channel returns 0
            val openReader = ByteReadChannel(byteArrayOf(42)).asImportChunkReader()
            openReader.readAvailable(buffer, 0, 0) shouldBe 0
            val emptyReader = ByteReadChannel(ByteArray(0)).asImportChunkReader()
            emptyReader.readAvailable(buffer, 0, buffer.size) shouldBe -1
        }

        test("adminImportRoutes delegates chunked upload endpoints cleanly to Ktor-free TautulliImportJobPort") {
            val admin =
                MiruPrincipal(
                    accountId = "acc-admin",
                    username = "admin",
                    role = MiruRole.ADMIN,
                    linkedMediaUserIds = emptySet(),
                    authSource = AuthSource.NO_AUTH,
                )
            val authService = mockk<AuthService>()
            coEvery { authService.resolveNoAuthAdmin() } returns Either.Right(admin)

            val capturedChunk = ByteArrayOutputStream()
            val jobPort = mockk<TautulliImportJobPort>()
            coEvery { jobPort.createUpload("tautulli.db", "identity", 12L) } returns
                Either.Right(
                    CreateTautulliUploadResponse(
                        uploadId = "up-1",
                        maxChunkBytes = 65_536L,
                        maxUncompressedBytes = 10_485_760L,
                        expiresAtMs = 2_000_000L,
                    ),
                )
            coEvery { jobPort.appendChunk("up-1", 0, any(), 12L) } coAnswers {
                val reader = thirdArg<ImportChunkReader>()
                val buf = ByteArray(4)
                while (true) {
                    val n = reader.readAvailable(buf, 0, buf.size)
                    if (n < 0) break
                    capturedChunk.write(buf, 0, n)
                }
                Either.Right(
                    TautulliUploadChunkResponse(
                        uploadId = "up-1",
                        chunkIndex = 0,
                        receivedBytes = capturedChunk.size().toLong(),
                    ),
                )
            }

            testApplication {
                application {
                    install(ContentNegotiation) { json(MiruJson) }
                    installMiruAuthForTests(authService = authService, authMode = AuthMode.NONE)
                    routing {
                        adminImportRoutes(tautulliImportJobManager = jobPort)
                    }
                }

                val createResp =
                    client.post("/api/v1/admin/imports/tautulli/uploads") {
                        contentType(ContentType.Application.Json)
                        setBody(
                            MiruJson.encodeToString(
                                CreateTautulliUploadRequest(
                                    fileName = "tautulli.db",
                                    contentEncoding = "identity",
                                    totalSizeBytes = 12L,
                                ),
                            ),
                        )
                    }
                createResp.status shouldBe HttpStatusCode.Created
                MiruJson.decodeFromString<CreateTautulliUploadResponse>(createResp.bodyAsText()).uploadId shouldBe "up-1"

                val chunkBytes = "SQLite3-test".encodeToByteArray()
                val chunkResp =
                    client.put("/api/v1/admin/imports/tautulli/uploads/up-1/chunks/0") {
                        contentType(ContentType.Application.OctetStream)
                        setBody(chunkBytes)
                    }
                chunkResp.status shouldBe HttpStatusCode.OK
                val ack = MiruJson.decodeFromString<TautulliUploadChunkResponse>(chunkResp.bodyAsText())
                ack.receivedBytes shouldBe 12L
                capturedChunk.toByteArray() shouldBe chunkBytes
            }
        }
    })
