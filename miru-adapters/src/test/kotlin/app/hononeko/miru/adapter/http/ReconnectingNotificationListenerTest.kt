package app.hononeko.miru.adapter.http

import app.hononeko.miru.adapter.BackoffPolicy
import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.auth.TestCredentials
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class ReconnectingNotificationListenerTest :
    FunSpec({
        class ScriptedListener(
            scope: kotlinx.coroutines.CoroutineScope,
            backoff: BackoffPolicy = BackoffPolicy(initial = 1.seconds, max = 30.seconds, resetAfter = 30.seconds),
            timeSource: TimeSource,
            countFrameAsStable: Boolean = true,
            private val secretToRedact: String? = null,
            private val onSession: suspend (attempt: Int, handle: NotificationSessionHandle) -> NotificationSessionDisconnect?,
        ) : ReconnectingNotificationListener(
                scope = scope,
                backoff = backoff,
                random = Random(42L),
                timeSource = timeSource,
                coroutineName = "test-notification-listener",
                transportLabel = "Test notification socket",
                stateLogKey = "test.ws.state",
                logger = LoggerFactory.getLogger(ReconnectingNotificationListenerTest::class.java),
                countFrameAsStable = countFrameAsStable,
            ) {
            val attempts = AtomicInteger(0)

            override suspend fun runSession(session: NotificationSessionHandle): NotificationSessionDisconnect? =
                onSession(attempts.incrementAndGet(), session)

            override fun sanitizeReason(raw: String?): String {
                val base = super.sanitizeReason(raw)
                return if (!secretToRedact.isNullOrEmpty()) base.replace(secretToRedact, "***") else base
            }
        }

        test("start is idempotent, emits events and reconnect cues, and stop transitions to Stopped") {
            runTest {
                val listener =
                    ScriptedListener(
                        scope = backgroundScope,
                        timeSource = testScheduler.timeSource,
                    ) { attempt, handle ->
                        handle.markConnected()
                        handle.markFrameReceived()
                        handle.emitEvent(
                            MediaServerEvent.PlayingEvent(
                                sessionKey = "s-$attempt",
                                state = PlaybackState.PLAYING,
                            ),
                        )
                        if (attempt == 1) {
                            handle.emitReconnectCue()
                            null
                        } else {
                            awaitCancellation()
                        }
                    }

                val events = mutableListOf<MediaServerEvent>()
                var reconnects = 0
                backgroundScope.launch { listener.events.collect { events += it } }
                backgroundScope.launch { listener.reconnected.collect { reconnects++ } }
                runCurrent()

                val job = listener.start()
                listener.start() shouldBeSameInstanceAs job

                advanceTimeBy(5.seconds)
                runCurrent()

                listener.attempts.get() shouldBe 2
                listener.connectionState.value shouldBe ConnectionState.Connected
                events shouldHaveSize 2
                // 1 explicit cue on attempt 1 + 1 reconnect transition on attempt 2
                reconnects shouldBe 2

                listener.stop()
                listener.connectionState.value shouldBe ConnectionState.Stopped
            }
        }

        test("supports immediate reconnect delay with attempt=0 and auth failures jump to max backoff") {
            runTest {
                val secret = TestCredentials.token(seed = "reconn-secret")
                val observedStates = mutableListOf<ConnectionState>()
                val listener =
                    ScriptedListener(
                        scope = backgroundScope,
                        backoff = BackoffPolicy(initial = 1.seconds, max = 45.seconds),
                        timeSource = testScheduler.timeSource,
                        secretToRedact = secret,
                    ) { attempt, handle ->
                        when (attempt) {
                            1 -> {
                                handle.markConnected()
                                NotificationSessionDisconnect(
                                    immediateReconnectDelay = 100.milliseconds,
                                    reason = "rotating ticket",
                                )
                            }

                            2 -> throw IOException("upgrade failed: HTTP 401 token=$secret")
                            else -> awaitCancellation()
                        }
                    }

                backgroundScope.launch { listener.connectionState.collect { observedStates += it } }
                runCurrent()

                listener.start()
                advanceTimeBy(200.milliseconds)
                runCurrent()

                // First disconnect rotated immediately with attempt=0 and 100ms delay, then attempt 2 hit 401 -> 45s backoff
                observedStates.any { it is ConnectionState.Backoff && it.attempt == 0 && it.delay == 100.milliseconds } shouldBe true
                val authBackoff = listener.connectionState.value.shouldBeInstanceOf<ConnectionState.Backoff>()
                authBackoff.delay shouldBe 45.seconds

                // wakeUp interrupts max backoff immediately and resets failures
                listener.wakeUp()
                runCurrent()
                listener.attempts.get() shouldBe 3
                listener.stop()
            }
        }

        test("countFrameAsStable=false keeps exponential backoff even when frames arrive before resetAfter") {
            runTest {
                val backoffs = mutableListOf<ConnectionState.Backoff>()
                val listener =
                    ScriptedListener(
                        scope = backgroundScope,
                        backoff = BackoffPolicy(initial = 2.seconds, max = 60.seconds, resetAfter = 30.seconds),
                        timeSource = testScheduler.timeSource,
                        countFrameAsStable = false,
                    ) { attempt, handle ->
                        handle.markConnected()
                        handle.markFrameReceived()
                        if (attempt >= 4) {
                            delay(40.seconds)
                            null
                        } else {
                            null
                        }
                    }

                backgroundScope.launch {
                    listener.connectionState.collect { state ->
                        if (state is ConnectionState.Backoff) backoffs += state
                    }
                }
                runCurrent()

                listener.start()
                advanceTimeBy(2.minutes)
                runCurrent()

                // Attempts 1..3 disconnect immediately -> attempts 1, 2, 3 increment; attempt 4 stays > 30s -> resets to 1
                (backoffs.size >= 4) shouldBe true
                backoffs[0].attempt shouldBe 1
                backoffs[1].attempt shouldBe 2
                backoffs[2].attempt shouldBe 3
                backoffs[3].attempt shouldBe 1
                listener.stop()
            }
        }
    })
