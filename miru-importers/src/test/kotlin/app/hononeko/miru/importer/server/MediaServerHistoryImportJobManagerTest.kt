package app.hononeko.miru.importer.server

import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerHistoryEntry
import app.hononeko.miru.adapter.MediaServerHistoryPage
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.ServerHistoryImportJobStatus
import app.hononeko.miru.importer.port.StartServerHistoryImportRequest
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.absolutePathString
import kotlin.time.Duration.Companion.seconds

class MediaServerHistoryImportJobManagerTest :
    FunSpec({
        test("enforces single-flight concurrency, emits <serverType>-native webhooks, supports cancel, and evicts expired jobs") {
            val dir = Files.createTempDirectory("miru-server-hist-mgr-test-")
            val dbPath = dir.resolve("miru.db").absolutePathString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val nowMs = AtomicLong(1_750_000_000_000L)
            val events = CopyOnWriteArrayList<WebhookEvent>()
            val emitter = WebhookEmitter { event -> events.add(event) }
            val gate = CompletableDeferred<Unit>()
            var shouldFail = false

            try {
                ExposedMediaServerRepository(handle)
                    .upsert(
                        MediaServerRecord(
                            id = "srv-silo",
                            slug = "silo",
                            name = "Home Silo",
                            serverType = "silo",
                            machineId = "mid-silo",
                            baseUrl = "http://silo:8080",
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                    ).shouldBeRight()

                val adapter =
                    StubHistoryAdapter(
                        "silo",
                        MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.PER_PLAY_LOG),
                    ) { _, _, _, _ ->
                        gate.await()
                        if (shouldFail) {
                            Either.Left(MiruError.UpstreamUnavailable("silo", "Upstream down"))
                        } else {
                            MediaServerHistoryPage(
                                items =
                                    listOf(
                                        MediaServerHistoryEntry(
                                            sourcePlayId = "sess-1",
                                            userExternalId = "p-1",
                                            userName = "laura",
                                            media = StreamMedia("m-1", MediaType.MOVIE, "Dune", librarySectionId = "1"),
                                            startedAtMs = 1_750_000_000_000L,
                                            stoppedAtMs = 1_750_005_000_000L,
                                            watchedDurationSec = 5_000,
                                            reportedWatched = true,
                                        ),
                                    ),
                            ).right()
                        }
                    }

                val service = createServerHistoryTestService(handle, mapOf("srv-silo" to adapter), clock = { nowMs.get() })
                val manager =
                    MediaServerHistoryImportJobManager(
                        importerService = service,
                        maxConcurrentJobs = 1,
                        completedJobTtlMs = 60_000L,
                        clock = { nowMs.get() },
                        webhookEmitter = emitter,
                    )

                try {
                    val started = manager.startJob("silo", StartServerHistoryImportRequest(dryRun = false)).shouldBeRight()
                    started.status shouldBe ServerHistoryImportJobStatus.RUNNING
                    started.serverId shouldBe "srv-silo"

                    // Single-flight conflict while job is running
                    manager
                        .startJob("silo", StartServerHistoryImportRequest(dryRun = true))
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.Conflict>()

                    // Mismatched serverRef hides job
                    manager.getJob("other-server", started.jobId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

                    gate.complete(Unit)
                    eventually(5.seconds) {
                        val done = manager.getJob("silo", started.jobId).shouldBeRight()
                        done.status shouldBe ServerHistoryImportJobStatus.COMPLETED
                        done.report?.playsImported shouldBe 1
                    }

                    val completedWebhook = events.filterIsInstance<WebhookEvent.ImportCompleted>().single()
                    completedWebhook.source shouldBe "silo-native"
                    completedWebhook.serverId shouldBe "srv-silo"
                    completedWebhook.historyImported shouldBe 1

                    // TTL eviction after completedJobTtlMs
                    nowMs.addAndGet(120_000L)
                    manager.getJob("silo", started.jobId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

                    // Upstream failure emits ImportFailed webhook with source = "silo-native"
                    shouldFail = true
                    val failedStart = manager.startJob("srv-silo", StartServerHistoryImportRequest(dryRun = true)).shouldBeRight()
                    eventually(5.seconds) {
                        val snap = manager.getJob("srv-silo", failedStart.jobId).shouldBeRight()
                        snap.status shouldBe ServerHistoryImportJobStatus.FAILED
                    }
                    val failedWebhook = events.filterIsInstance<WebhookEvent.ImportFailed>().single()
                    failedWebhook.source shouldBe "silo-native"
                    failedWebhook.serverId shouldBe "srv-silo"

                    manager.cancelOrDeleteJob("srv-silo", failedStart.jobId).shouldBeRight()
                    manager.getJob("srv-silo", failedStart.jobId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                } finally {
                    manager.stop()
                }

                // Stopped manager rejects new jobs until start() is called
                manager.startJob("silo", StartServerHistoryImportRequest()).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                manager.start()
                shouldFail = false
                val restarted = manager.startJob("silo", StartServerHistoryImportRequest(dryRun = true)).shouldBeRight()
                eventually(5.seconds) {
                    manager.getJob("silo", restarted.jobId).shouldBeRight().status shouldBe ServerHistoryImportJobStatus.COMPLETED
                }
                manager.stop()
            } finally {
                handle.close()
            }
        }

        test("cooperative cancellation via cancelOrDeleteJob stops a running job without emitting ImportFailed") {
            val dir = Files.createTempDirectory("miru-server-hist-cancel-test-")
            val dbPath = dir.resolve("miru.db").absolutePathString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val events = CopyOnWriteArrayList<WebhookEvent>()
            val startedFetching = CompletableDeferred<Unit>()
            val neverEnding = CompletableDeferred<Unit>()

            try {
                ExposedMediaServerRepository(handle)
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            slug = "plex",
                            name = "Plex",
                            serverType = "plex",
                            machineId = "mid-plex",
                            baseUrl = "http://plex:32400",
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                    ).shouldBeRight()

                val adapter =
                    StubHistoryAdapter(
                        "plex",
                        MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.PER_PLAY_LOG),
                    ) { _, _, _, _ ->
                        startedFetching.complete(Unit)
                        neverEnding.await()
                        MediaServerHistoryPage(emptyList()).right()
                    }
                val manager =
                    MediaServerHistoryImportJobManager(
                        importerService = createServerHistoryTestService(handle, mapOf("srv-plex" to adapter)),
                        webhookEmitter = WebhookEmitter { event -> events.add(event) },
                    )
                try {
                    val job = manager.startJob("plex", StartServerHistoryImportRequest(dryRun = true)).shouldBeRight()
                    startedFetching.await()
                    manager.cancelOrDeleteJob("plex", job.jobId).shouldBeRight()
                    manager.getJob("plex", job.jobId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                    events.filterIsInstance<WebhookEvent.ImportFailed>() shouldHaveSize 0
                } finally {
                    manager.stop()
                }
            } finally {
                handle.close()
            }
        }
    })
