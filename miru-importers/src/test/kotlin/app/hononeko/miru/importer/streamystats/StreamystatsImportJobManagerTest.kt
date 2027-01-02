package app.hononeko.miru.importer.streamystats

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.RunStreamystatsImportRequest
import app.hononeko.miru.importer.port.StreamystatsImportJobStatus
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

private fun readerFor(bytes: ByteArray): ImportChunkReader =
    object : ImportChunkReader {
        private var pos = 0
        override val isClosedForRead: Boolean get() = pos >= bytes.size

        override suspend fun readAvailable(
            dst: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            if (isClosedForRead) return -1
            val n = minOf(length, bytes.size - pos)
            System.arraycopy(bytes, pos, dst, offset, n)
            pos += n
            return n
        }
    }

class StreamystatsImportJobManagerTest :
    FunSpec({
        test("inspects upload, retains staged file after dry-run, deletes after commit, emits webhook/notification") {
            val dir = Files.createTempDirectory("miru-streamystats-job-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val webhooks = CopyOnWriteArrayList<WebhookEvent>()
            val notifications = CopyOnWriteArrayList<UserNotification>()
            val coordinator = ImportOperationCoordinator()
            val manager =
                StreamystatsImportJobManager(
                    streamystatsImporterService =
                        StreamystatsImporterService(
                            importPort =
                                MiruCanonicalHistoryImportPort(
                                    mediaServerRepository = ExposedMediaServerRepository(db),
                                    userRepository = ExposedUserRepository(db),
                                    playbackHistoryRepository = ExposedPlaybackHistoryRepository(db),
                                ),
                        ),
                    stagingDir = dir.resolve("staging"),
                    webhookEmitter = WebhookEmitter { webhooks.add(it) },
                    userNotificationEmitter = UserNotificationEmitter { notifications += it },
                    importCoordinator = coordinator,
                )
            manager.start()
            try {
                val payload = sampleBackupJson().toByteArray(Charsets.UTF_8)
                val up = manager.createUpload("backup.json", "identity", payload.size.toLong()).shouldBeRight()
                manager.appendChunk(up.uploadId, 0, readerFor(payload), payload.size.toLong()).shouldBeRight()
                manager.finalizeUpload(up.uploadId).shouldBeRight()

                val inspected = manager.inspectUpload(up.uploadId).shouldBeRight()
                inspected.totalSessionsScanned shouldBe 3L
                inspected.inferredPlayCount shouldBe 1L

                // Dry run completes and retains upload for follow-up commit
                val dryJob =
                    manager
                        .startJob(up.uploadId, RunStreamystatsImportRequest(dryRun = true), actorAccountId = "acc-1")
                        .shouldBeRight()
                val dryDone =
                    withTimeout(10.seconds) {
                        var current = dryJob
                        while (current.status == StreamystatsImportJobStatus.RUNNING) {
                            delay(25)
                            current = manager.getJob(dryJob.jobId).shouldBeRight()
                        }
                        current
                    }
                dryDone.status shouldBe StreamystatsImportJobStatus.COMPLETED
                dryDone.report?.historyImported shouldBe 1

                // Single-flight coordinator conflict blocks mutating job while another holds lease
                val externalLease = coordinator.tryAcquire("other import", "other:1").shouldBeRight()
                manager.startJob(up.uploadId, RunStreamystatsImportRequest(dryRun = false)).shouldBeLeft()
                externalLease.release()

                // Real commit deletes upload on completion
                val realJob =
                    manager
                        .startJob(up.uploadId, RunStreamystatsImportRequest(dryRun = false), actorAccountId = "acc-1")
                        .shouldBeRight()
                val realDone =
                    withTimeout(10.seconds) {
                        var current = realJob
                        while (current.status == StreamystatsImportJobStatus.RUNNING) {
                            delay(25)
                            current = manager.getJob(realJob.jobId).shouldBeRight()
                        }
                        current
                    }
                realDone.status shouldBe StreamystatsImportJobStatus.COMPLETED
                realDone.report?.historyImported shouldBe 1
                manager.inspectUpload(up.uploadId).shouldBeLeft()
                val completedWebhooks = webhooks.filterIsInstance<WebhookEvent.ImportCompleted>()
                completedWebhooks.shouldHaveSize(2)
                completedWebhooks.map { it.source } shouldBe listOf("streamystats", "streamystats")
                notifications.shouldHaveSize(2)

                manager.cancelOrDeleteJob(realJob.jobId).shouldBeRight()
                manager.getJob(realJob.jobId).shouldBeLeft()
            } finally {
                manager.stop()
                db.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
