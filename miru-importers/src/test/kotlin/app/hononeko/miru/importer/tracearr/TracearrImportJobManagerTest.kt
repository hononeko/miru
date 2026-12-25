package app.hononeko.miru.importer.tracearr

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.port.StartTracearrImportRequest
import app.hononeko.miru.importer.port.TracearrImportJobStatus
import app.hononeko.miru.importer.port.TracearrServerMappingRequest
import app.hononeko.miru.importer.port.TracearrServerTargetMode
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.port.DbWritePriorityContext
import app.hononeko.miru.persistence.port.WritePriority
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

class TracearrImportJobManagerTest :
    FunSpec({
        test("executes async import job, enforces concurrency cap, emits webhooks, and supports cancellation") {
            val dir = Files.createTempDirectory("miru-tracearr-job-test-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val emitted = CopyOnWriteArrayList<WebhookEvent>()
            val gate = CompletableDeferred<Unit>()
            val observedPriority = AtomicReference<WritePriority?>(null)

            val blockingSource =
                object : TracearrDataSource {
                    override suspend fun inspect(): Either<MiruError, TracearrInspectSnapshot> =
                        Either.Right(
                            TracearrInspectSnapshot(
                                tracearrVersion = "2.5.0",
                                servers = listOf(TracearrSourceServer("t-1", "Plex", "plex", historical = true)),
                            ),
                        )

                    override suspend fun fetchUsers(
                        onRateLimitWait: (Long) -> Unit,
                    ): Either<MiruError, List<TracearrSourceUserIdentity>> {
                        observedPriority.set(currentCoroutineContext()[DbWritePriorityContext]?.priority)
                        gate.await()
                        return Either.Right(emptyList())
                    }

                    override suspend fun streamHistory(
                        tracearrServerId: String,
                        sinceMs: Long?,
                        onRateLimitWait: (Long) -> Unit,
                        onRow: suspend (TracearrSourceHistoryRow) -> Either<MiruError, Unit>,
                    ): Either<MiruError, Unit> =
                        onRow(
                            TracearrSourceHistoryRow(
                                id = "c-1",
                                referenceId = "c-1",
                                state = "stopped",
                                mediaType = "movie",
                                mediaTitle = "Inception",
                                ratingKey = "99",
                                startedAt = "2025-01-01T10:00:00Z",
                                stoppedAt = "2025-01-01T12:28:00Z",
                                watched = true,
                                user = TracearrHistoryUserRef(serverUserId = "su-1", username = "cobb"),
                            ),
                        )
                }

            val service =
                TracearrImporterService(
                    dataSourceFactory = TracearrDataSourceFactory { _, _ -> Either.Right(blockingSource) },
                    importPort =
                        MiruCanonicalHistoryImportPort(
                            mediaServerRepository = ExposedMediaServerRepository(handle),
                            userRepository = ExposedUserRepository(handle),
                            playbackHistoryRepository = ExposedPlaybackHistoryRepository(handle),
                        ),
                )
            val manager =
                TracearrImportJobManager(
                    tracearrImporterService = service,
                    webhookEmitter =
                        WebhookEmitter { event ->
                            emitted += event
                            true
                        },
                )

            try {
                val request =
                    StartTracearrImportRequest(
                        baseUrl = "http://tracearr.local:3000",
                        apiToken = "trr_pub_secret",
                        dryRun = false,
                        serverMappings = listOf(TracearrServerMappingRequest("t-1", TracearrServerTargetMode.CREATE_PLACEHOLDER)),
                    )

                val job = manager.startJob(request).shouldBeRight()
                job.status shouldBe TracearrImportJobStatus.RUNNING

                // Concurrency cap rejects second concurrent job with 409 Conflict
                manager.startJob(request).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

                // Release gate and wait for completion
                gate.complete(Unit)
                eventually(5.seconds) {
                    manager.getJob(job.jobId).shouldBeRight().status shouldBe TracearrImportJobStatus.COMPLETED
                }

                val finished = manager.getJob(job.jobId).shouldBeRight()
                finished.report?.historyImported shouldBe 1
                observedPriority.get() shouldBe WritePriority.BACKGROUND
                val webhook = emitted.filterIsInstance<WebhookEvent.ImportCompleted>().single()
                webhook.source shouldBe "tracearr"
                webhook.historyImported shouldBe 1

                // Delete finished job -> subsequent getJob returns 404
                manager.cancelOrDeleteJob(job.jobId).shouldBeRight()
                manager.getJob(job.jobId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            } finally {
                manager.stop()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("emits ImportFailed webhook with source=tracearr on upstream error and cancels active job cleanly") {
            val dir = Files.createTempDirectory("miru-tracearr-job-fail-test-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val emitted = CopyOnWriteArrayList<WebhookEvent>()

            val failingService =
                TracearrImporterService(
                    dataSourceFactory =
                        TracearrDataSourceFactory { _, _ ->
                            Either.Left(MiruError.UpstreamAuthError("tracearr", "bad token", detail = "Invalid Tracearr token"))
                        },
                    importPort =
                        MiruCanonicalHistoryImportPort(
                            mediaServerRepository = ExposedMediaServerRepository(handle),
                            userRepository = ExposedUserRepository(handle),
                            playbackHistoryRepository = ExposedPlaybackHistoryRepository(handle),
                        ),
                )
            val manager =
                TracearrImportJobManager(
                    tracearrImporterService = failingService,
                    webhookEmitter =
                        WebhookEmitter { event ->
                            emitted += event
                            true
                        },
                )

            try {
                val job =
                    manager
                        .startJob(
                            StartTracearrImportRequest(
                                baseUrl = "http://tracearr.local:3000",
                                apiToken = "trr_pub_bad",
                                serverMappings = listOf(TracearrServerMappingRequest("t-1", TracearrServerTargetMode.CREATE_PLACEHOLDER)),
                            ),
                        ).shouldBeRight()

                eventually(5.seconds) {
                    manager.getJob(job.jobId).shouldBeRight().status shouldBe TracearrImportJobStatus.FAILED
                }
                val failed = emitted.filterIsInstance<WebhookEvent.ImportFailed>().single()
                failed.source shouldBe "tracearr"
            } finally {
                manager.stop()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("stop cancels child scope without cancelling injected parent scope and supports restart") {
            val dir = Files.createTempDirectory("miru-tracearr-job-restart-test-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val parentScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val source =
                object : TracearrDataSource {
                    override suspend fun inspect(): Either<MiruError, TracearrInspectSnapshot> =
                        Either.Right(
                            TracearrInspectSnapshot(
                                tracearrVersion = "2.5.0",
                                servers = listOf(TracearrSourceServer("t-1", "Plex", "plex", historical = true)),
                            ),
                        )

                    override suspend fun fetchUsers(
                        onRateLimitWait: (Long) -> Unit,
                    ): Either<MiruError, List<TracearrSourceUserIdentity>> = Either.Right(emptyList())

                    override suspend fun streamHistory(
                        tracearrServerId: String,
                        sinceMs: Long?,
                        onRateLimitWait: (Long) -> Unit,
                        onRow: suspend (TracearrSourceHistoryRow) -> Either<MiruError, Unit>,
                    ): Either<MiruError, Unit> = Either.Right(Unit)
                }
            val service =
                TracearrImporterService(
                    dataSourceFactory = TracearrDataSourceFactory { _, _ -> Either.Right(source) },
                    importPort =
                        MiruCanonicalHistoryImportPort(
                            mediaServerRepository = ExposedMediaServerRepository(handle),
                            userRepository = ExposedUserRepository(handle),
                            playbackHistoryRepository = ExposedPlaybackHistoryRepository(handle),
                        ),
                )
            val manager = TracearrImportJobManager(tracearrImporterService = service, scope = parentScope)
            val request =
                StartTracearrImportRequest(
                    baseUrl = "http://tracearr.local:3000",
                    apiToken = "trr_pub_secret",
                    dryRun = true,
                    serverMappings = listOf(TracearrServerMappingRequest("t-1", TracearrServerTargetMode.CREATE_PLACEHOLDER)),
                )

            try {
                manager.stop()
                parentScope.isActive shouldBe true
                manager.startJob(request).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

                manager.start()
                val job = manager.startJob(request).shouldBeRight()
                eventually(5.seconds) {
                    manager.getJob(job.jobId).shouldBeRight().status shouldBe TracearrImportJobStatus.COMPLETED
                }
            } finally {
                manager.stop()
                parentScope.cancel()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("cancels active running job, handles unexpected exceptions, and prunes expired or overflowing completed jobs") {
            val dir = Files.createTempDirectory("miru-tracearr-job-edge-test-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            var nowMs = 1_000_000L
            var mode = "hang"
            val gate = CompletableDeferred<Unit>()
            val source =
                object : TracearrDataSource {
                    override suspend fun inspect(): Either<MiruError, TracearrInspectSnapshot> =
                        when (mode) {
                            "throw" -> throw IllegalStateException("unexpected crash")
                            "internal" -> Either.Left(MiruError.InternalError("internal boom", IllegalArgumentException("root")))
                            else ->
                                Either.Right(
                                    TracearrInspectSnapshot(
                                        tracearrVersion = "2.5.0",
                                        servers = listOf(TracearrSourceServer("t-1", "Plex", "plex", historical = true)),
                                    ),
                                )
                        }

                    override suspend fun fetchUsers(
                        onRateLimitWait: (Long) -> Unit,
                    ): Either<MiruError, List<TracearrSourceUserIdentity>> {
                        if (mode == "hang") gate.await()
                        return Either.Right(emptyList())
                    }

                    override suspend fun streamHistory(
                        tracearrServerId: String,
                        sinceMs: Long?,
                        onRateLimitWait: (Long) -> Unit,
                        onRow: suspend (TracearrSourceHistoryRow) -> Either<MiruError, Unit>,
                    ): Either<MiruError, Unit> = Either.Right(Unit)
                }
            val service =
                TracearrImporterService(
                    dataSourceFactory = TracearrDataSourceFactory { _, _ -> Either.Right(source) },
                    importPort =
                        MiruCanonicalHistoryImportPort(
                            mediaServerRepository = ExposedMediaServerRepository(handle),
                            userRepository = ExposedUserRepository(handle),
                            playbackHistoryRepository = ExposedPlaybackHistoryRepository(handle),
                        ),
                )
            val manager =
                TracearrImportJobManager(
                    tracearrImporterService = service,
                    completedJobTtlMs = 1_000L,
                    maxRetainedFinishedJobs = 2,
                    clock = { nowMs },
                )
            val req =
                StartTracearrImportRequest(
                    baseUrl = "http://tracearr.local:3000",
                    apiToken = "trr_pub_secret",
                    dryRun = false,
                    serverMappings =
                        listOf(
                            TracearrServerMappingRequest("t-1", TracearrServerTargetMode.CREATE_PLACEHOLDER, miruServerId = "  "),
                        ),
                )
            try {
                // Nonexistent job returns 404 on cancelOrDeleteJob
                manager.cancelOrDeleteJob("missing-job").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

                // Cancel active running job
                val activeJob = manager.startJob(req).shouldBeRight()
                manager.cancelOrDeleteJob(activeJob.jobId).shouldBeRight()
                manager.getJob(activeJob.jobId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

                // Unexpected exception fails job gracefully
                mode = "throw"
                val throwJob = manager.startJob(req).shouldBeRight()
                eventually(5.seconds) {
                    manager.getJob(throwJob.jobId).shouldBeRight().status shouldBe TracearrImportJobStatus.FAILED
                }

                // InternalError cause path (advance clock so throwJob is strictly oldest)
                nowMs += 10L
                mode = "internal"
                val errJob = manager.startJob(req).shouldBeRight()
                eventually(5.seconds) {
                    manager.getJob(errJob.jobId).shouldBeRight().status shouldBe TracearrImportJobStatus.FAILED
                }

                // Overflow maxRetainedJobs=2 evicts oldest completed job; advancing past TTL prunes remaining
                mode = "ok"
                nowMs += 100L
                val okJob = manager.startJob(req).shouldBeRight()
                eventually(5.seconds) {
                    manager.getJob(okJob.jobId).shouldBeRight().status shouldBe TracearrImportJobStatus.COMPLETED
                }
                manager.getJob(throwJob.jobId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

                nowMs += 5_000L
                manager.getJob(okJob.jobId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            } finally {
                gate.complete(Unit)
                manager.stop()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
