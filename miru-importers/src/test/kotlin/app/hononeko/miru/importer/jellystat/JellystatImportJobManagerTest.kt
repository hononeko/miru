package app.hononeko.miru.importer.jellystat

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.JellystatBackupFormat
import app.hononeko.miru.importer.port.JellystatImportJobStatus
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

private class ByteArrayChunkReader(
    private val bytes: ByteArray,
) : ImportChunkReader {
    private var offset = 0

    override val isClosedForRead: Boolean
        get() = offset >= bytes.size

    override suspend fun readAvailable(
        dst: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (this.offset >= bytes.size) return -1
        val count = minOf(length, bytes.size - this.offset)
        bytes.copyInto(dst, destinationOffset = offset, startIndex = this.offset, endIndex = this.offset + count)
        this.offset += count
        return count
    }
}

class JellystatImportJobManagerTest :
    FunSpec({
        test("stages gzip upload, detects format & suggested server, runs dry-run then commit, and cleans up") {
            val tempDir = Files.createTempDirectory("miru-jellystat-job-test-")
            try {
                val stagingDir = tempDir.resolve("staging")
                val dbHandle =
                    DatabaseFactory
                        .createAndMigrate(DatabaseConfig.Sqlite(tempDir.resolve("miru.db").toString()))
                        .shouldBeRight()
                dbHandle.use { handle ->
                    val serverRepo = ExposedMediaServerRepository(handle)
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "jf-main",
                                name = "Main JF",
                                serverType = "jellyfin",
                                machineId = "aa11bb22cc33dd44ee55ff6677889900",
                                baseUrl = "http://jellyfin:8096",
                                encryptedToken = null,
                                createdAtMs = 1L,
                                updatedAtMs = 1L,
                            ),
                        ).shouldBeRight()
                    val port =
                        MiruCanonicalHistoryImportPort(
                            mediaServerRepository = serverRepo,
                            userRepository = ExposedUserRepository(handle),
                            playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                            historyReadRepository = ExposedHistoryReadRepository(handle),
                        )
                    val service = JellystatImporterService(importPort = port)
                    val emittedWebhooks = mutableListOf<WebhookEvent>()
                    val manager =
                        JellystatImportJobManager(
                            jellystatImporterService = service,
                            stagingDir = stagingDir,
                            webhookEmitter = WebhookEmitter { emittedWebhooks.add(it) },
                        )
                    manager.start()

                    val payload =
                        buildString {
                            appendLine("""{"type":"row","table":"jf_users","data":{"Id":"u-1","Name":"Alice"}}""")
                            append(
                                """{"type":"row","table":"jf_playback_activity","data":{"Id":"1","UserId":"u-1",""" +
                                    """"UserName":"Alice","ServerId":"AA11BB22-CC33-DD44-EE55-FF6677889900",""" +
                                    """"NowPlayingItemId":"m-1","NowPlayingItemName":"Dune",""" +
                                    """"NowPlayingItemType":"Movie","PlaybackDuration":3600,""" +
                                    """"ActivityDateInserted":"2025-05-01T20:00:00Z"}}""",
                            )
                        }
                    val gzipped =
                        ByteArrayOutputStream().use { bos ->
                            GZIPOutputStream(bos).use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                            bos.toByteArray()
                        }

                    val created = manager.createUpload("backup.jsonl.gz", "gzip", null).shouldBeRight()
                    manager.appendChunk(
                        created.uploadId,
                        0,
                        ByteArrayChunkReader(gzipped),
                        gzipped.size.toLong(),
                    ).shouldBeRight()

                    val finalized = manager.finalizeUpload(created.uploadId).shouldBeRight()
                    finalized.detectedFormat shouldBe JellystatBackupFormat.JSONL
                    finalized.suggestedServerId shouldBe "jf-main"

                    // Dry run keeps staged upload alive
                    val dryJob = manager.startJob(created.uploadId, dryRun = true, serverId = "jf-main").shouldBeRight()
                    var drySnap = manager.getJob(dryJob.jobId).shouldBeRight()
                    repeat(50) {
                        if (drySnap.status != JellystatImportJobStatus.RUNNING) return@repeat
                        delay(20)
                        drySnap = manager.getJob(dryJob.jobId).shouldBeRight()
                    }
                    drySnap.status shouldBe JellystatImportJobStatus.COMPLETED
                    drySnap.report.shouldNotBeNull().historyImported shouldBe 1

                    // Commit reuses the same upload and deletes it when finished
                    val commitJob = manager.startJob(created.uploadId, dryRun = false, serverId = "jf-main").shouldBeRight()
                    var commitSnap = manager.getJob(commitJob.jobId).shouldBeRight()
                    repeat(50) {
                        if (commitSnap.status != JellystatImportJobStatus.RUNNING) return@repeat
                        delay(20)
                        commitSnap = manager.getJob(commitJob.jobId).shouldBeRight()
                    }
                    commitSnap.status shouldBe JellystatImportJobStatus.COMPLETED
                    commitSnap.report.shouldNotBeNull().historyImported shouldBe 1

                    val completedWebhooks = emittedWebhooks.filterIsInstance<WebhookEvent.ImportCompleted>()
                    completedWebhooks.shouldHaveSize(2)
                    completedWebhooks.map { it.source } shouldBe listOf("jellystat", "jellystat")

                    // Staged upload removed after commit
                    manager.finalizeUpload(created.uploadId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                    manager.cancelOrDeleteJob(dryJob.jobId).shouldBeRight()
                    manager.cancelOrDeleteJob(commitJob.jobId).shouldBeRight()

                    // Sweep orphan files + stop
                    Files.createDirectories(stagingDir)
                    Files.writeString(stagingDir.resolve("miru-jellystat-staged-orphan.json"), "{}")
                    manager.start()
                    Files.list(stagingDir).use { it.toList().size } shouldBe 0
                    manager.stop()
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }
    })
