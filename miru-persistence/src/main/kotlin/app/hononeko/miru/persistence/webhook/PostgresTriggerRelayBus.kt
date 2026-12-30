package app.hononeko.miru.persistence.webhook

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.PostgresListenLoop
import app.hononeko.miru.webhook.inbound.InboundWebhookTrigger
import app.hononeko.miru.webhook.inbound.TriggerRelayBus
import app.hononeko.miru.webhook.inbound.TriggerRelayCodec
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.util.concurrent.CopyOnWriteArrayList
import javax.sql.DataSource

private const val RELAY_UNAVAILABLE_RETRY_AFTER_SECONDS = 2L

/**
 * Leader-only PostgreSQL `LISTEN/NOTIFY` follower-to-leader relay for inbound webhook triggers.
 *
 * - Standby followers never call [start] and never hold a dedicated `LISTEN` connection; they
 *   relay verified internal trigger metadata via [publish] (`SELECT pg_notify(...)` on HikariCP).
 * - Only the active leader calls [start], adding at most `+1` dedicated JDBC connection
 *   cluster-wide. Delegates the `LISTEN` lifecycle to [PostgresListenLoop] (`restartable = true`)
 *   for clean step-down / re-acquisition; permanent teardown happens in [close].
 */
@Suppress("LongParameterList")
class PostgresTriggerRelayBus(
    val channel: String = TriggerRelayCodec.DEFAULT_CHANNEL,
    private val publishConnectionProvider: () -> Connection,
    listenConnectionFactory: () -> Connection,
    notificationPoller: (Connection, Int) -> List<Pair<String, String>> = ::pollPgNotifications,
    pollTimeoutMs: Int = DEFAULT_POLL_TIMEOUT_MS,
    healthCheckIntervalMs: Long = DEFAULT_HEALTH_CHECK_INTERVAL_MS,
    initialBackoffMs: Long = DEFAULT_INITIAL_BACKOFF_MS,
    maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    passwordToRedact: String? = null,
    scope: CoroutineScope? = null,
    ownsScope: Boolean = scope == null,
    clock: () -> Long = System::currentTimeMillis,
) : TriggerRelayBus {
    private val logger = LoggerFactory.getLogger(PostgresTriggerRelayBus::class.java)
    private val triggerListeners = CopyOnWriteArrayList<(InboundWebhookTrigger) -> Unit>()

    private val listenLoop =
        PostgresListenLoop(
            channel = channel,
            label = "PostgreSQL inbound trigger relay listener",
            scopeName = "pg-inbound-trigger-relay",
            listenerCoroutineName = "pg-inbound-trigger-listener",
            logger = logger,
            connectionFactory = listenConnectionFactory,
            notificationPoller = notificationPoller,
            pollTimeoutMs = pollTimeoutMs,
            healthCheckIntervalMs = healthCheckIntervalMs,
            initialBackoffMs = initialBackoffMs,
            maxBackoffMs = maxBackoffMs,
            passwordToRedact = passwordToRedact,
            restartable = true,
            scope = scope,
            ownsScope = ownsScope,
            clock = clock,
            onNotification = { _, payload -> handlePayload(payload) },
        )

    val isListening: Boolean
        get() = listenLoop.isActive

    override suspend fun publish(trigger: InboundWebhookTrigger): Either<MiruError, Unit> =
        either {
            val payload = TriggerRelayCodec.encode(trigger).bind()
            withContext(Dispatchers.IO) {
                Either.catch {
                    publishConnectionProvider().use { conn ->
                        conn.prepareStatement("SELECT pg_notify(?, ?)").use { stmt ->
                            stmt.setString(1, channel)
                            stmt.setString(2, payload)
                            stmt.executeQuery().use { rs ->
                                while (rs.next()) {
                                    // Drain result set cleanly to release JDBC resources.
                                }
                            }
                        }
                    }
                }
            }.mapLeft { err ->
                logger.warn(
                    "Failed to publish inbound webhook trigger via PostgreSQL pg_notify on '{}': {}",
                    channel,
                    listenLoop.redact(err.message),
                )
                MiruError.ServiceUnavailable(
                    message = "Inbound webhook trigger relay is temporarily unavailable; please retry shortly",
                    retryAfterSeconds = RELAY_UNAVAILABLE_RETRY_AFTER_SECONDS,
                )
            }.bind()
        }

    override fun addTriggerListener(listener: (InboundWebhookTrigger) -> Unit): () -> Unit {
        triggerListeners += listener
        return { triggerListeners -= listener }
    }

    override fun start() = listenLoop.start()

    override suspend fun stop() = listenLoop.stop()

    override fun close() = listenLoop.close()

    private fun handlePayload(payload: String) {
        val trigger = TriggerRelayCodec.decode(payload)
        if (trigger == null) {
            logger.warn("Ignoring malformed inbound trigger relay payload on channel '{}'", channel)
            return
        }
        for (listener in triggerListeners) {
            Either.catch { listener(trigger) }.onLeft { err ->
                logger.warn(
                    "Inbound trigger relay listener failed for topic {}: {}",
                    trigger.topic.wireValue,
                    listenLoop.redact(err.message),
                )
            }
        }
    }

    companion object {
        const val DEFAULT_POLL_TIMEOUT_MS: Int = PostgresListenLoop.DEFAULT_POLL_TIMEOUT_MS
        const val DEFAULT_HEALTH_CHECK_INTERVAL_MS: Long = PostgresListenLoop.DEFAULT_HEALTH_CHECK_INTERVAL_MS
        const val DEFAULT_INITIAL_BACKOFF_MS: Long = PostgresListenLoop.DEFAULT_INITIAL_BACKOFF_MS
        const val DEFAULT_MAX_BACKOFF_MS: Long = PostgresListenLoop.DEFAULT_MAX_BACKOFF_MS

        internal fun pollPgNotifications(
            conn: Connection,
            timeoutMs: Int,
        ): List<Pair<String, String>> = PostgresListenLoop.pollPgNotifications(conn, timeoutMs)

        /**
         * Builds a relay bus publishing over [handle]'s writable HikariCP pool and listening on a
         * dedicated leader-only direct JDBC connection configured from [config].
         */
        fun forConfig(
            config: DatabaseConfig.Postgres,
            handle: DatabaseHandle,
            channel: String = TriggerRelayCodec.DEFAULT_CHANNEL,
        ): PostgresTriggerRelayBus = forConfig(config = config, dataSource = handle.dataSource, channel = channel)

        /**
         * Builds a relay bus publishing over [dataSource] (the writable HikariCP pool) and listening
         * on a dedicated leader-only direct JDBC connection configured from [config].
         */
        fun forConfig(
            config: DatabaseConfig.Postgres,
            dataSource: DataSource,
            channel: String = TriggerRelayCodec.DEFAULT_CHANNEL,
        ): PostgresTriggerRelayBus =
            PostgresTriggerRelayBus(
                channel = channel,
                publishConnectionProvider = { dataSource.connection },
                listenConnectionFactory = PostgresListenLoop.directConnectionFactory(config, "miru-inbound-trigger-relay"),
                passwordToRedact = config.password,
            )
    }
}
