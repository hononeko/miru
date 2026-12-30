package app.hononeko.miru.persistence.webhook

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import app.hononeko.miru.webhook.inbound.InboundWebhookTrigger
import app.hononeko.miru.webhook.inbound.TriggerRelayCodec
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private class FakeRelayConnState(
    val executedSql: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
    val publishedParams: CopyOnWriteArrayList<Pair<String, String>> = CopyOnWriteArrayList(),
    val closed: AtomicBoolean = AtomicBoolean(false),
    val failSelectOne: AtomicBoolean = AtomicBoolean(false),
    val failPublish: AtomicBoolean = AtomicBoolean(false),
)

private fun fakeRelayConnection(state: FakeRelayConnState): Connection {
    val rs =
        Proxy.newProxyInstance(
            ResultSet::class.java.classLoader,
            arrayOf(ResultSet::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "next" -> false
                "close" -> null
                "isWrapperFor" -> false
                else -> null
            }
        } as ResultSet
    val stmt =
        Proxy.newProxyInstance(
            Statement::class.java.classLoader,
            arrayOf(Statement::class.java),
        ) { _, method, args ->
            when (method.name) {
                "execute" -> {
                    state.executedSql += args?.firstOrNull()?.toString().orEmpty()
                    true
                }
                "executeQuery" -> {
                    state.executedSql += args?.firstOrNull()?.toString().orEmpty()
                    if (state.failSelectOne.get()) {
                        throw SQLException("Simulated keepalive failure")
                    }
                    rs
                }
                "close" -> null
                else -> null
            }
        } as Statement
    val bound = arrayOfNulls<String>(2)
    val prepStmt =
        Proxy.newProxyInstance(
            PreparedStatement::class.java.classLoader,
            arrayOf(PreparedStatement::class.java),
        ) { _, method, args ->
            when (method.name) {
                "setString" -> {
                    val idx = (args?.get(0) as Int) - 1
                    bound[idx] = args[1] as String
                    null
                }
                "executeQuery" -> {
                    if (state.failPublish.get()) {
                        throw SQLException("Simulated pg_notify failure")
                    }
                    state.publishedParams += (bound[0].orEmpty() to bound[1].orEmpty())
                    rs
                }
                "close" -> null
                else -> null
            }
        } as PreparedStatement
    return Proxy.newProxyInstance(
        Connection::class.java.classLoader,
        arrayOf(Connection::class.java),
    ) { _, method, args ->
        when (method.name) {
            "createStatement" -> stmt
            "prepareStatement" -> {
                state.executedSql += args?.firstOrNull()?.toString().orEmpty()
                prepStmt
            }
            "close" -> {
                state.closed.set(true)
                null
            }
            "isClosed" -> state.closed.get()
            "isWrapperFor" -> false
            else -> null
        }
    } as Connection
}

private suspend fun waitUntilRelay(
    timeoutMs: Long = 5_000L,
    condition: () -> Boolean,
) {
    withTimeout(timeoutMs) {
        while (!condition()) {
            delay(10L)
        }
    }
}

class PostgresTriggerRelayBusTest :
    FunSpec({
        test("rejects invalid channel names and non-positive intervals") {
            val conn = fakeRelayConnection(FakeRelayConnState())
            shouldThrow<IllegalArgumentException> {
                PostgresTriggerRelayBus(
                    channel = "bad-channel; DROP TABLE x",
                    publishConnectionProvider = { conn },
                    listenConnectionFactory = { conn },
                )
            }
            shouldThrow<IllegalArgumentException> {
                PostgresTriggerRelayBus(
                    pollTimeoutMs = 0,
                    publishConnectionProvider = { conn },
                    listenConnectionFactory = { conn },
                )
            }
            shouldThrow<IllegalArgumentException> {
                PostgresTriggerRelayBus(
                    healthCheckIntervalMs = 0L,
                    publishConnectionProvider = { conn },
                    listenConnectionFactory = { conn },
                )
            }
            shouldThrow<IllegalArgumentException> {
                PostgresTriggerRelayBus(
                    initialBackoffMs = 100L,
                    maxBackoffMs = 50L,
                    publishConnectionProvider = { conn },
                    listenConnectionFactory = { conn },
                )
            }
        }

        test("publishes via pg_notify, returns ServiceUnavailable on DB failure, listens, reconnects, and restarts cleanly") {
            val publishState = FakeRelayConnState()
            val listenStates = CopyOnWriteArrayList<FakeRelayConnState>()
            val pollCount = AtomicInteger(0)
            val nowMs = AtomicLong(1_000L)
            val failNextPoll = AtomicBoolean(false)
            val received = CopyOnWriteArrayList<InboundWebhookTrigger>()
            val secretPassword = TestCredentials.password(seed = "relay-bus")

            val trigger =
                InboundWebhookTrigger(
                    endpointId = "11111111-1111-4111-8111-111111111111",
                    topic = InboundWebhookTopic.MEDIA_REQUESTS,
                    sourceType = "seerr",
                    sourceInstanceId = "default",
                    receivedAtMs = 50_000L,
                )
            val encodedTrigger = TriggerRelayCodec.encode(trigger).shouldBeRight()

            val bus =
                PostgresTriggerRelayBus(
                    channel = TriggerRelayCodec.DEFAULT_CHANNEL,
                    publishConnectionProvider = { fakeRelayConnection(publishState) },
                    listenConnectionFactory = {
                        val st = FakeRelayConnState()
                        listenStates += st
                        fakeRelayConnection(st)
                    },
                    notificationPoller = { _, _ ->
                        val n = pollCount.incrementAndGet()
                        when {
                            failNextPoll.getAndSet(false) -> throw SQLException("boom password=$secretPassword")
                            n == 1 ->
                                listOf(
                                    "other_channel" to encodedTrigger,
                                    TriggerRelayCodec.DEFAULT_CHANNEL to "not-json",
                                    TriggerRelayCodec.DEFAULT_CHANNEL to encodedTrigger,
                                )
                            else -> {
                                CountDownLatch(1).await(10L, TimeUnit.MILLISECONDS)
                                emptyList()
                            }
                        }
                    },
                    pollTimeoutMs = 20,
                    healthCheckIntervalMs = 50L,
                    initialBackoffMs = 20L,
                    maxBackoffMs = 60L,
                    passwordToRedact = secretPassword,
                    clock = { nowMs.get() },
                )

            val removeThrowing = bus.addTriggerListener { throw IllegalStateException("listener boom") }
            val removeValid = bus.addTriggerListener { received += it }

            try {
                // Publish succeeds on follower even before start() is ever called (zero LISTEN connections)
                bus.isListening shouldBe false
                listenStates.size shouldBe 0
                bus.publish(trigger).shouldBeRight()
                publishState.publishedParams.single() shouldBe (TriggerRelayCodec.DEFAULT_CHANNEL to encodedTrigger)

                // Publish failure maps to 503 ServiceUnavailable
                publishState.failPublish.set(true)
                bus.publish(trigger).shouldBeLeft().shouldBeInstanceOf<MiruError.ServiceUnavailable>()
                publishState.failPublish.set(false)

                // Leader acquires -> start() opens LISTEN connection and delivers valid trigger
                bus.start()
                bus.start() // idempotent
                waitUntilRelay { bus.isListening && received.size == 1 }
                listenStates.first().executedSql.first() shouldBe "LISTEN ${TriggerRelayCodec.DEFAULT_CHANNEL}"
                received.shouldContainExactly(trigger)

                // Keepalive SELECT 1 failure triggers reconnect
                nowMs.set(2_000L)
                listenStates.first().failSelectOne.set(true)
                waitUntilRelay { listenStates.size >= 2 && bus.isListening }
                listenStates.first().closed.get() shouldBe true

                // Poll SQLException triggers reconnect
                failNextPoll.set(true)
                waitUntilRelay { listenStates.size >= 3 && bus.isListening }
                listenStates[1].closed.get() shouldBe true

                // Leader step-down (stop) closes connection, and subsequent re-acquire (start) restarts cleanly
                bus.stop()
                bus.isListening shouldBe false
                listenStates[2].closed.get() shouldBe true

                bus.start()
                waitUntilRelay { listenStates.size >= 4 && bus.isListening }

                removeThrowing()
                removeValid()
            } finally {
                bus.close()
                bus.close()
            }
            bus.isListening shouldBe false
            listenStates.last().closed.get() shouldBe true
        }

        test("overlapping stop and start isolates exiting loop cleanup from restarted listener connection") {
            val listenStates = CopyOnWriteArrayList<FakeRelayConnState>()
            val firstPollEntered = CountDownLatch(1)
            val allowFirstPollExit = CountDownLatch(1)
            val pollCallIndex = AtomicInteger(0)

            val bus =
                PostgresTriggerRelayBus(
                    channel = TriggerRelayCodec.DEFAULT_CHANNEL,
                    publishConnectionProvider = { fakeRelayConnection(FakeRelayConnState()) },
                    listenConnectionFactory = {
                        val st = FakeRelayConnState()
                        listenStates += st
                        fakeRelayConnection(st)
                    },
                    notificationPoller = { _, _ ->
                        if (pollCallIndex.incrementAndGet() == 1) {
                            firstPollEntered.countDown()
                            allowFirstPollExit.await(3L, TimeUnit.SECONDS)
                            throw SQLException("first connection interrupted during stop")
                        } else {
                            CountDownLatch(1).await(10L, TimeUnit.MILLISECONDS)
                            emptyList()
                        }
                    },
                    pollTimeoutMs = 20,
                    healthCheckIntervalMs = 5_000L,
                    initialBackoffMs = 20L,
                    maxBackoffMs = 60L,
                )

            try {
                bus.start()
                firstPollEntered.await(3L, TimeUnit.SECONDS) shouldBe true
                waitUntilRelay { bus.isListening }

                // Begin stop() while first poll is still unwinding, then immediately start() a new generation
                val stopThread = Thread { kotlinx.coroutines.runBlocking { bus.stop() } }
                stopThread.start()
                waitUntilRelay { listenStates.first().closed.get() }

                bus.start()
                waitUntilRelay { listenStates.size >= 2 && bus.isListening }

                // Now let the first loop exit -> must NOT close second connection or clear isListening
                allowFirstPollExit.countDown()
                stopThread.join(3_000L)
                waitUntilRelay { bus.isListening }
                listenStates[0].closed.get() shouldBe true
                listenStates[1].closed.get() shouldBe false
                bus.isListening shouldBe true
            } finally {
                allowFirstPollExit.countDown()
                bus.close()
            }
        }
    })
