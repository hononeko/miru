package app.hononeko.miru.webhook.inbound.engine

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.webhook.inbound.InboundTriggerOutcome
import app.hononeko.miru.webhook.inbound.InboundWebhookHandler
import app.hononeko.miru.webhook.inbound.InboundWebhookMetricsListener
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import app.hononeko.miru.webhook.inbound.InboundWebhookTrigger
import app.hononeko.miru.webhook.inbound.TriggerSubmissionResult
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private class RecordingInboundMetrics : InboundWebhookMetricsListener {
    val triggerOutcomes = CopyOnWriteArrayList<Pair<InboundWebhookTopic, InboundTriggerOutcome>>()
    val durations = CopyOnWriteArrayList<Pair<InboundWebhookTopic, Long>>()

    override fun onTriggerOutcome(
        topic: InboundWebhookTopic,
        outcome: InboundTriggerOutcome,
    ) {
        triggerOutcomes += topic to outcome
    }

    override fun onTriggerExecutionDuration(
        topic: InboundWebhookTopic,
        durationNanos: Long,
    ) {
        durations += topic to durationNanos
    }
}

private fun sampleTrigger(
    topic: InboundWebhookTopic = InboundWebhookTopic.MEDIA_REQUESTS,
    sourceType: String? = "seerr",
    sourceInstanceId: String? = "default",
    receivedAtMs: Long = 1_000L,
    endpointId: String = "ep-1",
): InboundWebhookTrigger =
    InboundWebhookTrigger(
        endpointId = endpointId,
        topic = topic,
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
        receivedAtMs = receivedAtMs,
    )

@OptIn(ExperimentalCoroutinesApi::class)
class InboundTriggerCoordinatorTest :
    FunSpec({
        test("validates constructor bounds") {
            shouldThrow<IllegalArgumentException> {
                InboundTriggerCoordinator(debounceDelay = (-1).seconds)
            }
            shouldThrow<IllegalArgumentException> {
                InboundTriggerCoordinator(minCooldown = (-1).seconds)
            }
            shouldThrow<IllegalArgumentException> {
                InboundTriggerCoordinator(maxTrackedKeys = 0)
            }
            shouldThrow<IllegalArgumentException> {
                InboundTriggerCoordinator(maxConcurrentHandlers = 0)
            }
            shouldThrow<IllegalArgumentException> {
                InboundTriggerCoordinator(maxConflictRetries = -1)
            }
        }

        test("uses fixed non-resetting 2s leading-edge debounce preventing starvation and prunes key after 5s cooldown") {
            runTest {
                val dispatcher = StandardTestDispatcher(testScheduler)
                val metrics = RecordingInboundMetrics()
                val executed = CopyOnWriteArrayList<InboundWebhookTrigger>()
                val coordinator =
                    InboundTriggerCoordinator(
                        initialHandlers =
                            mapOf(
                                InboundWebhookTopic.MEDIA_REQUESTS to
                                    listOf(
                                        InboundWebhookHandler { trigger ->
                                            executed += trigger
                                            Unit.right()
                                        },
                                    ),
                            ),
                        debounceDelay = 2.seconds,
                        minCooldown = 5.seconds,
                        dispatcher = dispatcher,
                        metricsListener = metrics,
                    )

                // Submitting while stopped returns NOT_RUNNING cleanly
                coordinator.isRunning() shouldBe false
                coordinator.submit(sampleTrigger(receivedAtMs = 1L)) shouldBe TriggerSubmissionResult.NOT_RUNNING

                coordinator.start()
                coordinator.isRunning() shouldBe true
                // Submit continuous trickle every 500ms during the 2s debounce window
                coordinator.submit(sampleTrigger(receivedAtMs = 100L)) shouldBe TriggerSubmissionResult.ACCEPTED
                advanceTimeBy(500.milliseconds)
                runCurrent()
                coordinator.submit(sampleTrigger(receivedAtMs = 600L)) shouldBe TriggerSubmissionResult.ACCEPTED
                advanceTimeBy(500.milliseconds)
                runCurrent()
                coordinator.submit(sampleTrigger(receivedAtMs = 1_100L)) shouldBe TriggerSubmissionResult.ACCEPTED
                advanceTimeBy(500.milliseconds)
                runCurrent()
                coordinator.submit(sampleTrigger(receivedAtMs = 1_600L)) shouldBe TriggerSubmissionResult.ACCEPTED

                // Still at t = 1500ms: handler must NOT have fired yet
                executed.size shouldBe 0
                coordinator.trackedKeyCount() shouldBe 1

                // Advance remaining 500ms to t = 2000ms: fixed leading-edge window fires once with latest trigger
                advanceTimeBy(500.milliseconds)
                runCurrent()
                executed.map { it.receivedAtMs }.shouldContainExactly(1_600L)
                metrics.triggerOutcomes.count { it.second == InboundTriggerOutcome.COALESCED } shouldBe 3
                metrics.triggerOutcomes.count { it.second == InboundTriggerOutcome.SUCCEEDED } shouldBe 1

                // Key stays tracked during 5s cooldown, then prunes cleanly on IDLE
                advanceTimeBy(4_999.milliseconds)
                runCurrent()
                coordinator.trackedKeyCount() shouldBe 1

                advanceTimeBy(1.milliseconds)
                runCurrent()
                coordinator.trackedKeyCount() shouldBe 0

                coordinator.stop()
                coordinator.isRunning() shouldBe false
            }
        }

        test(
            "transitions COOLDOWN(dirty=true) directly to RUNNING without double-waiting " +
                "when triggers arrive during RUNNING or COOLDOWN",
        ) {
            runTest {
                val dispatcher = StandardTestDispatcher(testScheduler)
                val runTimestamps = CopyOnWriteArrayList<Pair<Long, Long>>()
                val coordinator =
                    InboundTriggerCoordinator(
                        initialHandlers =
                            mapOf(
                                InboundWebhookTopic.MEDIA_REQUESTS to
                                    listOf(
                                        InboundWebhookHandler { trigger ->
                                            runTimestamps += testScheduler.currentTime to trigger.receivedAtMs
                                            delay(3.seconds)
                                            Unit.right()
                                        },
                                    ),
                            ),
                        debounceDelay = 2.seconds,
                        minCooldown = 5.seconds,
                        dispatcher = dispatcher,
                    )

                coordinator.start()
                // t = 0: initial trigger -> scheduled for t = 2000ms
                coordinator.submit(sampleTrigger(receivedAtMs = 10L)) shouldBe TriggerSubmissionResult.ACCEPTED
                advanceTimeBy(2.seconds)
                runCurrent()
                runTimestamps.shouldContainExactly(2_000L to 10L)

                // t = 3000ms (while RUNNING): arrive dirty trigger -> absorbed
                advanceTimeBy(1.seconds)
                runCurrent()
                coordinator.submit(sampleTrigger(receivedAtMs = 3_000L)) shouldBe TriggerSubmissionResult.ACCEPTED

                // t = 5000ms: handler completes -> enters 5s COOLDOWN (expires at t = 10_000ms)
                advanceTimeBy(2.seconds)
                runCurrent()
                runTimestamps.size shouldBe 1

                // t = 9999ms: still in COOLDOWN
                advanceTimeBy(4_999.milliseconds)
                runCurrent()
                runTimestamps.size shouldBe 1

                // t = 10_000ms: COOLDOWN expires with dirty=true -> transitions DIRECTLY to RUNNING (not +2s!)
                advanceTimeBy(1.milliseconds)
                runCurrent()
                runTimestamps.shouldContainExactly(2_000L to 10L, 10_000L to 3_000L)

                // t = 13_000ms: 2nd run completes -> enters COOLDOWN (expires at t = 18_000ms)
                advanceTimeBy(3.seconds)
                runCurrent()
                // t = 14_000ms (during COOLDOWN): another trigger arrives -> sets dirty=true
                advanceTimeBy(1.seconds)
                runCurrent()
                coordinator.submit(sampleTrigger(receivedAtMs = 14_000L)) shouldBe TriggerSubmissionResult.ACCEPTED

                // t = 18_000ms: COOLDOWN expires -> transitions directly to RUNNING (3rd run)
                advanceTimeBy(4.seconds)
                runCurrent()
                runTimestamps.shouldContainExactly(2_000L to 10L, 10_000L to 3_000L, 18_000L to 14_000L)

                // Complete 3rd run (t = 21_000ms) + clean cooldown (t = 26_000ms) -> IDLE pruned
                advanceTimeBy(8.seconds)
                runCurrent()
                coordinator.trackedKeyCount() shouldBe 0

                coordinator.stop()
                coordinator.isRunning() shouldBe false
            }
        }

        test("enforces maxTrackedKeys overflow fallback onto topic-global key and isolates handler failures into cooldown") {
            runTest {
                val dispatcher = StandardTestDispatcher(testScheduler)
                val metrics = RecordingInboundMetrics()
                val seen = CopyOnWriteArrayList<InboundWebhookTrigger>()
                val failMode = AtomicInteger(0)
                val coordinator =
                    InboundTriggerCoordinator(
                        debounceDelay = 1.seconds,
                        minCooldown = 3.seconds,
                        maxTrackedKeys = 2,
                        dispatcher = dispatcher,
                        metricsListener = metrics,
                    )
                coordinator.registerHandler(InboundWebhookTopic.MEDIA_REQUESTS) { trigger ->
                    seen += trigger
                    when (failMode.incrementAndGet()) {
                        1 -> MiruError.UpstreamUnavailable("seerr", "timeout").left()
                        2 -> throw IllegalStateException("handler boom")
                        else -> Unit.right()
                    }
                }

                coordinator.start()
                // Unregistered topic drops cleanly with NO_HANDLER + metric
                coordinator.submit(sampleTrigger(topic = InboundWebhookTopic.REPORTED_ISSUES)) shouldBe
                    TriggerSubmissionResult.NO_HANDLER
                metrics.triggerOutcomes shouldContainExactly
                    listOf(InboundWebhookTopic.REPORTED_ISSUES to InboundTriggerOutcome.DROPPED_NO_HANDLER)

                // Fill maxTrackedKeys = 2 with two distinct scoped keys
                coordinator.submit(sampleTrigger(sourceInstanceId = "inst-1")) shouldBe TriggerSubmissionResult.ACCEPTED
                coordinator.submit(sampleTrigger(sourceInstanceId = "inst-2")) shouldBe TriggerSubmissionResult.ACCEPTED
                // 3rd distinct scoped key overflows onto topic-global (MEDIA_REQUESTS, null, null)
                coordinator.submit(sampleTrigger(sourceInstanceId = "inst-3")) shouldBe TriggerSubmissionResult.ACCEPTED
                // 4th distinct scoped key coalesces into the same topic-global key
                coordinator.submit(sampleTrigger(sourceInstanceId = "inst-4")) shouldBe TriggerSubmissionResult.ACCEPTED

                metrics.triggerOutcomes.count { it.second == InboundTriggerOutcome.OVERFLOW_FALLBACK } shouldBe 2

                advanceTimeBy(1.seconds)
                runCurrent()
                seen.map { it.sourceInstanceId }.toSet() shouldBe setOf("inst-1", "inst-2", null)
                metrics.triggerOutcomes.count { it.second == InboundTriggerOutcome.FAILED } shouldBe 2
                metrics.triggerOutcomes.count { it.second == InboundTriggerOutcome.SUCCEEDED } shouldBe 1

                // Failed keys still respect 3s cooldown and prune afterward
                coordinator.trackedKeyCount() shouldBe 3
                advanceTimeBy(3.seconds)
                runCurrent()
                coordinator.trackedKeyCount() shouldBe 0

                coordinator.stop()
                coordinator.isRunning() shouldBe false
            }
        }

        test("bounds concurrent handler executions by maxConcurrentHandlers, drains in-flight on stop, and restarts cleanly") {
            runTest {
                val dispatcher = StandardTestDispatcher(testScheduler)
                val activeCount = AtomicInteger(0)
                val maxObservedConcurrency = AtomicInteger(0)
                val releaseHandlers = CompletableDeferred<Unit>()
                val startedCount = AtomicInteger(0)
                val coordinator =
                    InboundTriggerCoordinator(
                        initialHandlers =
                            mapOf(
                                InboundWebhookTopic.MEDIA_REQUESTS to
                                    listOf(
                                        InboundWebhookHandler {
                                            val current = activeCount.incrementAndGet()
                                            maxObservedConcurrency.accumulateAndGet(current, ::maxOf)
                                            startedCount.incrementAndGet()
                                            try {
                                                releaseHandlers.await()
                                            } finally {
                                                activeCount.decrementAndGet()
                                            }
                                            Unit.right()
                                        },
                                    ),
                            ),
                        debounceDelay = 1.seconds,
                        minCooldown = 5.seconds,
                        maxConcurrentHandlers = 2,
                        dispatcher = dispatcher,
                    )

                coordinator.start()
                repeat(4) { i ->
                    coordinator.submit(sampleTrigger(sourceInstanceId = "inst-$i")) shouldBe TriggerSubmissionResult.ACCEPTED
                }
                advanceTimeBy(1.seconds)
                runCurrent()
                // Only 2 of 4 handlers may run concurrently; remaining 2 wait on semaphore
                startedCount.get() shouldBe 2
                maxObservedConcurrency.get() shouldBe 2

                // Release all 4 and verify peak concurrency never exceeded 2
                releaseHandlers.complete(Unit)
                runCurrent()
                startedCount.get() shouldBe 4
                maxObservedConcurrency.get() shouldBe 2

                // Stop cancels pending cooldown timers and resets state; restart works cleanly
                coordinator.stop()
                coordinator.trackedKeyCount() shouldBe 0

                val secondRunCount = AtomicInteger(0)
                val freshCoordinator =
                    InboundTriggerCoordinator(
                        initialHandlers =
                            mapOf(
                                InboundWebhookTopic.REPORTED_ISSUES to
                                    listOf(
                                        InboundWebhookHandler {
                                            secondRunCount.incrementAndGet()
                                            Unit.right()
                                        },
                                    ),
                            ),
                        debounceDelay = 1.seconds,
                        minCooldown = 1.seconds,
                        dispatcher = dispatcher,
                    )
                freshCoordinator.start()
                freshCoordinator.submit(sampleTrigger(topic = InboundWebhookTopic.REPORTED_ISSUES)) shouldBe
                    TriggerSubmissionResult.ACCEPTED
                // Stop BEFORE debounce fires -> timer cancelled, handler never invoked
                freshCoordinator.stop()
                advanceTimeBy(5.seconds)
                runCurrent()
                secondRunCount.get() shouldBe 0

                // Re-start after stop (HA leader re-acquisition) executes normally
                freshCoordinator.start()
                freshCoordinator.submit(sampleTrigger(topic = InboundWebhookTopic.REPORTED_ISSUES)) shouldBe
                    TriggerSubmissionResult.ACCEPTED
                advanceTimeBy(1.seconds)
                runCurrent()
                secondRunCount.get() shouldBe 1
                freshCoordinator.stop()
            }
        }

        test("cleans up coalescing key if a handler throws a fatal Error so subsequent triggers never wedge") {
            runTest {
                val dispatcher = StandardTestDispatcher(testScheduler)
                val attempts = AtomicInteger(0)
                val coordinator =
                    InboundTriggerCoordinator(
                        initialHandlers =
                            mapOf(
                                InboundWebhookTopic.MEDIA_REQUESTS to
                                    listOf(
                                        InboundWebhookHandler {
                                            if (attempts.incrementAndGet() == 1) {
                                                throw LinkageError("simulated fatal linkage error")
                                            }
                                            Unit.right()
                                        },
                                    ),
                            ),
                        debounceDelay = 1.seconds,
                        minCooldown = 5.seconds,
                        dispatcher = dispatcher,
                    )

                coordinator.start()
                coordinator.submit(sampleTrigger(receivedAtMs = 1L)) shouldBe TriggerSubmissionResult.ACCEPTED
                advanceTimeBy(1.seconds)
                runCurrent()
                attempts.get() shouldBe 1
                coordinator.trackedKeyCount() shouldBe 0

                // Key was not wedged in RUNNING; subsequent trigger schedules and completes cleanly
                coordinator.submit(sampleTrigger(receivedAtMs = 2L)) shouldBe TriggerSubmissionResult.ACCEPTED
                advanceTimeBy(1.seconds)
                runCurrent()
                attempts.get() shouldBe 2
                coordinator.stop()
                coordinator.isRunning() shouldBe false
            }
        }

        test("retains nudges across transient Conflict sync overlaps and caps consecutive conflict retries") {
            runTest {
                val dispatcher = StandardTestDispatcher(testScheduler)
                val metrics = RecordingInboundMetrics()
                val attempts = AtomicInteger(0)
                val coordinator =
                    InboundTriggerCoordinator(
                        initialHandlers =
                            mapOf(
                                InboundWebhookTopic.MEDIA_REQUESTS to
                                    listOf(
                                        InboundWebhookHandler {
                                            if (attempts.incrementAndGet() <= 2) {
                                                MiruError.Conflict("Media request sync is already running").left()
                                            } else {
                                                Unit.right()
                                            }
                                        },
                                    ),
                            ),
                        debounceDelay = 1.seconds,
                        minCooldown = 3.seconds,
                        maxConflictRetries = 3,
                        dispatcher = dispatcher,
                        metricsListener = metrics,
                    )

                coordinator.start()
                coordinator.submit(sampleTrigger(receivedAtMs = 1L)) shouldBe TriggerSubmissionResult.ACCEPTED

                // t=1s: attempt 1 -> Conflict (deferred 1/3, dirty=true)
                advanceTimeBy(1.seconds)
                runCurrent()
                attempts.get() shouldBe 1

                // t=4s: attempt 2 -> Conflict (deferred 2/3, dirty=true)
                advanceTimeBy(3.seconds)
                runCurrent()
                attempts.get() shouldBe 2

                // t=7s: attempt 3 -> succeeds without dropping the nudge!
                advanceTimeBy(3.seconds)
                runCurrent()
                attempts.get() shouldBe 3
                metrics.triggerOutcomes.count { it.second == InboundTriggerOutcome.SUCCEEDED } shouldBe 1
                metrics.triggerOutcomes.count { it.second == InboundTriggerOutcome.FAILED } shouldBe 0

                // Cooldown expires cleanly -> key pruned
                advanceTimeBy(3.seconds)
                runCurrent()
                coordinator.trackedKeyCount() shouldBe 0
                coordinator.stop()

                // Verify bounded conflict retry cap prevents infinite spinning on permanently busy sync
                val cappedAttempts = AtomicInteger(0)
                val cappedMetrics = RecordingInboundMetrics()
                val capped =
                    InboundTriggerCoordinator(
                        initialHandlers =
                            mapOf(
                                InboundWebhookTopic.REPORTED_ISSUES to
                                    listOf(
                                        InboundWebhookHandler {
                                            cappedAttempts.incrementAndGet()
                                            MiruError.Conflict("Reported issues sync is already running").left()
                                        },
                                    ),
                            ),
                        debounceDelay = 1.seconds,
                        minCooldown = 2.seconds,
                        maxConflictRetries = 2,
                        dispatcher = dispatcher,
                        metricsListener = cappedMetrics,
                    )
                capped.start()
                capped.submit(sampleTrigger(topic = InboundWebhookTopic.REPORTED_ISSUES)) shouldBe
                    TriggerSubmissionResult.ACCEPTED
                // Initial attempt + 2 retries = 3 total attempts, then stops & records FAILED
                advanceTimeBy(15.seconds)
                runCurrent()
                cappedAttempts.get() shouldBe 3
                cappedMetrics.triggerOutcomes.count { it.second == InboundTriggerOutcome.FAILED } shouldBe 1
                capped.trackedKeyCount() shouldBe 0
                capped.stop()
            }
        }
    })
