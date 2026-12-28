package app.hononeko.miru.persistence.auth

import app.hononeko.miru.auth.AuthCacheInvalidationCodec
import app.hononeko.miru.auth.AuthCacheInvalidationMessage
import app.hononeko.miru.auth.TestCredentials
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

private class FakePgConnState(
    val executedSql: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
    val closed: AtomicBoolean = AtomicBoolean(false),
    val failSelectOne: AtomicBoolean = AtomicBoolean(false),
)

private fun fakeConnection(state: FakePgConnState): Connection {
    val rs =
        Proxy.newProxyInstance(
            ResultSet::class.java.classLoader,
            arrayOf(ResultSet::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "next" -> false
                "close" -> null
                "unwrap" -> null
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
    return Proxy.newProxyInstance(
        Connection::class.java.classLoader,
        arrayOf(Connection::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "createStatement" -> stmt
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

private suspend fun waitUntil(
    timeoutMs: Long = 5_000L,
    condition: () -> Boolean,
) {
    withTimeout(timeoutMs) {
        while (!condition()) {
            delay(10L)
        }
    }
}

class PostgresAuthCacheInvalidationBusTest :
    FunSpec({
        test("rejects invalid channel names and non-positive intervals") {
            val conn = fakeConnection(FakePgConnState())
            shouldThrow<IllegalArgumentException> {
                PostgresAuthCacheInvalidationBus(channel = "bad-channel; DROP TABLE x", connectionFactory = { conn })
            }
            shouldThrow<IllegalArgumentException> {
                PostgresAuthCacheInvalidationBus(pollTimeoutMs = 0, connectionFactory = { conn })
            }
            shouldThrow<IllegalArgumentException> {
                PostgresAuthCacheInvalidationBus(healthCheckIntervalMs = 0L, connectionFactory = { conn })
            }
            shouldThrow<IllegalArgumentException> {
                PostgresAuthCacheInvalidationBus(initialBackoffMs = 0L, connectionFactory = { conn })
            }
            shouldThrow<IllegalArgumentException> {
                PostgresAuthCacheInvalidationBus(initialBackoffMs = 100L, maxBackoffMs = 50L, connectionFactory = { conn })
            }
        }

        test("subscribes with LISTEN, delivers messages, isolates listener errors, and clears caches fail-closed on health flips") {
            val connStates = CopyOnWriteArrayList<FakePgConnState>()
            val pollCount = AtomicInteger(0)
            val nowMs = AtomicLong(1_000L)
            val failNextPoll = AtomicBoolean(false)
            val healthEvents = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
            val received = CopyOnWriteArrayList<AuthCacheInvalidationMessage>()
            val secretPassword = TestCredentials.password(seed = "pg-bus")
            val secretHash = TestCredentials.apiKey("session-hash")

            lateinit var bus: PostgresAuthCacheInvalidationBus
            bus =
                PostgresAuthCacheInvalidationBus(
                    channel = AuthCacheInvalidationCodec.DEFAULT_CHANNEL,
                    connectionFactory = {
                        val state = FakePgConnState()
                        connStates += state
                        fakeConnection(state)
                    },
                    notificationPoller = { _, _ ->
                        val n = pollCount.incrementAndGet()
                        when {
                            failNextPoll.getAndSet(false) -> throw SQLException("boom password=$secretPassword")
                            n == 1 ->
                                listOf(
                                    "other_channel" to "S:ignored",
                                    AuthCacheInvalidationCodec.DEFAULT_CHANNEL to "S:$secretHash",
                                    AuthCacheInvalidationCodec.DEFAULT_CHANNEL to "CORRUPT",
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

            bus.isHealthy shouldBe false
            val removeHealth = bus.addHealthListener { connected -> healthEvents += connected to bus.isHealthy }
            val removeThrowing = bus.addMessageListener { throw IllegalStateException("listener boom") }
            val removeMsg = bus.addMessageListener { msg -> received += msg }

            try {
                bus.start()
                bus.start() // idempotent
                withTimeout(5.seconds) {
                    waitUntil { bus.isHealthy && received.size >= 2 }
                }

                // On connect, health listener(true) runs strictly BEFORE isHealthy flips to true.
                healthEvents.first() shouldBe (true to false)
                connStates.first().executedSql.first() shouldBe "LISTEN ${AuthCacheInvalidationCodec.DEFAULT_CHANNEL}"
                received.shouldContainExactly(
                    AuthCacheInvalidationMessage.CredentialRevoked("SESSION", secretHash),
                    AuthCacheInvalidationMessage.AllInvalidated,
                )

                // Trigger keepalive SELECT 1 failure -> disconnect flips isHealthy=false BEFORE health listener, reconnects cleanly.
                nowMs.set(2_000L)
                connStates.first().failSelectOne.set(true)
                waitUntil { connStates.size >= 2 && bus.isHealthy }
                connStates.first().closed.get() shouldBe true
                healthEvents.any { it == (false to false) } shouldBe true
                healthEvents.count { it == (true to false) } shouldBe 2

                // Trigger poller SQLException -> reconnects again.
                failNextPoll.set(true)
                waitUntil { connStates.size >= 3 && bus.isHealthy }
                connStates[1].closed.get() shouldBe true

                // Unregister helpers work and close()/stop() are idempotent.
                removeHealth()
                removeThrowing()
                removeMsg()
            } finally {
                bus.close()
                bus.stop()
                bus.close()
            }
            bus.isHealthy shouldBe false
            connStates.last().closed.get() shouldBe true
        }

        test("recovers fail-closed with backoff after RuntimeException from connectionFactory and notificationPoller") {
            val factoryAttempts = AtomicInteger(0)
            val pollAttempts = AtomicInteger(0)
            val connStates = CopyOnWriteArrayList<FakePgConnState>()
            val healthTransitions = CopyOnWriteArrayList<Boolean>()
            val secretPassword = TestCredentials.password(seed = "pg-runtime-err")

            val bus =
                PostgresAuthCacheInvalidationBus(
                    channel = AuthCacheInvalidationCodec.DEFAULT_CHANNEL,
                    connectionFactory = {
                        if (factoryAttempts.incrementAndGet() == 1) {
                            throw IllegalStateException("driver crash password=$secretPassword")
                        }
                        val state = FakePgConnState()
                        connStates += state
                        fakeConnection(state)
                    },
                    notificationPoller = { _, _ ->
                        if (pollAttempts.incrementAndGet() == 1) {
                            throw IllegalStateException("unexpected poller runtime failure password=$secretPassword")
                        }
                        CountDownLatch(1).await(10L, TimeUnit.MILLISECONDS)
                        emptyList()
                    },
                    pollTimeoutMs = 20,
                    healthCheckIntervalMs = 5_000L,
                    initialBackoffMs = 20L,
                    maxBackoffMs = 40L,
                    passwordToRedact = secretPassword,
                )

            val removeHealth = bus.addHealthListener { connected -> healthTransitions += connected }
            try {
                bus.start()
                // First factory call throws RuntimeException, second succeeds, first poll throws RuntimeException, third factory recovers.
                waitUntil { connStates.size >= 2 && pollAttempts.get() >= 2 && bus.isHealthy }
                connStates.first().closed.get() shouldBe true
                healthTransitions.any { !it } shouldBe true
                healthTransitions.count { it } shouldBe 2
            } finally {
                removeHealth()
                bus.close()
            }
            bus.isHealthy shouldBe false
            connStates.last().closed.get() shouldBe true
        }
    })
