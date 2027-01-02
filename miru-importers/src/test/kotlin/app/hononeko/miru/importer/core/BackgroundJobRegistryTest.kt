package app.hononeko.miru.importer.core

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.persistence.port.DbWritePriorityContext
import app.hononeko.miru.persistence.port.WritePriority
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private data class SampleProgress(
    val phase: String,
    val count: Int = 0,
)

private data class SampleReport(
    val total: Int,
)

class BackgroundJobRegistryTest :
    FunSpec({
        test("executes jobs with background SQLite write priority, lease exclusion, progress finalization, and webhooks") {
            val nowMs = AtomicLong(1_000_000L)
            val coordinator = ImportOperationCoordinator()
            val emitted = CopyOnWriteArrayList<WebhookEvent>()
            val capturedPriority = AtomicReference<WritePriority?>(null)
            val gate = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()

            val registry =
                BackgroundJobRegistry<SampleProgress, SampleReport>(
                    scopeName = "test-bg-jobs",
                    resourceName = "SampleJob",
                    shuttingDownMessage = "shutting down",
                    maxConcurrentJobs = 2,
                    clock = nowMs::get,
                    webhookEmitter = WebhookEmitter { emitted.add(it) },
                    importCoordinator = coordinator,
                )

            try {
                // External lease blocks submission with 409 Conflict
                val externalLease = coordinator.tryAcquire("other import", "other:1").shouldBeRight()
                registry
                    .submit(
                        BackgroundJobSpec(
                            initialProgress = SampleProgress("INIT"),
                            leaseSpec = BackgroundJobLeaseSpec("sample import", "sample:blocked"),
                            cancelledMessage = "cancelled",
                            unexpectedErrorMessage = "boom",
                            logLabel = "sample",
                            execute = { Either.Right(SampleReport(1)) },
                        ),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Conflict>()
                    .message shouldContain "other import"
                externalLease.release()

                val submitted =
                    registry
                        .submit(
                            BackgroundJobSpec(
                                jobId = "job-1",
                                initialProgress = SampleProgress("INIT"),
                                leaseSpec = BackgroundJobLeaseSpec("sample import", "sample:job-1"),
                                cancelledMessage = "cancelled",
                                unexpectedErrorMessage = "boom",
                                logLabel = "sample",
                                finalizeProgress = { _, report -> SampleProgress("DONE", report.total) },
                                onCompletedWebhook = { completion ->
                                    WebhookEvent.ImportCompleted(
                                        serverId = "srv-1",
                                        jobId = completion.jobId,
                                        dryRun = false,
                                        usersUpserted = 1,
                                        historyImported = completion.report.total,
                                        historySkippedDuplicate = 0,
                                        malformedRows = 0,
                                        durationMs = completion.durationMs,
                                        timestampMs = completion.finishedAtMs,
                                        source = "sample",
                                    )
                                },
                                execute = { ctx ->
                                    capturedPriority.set(currentCoroutineContext()[DbWritePriorityContext]?.priority)
                                    ctx.updateProgress(SampleProgress("WORKING", 2))
                                    started.complete(Unit)
                                    gate.await()
                                    Either.Right(SampleReport(5))
                                },
                            ),
                        ).shouldBeRight()

                submitted.jobId shouldBe "job-1"
                submitted.status shouldBe BackgroundJobStatus.QUEUED

                started.await()
                eventually(5.seconds) {
                    val running = registry.get("job-1").shouldBeRight()
                    running.status shouldBe BackgroundJobStatus.RUNNING
                    running.progress shouldBe SampleProgress("WORKING", 2)
                }
                registry.hasActiveJob() shouldBe true
                coordinator.currentActiveOperation() shouldBe "sample import"

                // Second mutating job rejected by shared coordinator
                registry
                    .submit(
                        BackgroundJobSpec(
                            initialProgress = SampleProgress("INIT"),
                            leaseSpec = BackgroundJobLeaseSpec("sample 2", "sample:2"),
                            cancelledMessage = "cancelled",
                            unexpectedErrorMessage = "boom",
                            logLabel = "sample",
                            execute = { Either.Right(SampleReport(1)) },
                        ),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Conflict>()

                nowMs.addAndGet(2_500L)
                gate.complete(Unit)

                eventually(5.seconds) {
                    registry.get("job-1").shouldBeRight().status shouldBe BackgroundJobStatus.COMPLETED
                }
                val done = registry.get("job-1").shouldBeRight()
                done.progress shouldBe SampleProgress("DONE", 5)
                done.report shouldBe SampleReport(5)
                done.finishedAtMs shouldBe 1_002_500L
                capturedPriority.get() shouldBe WritePriority.BACKGROUND
                coordinator.currentActiveOperation().shouldBeNull()

                val webhook = emitted.filterIsInstance<WebhookEvent.ImportCompleted>().single()
                webhook.durationMs shouldBe 2_500L
                webhook.historyImported shouldBe 5

                // Opting out of background write priority leaves DbWritePriorityContext unset
                val noPriorityCaptured = AtomicReference<WritePriority?>(WritePriority.HIGH)
                val noPrioJob =
                    registry
                        .submit(
                            BackgroundJobSpec(
                                initialProgress = SampleProgress("INIT"),
                                useBackgroundWritePriority = false,
                                cancelledMessage = "cancelled",
                                unexpectedErrorMessage = "boom",
                                logLabel = "sample",
                                execute = {
                                    noPriorityCaptured.set(currentCoroutineContext()[DbWritePriorityContext]?.priority)
                                    Either.Right(SampleReport(0))
                                },
                            ),
                        ).shouldBeRight()
                eventually(5.seconds) {
                    registry.get(noPrioJob.jobId).shouldBeRight().status shouldBe BackgroundJobStatus.COMPLETED
                }
                noPriorityCaptured.get().shouldBeNull()
            } finally {
                gate.complete(Unit)
                registry.stop()
            }
        }

        test("records NonCancellable failures for MiruError, unexpected exceptions, and sanitized secrets with webhooks") {
            val nowMs = AtomicLong(2_000_000L)
            val coordinator = ImportOperationCoordinator()
            val emitted = CopyOnWriteArrayList<WebhookEvent>()
            val failedCallbacks = CopyOnWriteArrayList<Triple<String, Long, Boolean>>()

            val registry =
                BackgroundJobRegistry<SampleProgress, SampleReport>(
                    scopeName = "test-fail-jobs",
                    resourceName = "SampleJob",
                    shuttingDownMessage = "shutting down",
                    clock = nowMs::get,
                    webhookEmitter = WebhookEmitter { emitted.add(it) },
                    importCoordinator = coordinator,
                )

            try {
                // 1. PersistenceError Left -> ProblemDetails + ImportFailed webhook + lease released
                val errJob =
                    registry
                        .submit(
                            BackgroundJobSpec(
                                jobId = "err-1",
                                initialProgress = SampleProgress("INIT"),
                                leaseSpec = BackgroundJobLeaseSpec("fail op", "fail:1"),
                                cancelledMessage = "cancelled",
                                unexpectedErrorMessage = "fallback",
                                logLabel = "fail test",
                                onFailed = { id, ts, cancelled -> failedCallbacks += Triple(id, ts, cancelled) },
                                onFailedWebhook = { failure ->
                                    WebhookEvent.ImportFailed(
                                        serverId = "srv-1",
                                        jobId = failure.jobId,
                                        dryRun = false,
                                        reason = failure.problem.detail,
                                        durationMs = failure.durationMs,
                                        timestampMs = failure.finishedAtMs,
                                        source = "sample",
                                    )
                                },
                                execute = {
                                    Either.Left(MiruError.PersistenceError("import", "DB locked", RuntimeException("busy")))
                                },
                            ),
                        ).shouldBeRight()

                eventually(5.seconds) {
                    registry.get(errJob.jobId).shouldBeRight().status shouldBe BackgroundJobStatus.FAILED
                }
                val errSnap = registry.get(errJob.jobId).shouldBeRight()
                errSnap.error.shouldNotBeNull().status shouldBe 500
                coordinator.currentActiveOperation().shouldBeNull()
                emitted.filterIsInstance<WebhookEvent.ImportFailed>() shouldHaveSize 1
                failedCallbacks.single() shouldBe Triple("err-1", 2_000_000L, false)

                // 2. Unexpected exception with secret sanitizer -> sanitized log & ProblemDetails, no secret leak
                val secretToken = TestCredentials.apiKey(prefix = "tautulli", seed = "bg-sanitize")
                val sanitizedMessages = CopyOnWriteArrayList<String>()
                val sanitizedJob =
                    registry
                        .submit(
                            BackgroundJobSpec(
                                jobId = "err-2",
                                initialProgress = SampleProgress("INIT"),
                                leaseSpec = BackgroundJobLeaseSpec("sanitized op", "fail:2"),
                                cancelledMessage = "cancelled",
                                unexpectedErrorMessage = "fallback",
                                logLabel = "sanitized test",
                                sanitizeUnexpectedError = { ex ->
                                    val scrubbed = (ex.message ?: "fallback").replace(secretToken, "***")
                                    sanitizedMessages += scrubbed
                                    scrubbed to null
                                },
                                execute = { throw IllegalStateException("Request failed with key=$secretToken") },
                            ),
                        ).shouldBeRight()

                eventually(5.seconds) {
                    registry.get(sanitizedJob.jobId).shouldBeRight().status shouldBe BackgroundJobStatus.FAILED
                }
                val sanitizedError = registry.get(sanitizedJob.jobId).shouldBeRight().error.shouldNotBeNull()
                sanitizedError.status shouldBe 500
                sanitizedError.detail shouldNotContain secretToken
                sanitizedError.detail shouldBe "An unexpected internal error occurred"
                sanitizedMessages.single() shouldContain "***"
                sanitizedMessages.single() shouldNotContain secretToken
                coordinator.currentActiveOperation().shouldBeNull()

                // 3. Default unexpected exception without sanitizer
                val rawThrowJob =
                    registry
                        .submit(
                            BackgroundJobSpec(
                                jobId = "err-3",
                                initialProgress = SampleProgress("INIT"),
                                cancelledMessage = "cancelled",
                                unexpectedErrorMessage = "fallback message",
                                logLabel = "raw throw",
                                execute = { throw IllegalStateException() },
                            ),
                        ).shouldBeRight()
                eventually(5.seconds) {
                    registry.get(rawThrowJob.jobId).shouldBeRight().status shouldBe BackgroundJobStatus.FAILED
                }
                val rawError = registry.get(rawThrowJob.jobId).shouldBeRight().error.shouldNotBeNull()
                rawError.status shouldBe 500
                rawError.detail shouldBe "An unexpected internal error occurred"
            } finally {
                registry.stop()
            }
        }

        test("supports cooperative cancel (retaining CANCELLED snapshot), cancelOrDelete, timeout deferral, and predicate scoping") {
            val coordinator = ImportOperationCoordinator()
            val emitted = CopyOnWriteArrayList<WebhookEvent>()
            val removedIds = CopyOnWriteArrayList<String>()
            val evictedIds = CopyOnWriteArrayList<String>()
            val started = CompletableDeferred<Unit>()
            val neverEnds = CompletableDeferred<Unit>()

            val registry =
                BackgroundJobRegistry<SampleProgress, SampleReport>(
                    scopeName = "test-cancel-jobs",
                    resourceName = "SampleJob",
                    shuttingDownMessage = "shutting down",
                    cancelJoinTimeout = 100.milliseconds,
                    webhookEmitter = WebhookEmitter { emitted.add(it) },
                    importCoordinator = coordinator,
                    onJobEvicted = { evictedIds += it },
                )

            try {
                // Cancel running job -> records CANCELLED without failure webhook and releases lease
                val job1 =
                    registry
                        .submit(
                            BackgroundJobSpec(
                                jobId = "cancel-1",
                                initialProgress = SampleProgress("RUNNING"),
                                leaseSpec = BackgroundJobLeaseSpec("cancel op", "cancel:1"),
                                cancelledMessage = "Job was cancelled by admin",
                                unexpectedErrorMessage = "boom",
                                logLabel = "cancel test",
                                onFailedWebhook = { f ->
                                    WebhookEvent.ImportFailed(
                                        serverId = null,
                                        jobId = f.jobId,
                                        dryRun = false,
                                        reason = f.problem.detail,
                                        durationMs = f.durationMs,
                                        timestampMs = f.finishedAtMs,
                                        source = "sample",
                                    )
                                },
                                execute = {
                                    started.complete(Unit)
                                    neverEnds.await()
                                    Either.Right(SampleReport(0))
                                },
                            ),
                        ).shouldBeRight()

                started.await()
                // Mismatched predicate hides job on get/cancel/cancelOrDelete
                registry.get(job1.jobId) { false }.shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                registry.cancel(job1.jobId) { false }.shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                registry.cancelOrDelete(job1.jobId) { false }.shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

                val cancelledSnap = registry.cancel(job1.jobId).shouldBeRight()
                cancelledSnap.status shouldBe BackgroundJobStatus.CANCELLED
                cancelledSnap.error.shouldNotBeNull().detail shouldContain "cancelled by admin"
                coordinator.currentActiveOperation().shouldBeNull()
                emitted shouldHaveSize 0

                // cancelOrDelete removes snapshot and fires onRemoved + onJobEvicted
                registry.cancelOrDelete(job1.jobId).shouldBeRight()
                registry.get(job1.jobId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                evictedIds shouldBe listOf("cancel-1")

                // Uncancellable cleanup block exercises timeout deferral in cancelAndAwaitIncomplete & cancelOrDelete
                val blockRelease = CompletableDeferred<Unit>()
                val entered = CompletableDeferred<Unit>()
                val slowJob =
                    registry
                        .submit(
                            BackgroundJobSpec(
                                jobId = "slow-1",
                                initialProgress = SampleProgress("RUN"),
                                leaseSpec = BackgroundJobLeaseSpec("slow op", "slow:1"),
                                cancelledMessage = "cancelled",
                                unexpectedErrorMessage = "boom",
                                logLabel = "slow",
                                onRemoved = { removedIds += it },
                                execute = {
                                    withContext(NonCancellable) {
                                        entered.complete(Unit)
                                        blockRelease.await()
                                    }
                                    Either.Right(SampleReport(1))
                                },
                            ),
                        ).shouldBeRight()

                entered.await()
                val incomplete = registry.cancelAndAwaitIncomplete(slowJob.jobId)
                incomplete.shouldNotBeNull()
                registry.cancelOrDelete(slowJob.jobId).shouldBeRight()
                // Deferred removal completes once uninterruptible block finishes
                blockRelease.complete(Unit)
                eventually(5.seconds) {
                    removedIds shouldBe listOf("slow-1")
                    coordinator.currentActiveOperation().shouldBeNull()
                    registry.get(slowJob.jobId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                }
            } finally {
                neverEnds.complete(Unit)
                registry.stop()
            }
        }

        test("throttles progress updates while allowing bypass transitions, and enforces TTL and max-count eviction") {
            val nowMs = AtomicLong(10_000L)
            val evicted = CopyOnWriteArrayList<String>()
            val gate = CompletableDeferred<Unit>()
            val step = AtomicInteger(0)

            val registry =
                BackgroundJobRegistry<SampleProgress, SampleReport>(
                    scopeName = "test-throttle-evict",
                    resourceName = "SampleJob",
                    shuttingDownMessage = "shutting down",
                    completedJobTtlMs = 5_000L,
                    maxRetainedFinishedJobs = 2,
                    progressThrottleMs = 1_000L,
                    clock = nowMs::get,
                    onJobEvicted = { evicted += it },
                )

            try {
                val throttled =
                    registry
                        .submit(
                            BackgroundJobSpec(
                                jobId = "throttle-1",
                                initialProgress = SampleProgress("INIT", 0),
                                cancelledMessage = "cancelled",
                                unexpectedErrorMessage = "boom",
                                logLabel = "throttle",
                                shouldBypassProgressThrottle = { prev, next -> prev.phase != next.phase },
                                execute = { ctx ->
                                    // First update always applies (t=10_000)
                                    ctx.updateProgress(SampleProgress("READ", 1))
                                    // Within throttle window (t=10_500) same phase -> dropped
                                    nowMs.set(10_500L)
                                    ctx.updateProgress(SampleProgress("READ", 2))
                                    step.set(1)
                                    gate.await()
                                    // Phase change bypasses throttle even at t=10_500
                                    ctx.updateProgress(SampleProgress("WRITE", 3))
                                    // After throttle window (t=12_000) -> applied
                                    nowMs.set(12_000L)
                                    ctx.updateProgress(SampleProgress("WRITE", 4))
                                    Either.Right(SampleReport(4))
                                },
                            ),
                        ).shouldBeRight()

                eventually(5.seconds) {
                    step.get() shouldBe 1
                }
                registry.get(throttled.jobId).shouldBeRight().progress shouldBe SampleProgress("READ", 1)
                gate.complete(Unit)
                eventually(5.seconds) {
                    registry.get(throttled.jobId).shouldBeRight().status shouldBe BackgroundJobStatus.COMPLETED
                }
                registry.get(throttled.jobId).shouldBeRight().progress shouldBe SampleProgress("WRITE", 4)

                // Submit two more finished jobs -> maxRetainedFinishedJobs=2 evicts oldest ("throttle-1")
                nowMs.set(13_000L)
                registry
                    .submit(
                        BackgroundJobSpec(
                            jobId = "cap-2",
                            initialProgress = SampleProgress("INIT"),
                            cancelledMessage = "c",
                            unexpectedErrorMessage = "e",
                            logLabel = "cap",
                            execute = { Either.Right(SampleReport(2)) },
                        ),
                    ).shouldBeRight()
                eventually(5.seconds) {
                    registry.get("cap-2").shouldBeRight().status shouldBe BackgroundJobStatus.COMPLETED
                }

                nowMs.set(14_000L)
                registry
                    .submit(
                        BackgroundJobSpec(
                            jobId = "cap-3",
                            initialProgress = SampleProgress("INIT"),
                            cancelledMessage = "c",
                            unexpectedErrorMessage = "e",
                            logLabel = "cap",
                            execute = { Either.Right(SampleReport(3)) },
                        ),
                    ).shouldBeRight()
                eventually(5.seconds) {
                    registry.get("cap-3").shouldBeRight().status shouldBe BackgroundJobStatus.COMPLETED
                }

                registry.get("throttle-1").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                registry.get("cap-2").shouldBeRight()
                registry.get("cap-3").shouldBeRight()
                evicted shouldBe listOf("throttle-1")

                // Advance past TTL -> purges cap-2 and cap-3
                nowMs.set(20_000L)
                registry.get("cap-2").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                registry.get("cap-3").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                evicted shouldBe listOf("throttle-1", "cap-2", "cap-3")
            } finally {
                gate.complete(Unit)
                registry.stop()
            }
        }

        test("stopAll drains multiple registries without cancelling parent scope and start re-enables submissions") {
            val parentScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val sharedLock = Any()
            val r1 =
                BackgroundJobRegistry<SampleProgress, SampleReport>(
                    scopeName = "reg-1",
                    resourceName = "Job1",
                    shuttingDownMessage = "r1 stopping",
                    parentScope = parentScope,
                    stateLock = sharedLock,
                )
            val r2 =
                BackgroundJobRegistry<SampleProgress, SampleReport>(
                    scopeName = "reg-2",
                    resourceName = "Job2",
                    shuttingDownMessage = "r2 stopping",
                    parentScope = parentScope,
                    stateLock = sharedLock,
                )
            val started1 = CompletableDeferred<Unit>()
            val started2 = CompletableDeferred<Unit>()
            try {
                r1
                    .submit(
                        BackgroundJobSpec(
                            jobId = "j1",
                            initialProgress = SampleProgress("RUN"),
                            cancelledMessage = "c",
                            unexpectedErrorMessage = "e",
                            logLabel = "r1",
                            execute = {
                                started1.complete(Unit)
                                delay(30.seconds)
                                Either.Right(SampleReport(1))
                            },
                        ),
                    ).shouldBeRight()
                r2
                    .submit(
                        BackgroundJobSpec(
                            jobId = "j2",
                            initialProgress = SampleProgress("RUN"),
                            cancelledMessage = "c",
                            unexpectedErrorMessage = "e",
                            logLabel = "r2",
                            execute = {
                                started2.complete(Unit)
                                delay(30.seconds)
                                Either.Right(SampleReport(2))
                            },
                        ),
                    ).shouldBeRight()

                started1.await()
                started2.await()
                BackgroundJobRegistry.stopAll(r1, r2)

                parentScope.isActive shouldBe true
                r1.isStopped shouldBe true
                r2.isStopped shouldBe true
                r1
                    .submit(
                        BackgroundJobSpec(
                            initialProgress = SampleProgress("INIT"),
                            cancelledMessage = "c",
                            unexpectedErrorMessage = "e",
                            logLabel = "r1",
                            execute = { Either.Right(SampleReport(0)) },
                        ),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Conflict>()

                r1.start()
                r2.start()
                val afterRestart =
                    r1
                        .submit(
                            BackgroundJobSpec(
                                jobId = "j3",
                                initialProgress = SampleProgress("INIT"),
                                cancelledMessage = "c",
                                unexpectedErrorMessage = "e",
                                logLabel = "r1",
                                execute = { Either.Right(SampleReport(3)) },
                            ),
                        ).shouldBeRight()
                eventually(5.seconds) {
                    r1.get(afterRestart.jobId).shouldBeRight().status shouldBe BackgroundJobStatus.COMPLETED
                }
                r1.evict("j3")
                r1.getOrNull("j3").shouldBeNull()
            } finally {
                BackgroundJobRegistry.stopAll(r1, r2)
                parentScope.cancel()
            }
        }
    })
