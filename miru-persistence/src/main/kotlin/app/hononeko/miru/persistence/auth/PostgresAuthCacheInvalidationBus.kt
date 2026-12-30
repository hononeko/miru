package app.hononeko.miru.persistence.auth

import app.hononeko.miru.auth.AuthCacheInvalidationBus
import app.hononeko.miru.auth.AuthCacheInvalidationCodec
import app.hononeko.miru.auth.AuthCacheInvalidationMessage
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.PostgresListenLoop
import arrow.core.Either
import kotlinx.coroutines.CoroutineScope
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Dedicated PostgreSQL `LISTEN/NOTIFY` subscriber outside HikariCP that distributes cross-replica
 * auth cache invalidations with fail-closed health tracking, periodic `SELECT 1` keepalives,
 * exponential reconnect backoff, and cancellation-safe shutdown.
 */
@Suppress("LongParameterList")
class PostgresAuthCacheInvalidationBus(
    val channel: String = AuthCacheInvalidationCodec.DEFAULT_CHANNEL,
    connectionFactory: () -> Connection,
    notificationPoller: (Connection, Int) -> List<Pair<String, String>> = ::pollPgNotifications,
    pollTimeoutMs: Int = DEFAULT_POLL_TIMEOUT_MS,
    healthCheckIntervalMs: Long = DEFAULT_HEALTH_CHECK_INTERVAL_MS,
    initialBackoffMs: Long = DEFAULT_INITIAL_BACKOFF_MS,
    maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    passwordToRedact: String? = null,
    scope: CoroutineScope? = null,
    ownsScope: Boolean = scope == null,
    clock: () -> Long = System::currentTimeMillis,
) : AuthCacheInvalidationBus {
    private val logger = LoggerFactory.getLogger(PostgresAuthCacheInvalidationBus::class.java)
    private val messageListeners = CopyOnWriteArrayList<(AuthCacheInvalidationMessage) -> Unit>()
    private val healthListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    private val listenLoop =
        PostgresListenLoop(
            channel = channel,
            label = "PostgreSQL auth cache invalidation listener",
            scopeName = "pg-auth-invalidation",
            listenerCoroutineName = "pg-auth-invalidation-listener",
            logger = logger,
            connectionFactory = connectionFactory,
            notificationPoller = notificationPoller,
            pollTimeoutMs = pollTimeoutMs,
            healthCheckIntervalMs = healthCheckIntervalMs,
            initialBackoffMs = initialBackoffMs,
            maxBackoffMs = maxBackoffMs,
            passwordToRedact = passwordToRedact,
            restartable = false,
            disconnectLogSuffix = "bypassing auth caches and ",
            scope = scope,
            ownsScope = ownsScope,
            clock = clock,
            onBeforeActive = { notifyHealthListeners(true) },
            onBecameInactive = { notifyHealthListeners(false) },
            onNotification = { _, payload -> dispatchMessage(AuthCacheInvalidationCodec.decode(payload)) },
        )

    override val isHealthy: Boolean
        get() = listenLoop.isActive

    override fun start() = listenLoop.start()

    override suspend fun stop() = listenLoop.stop()

    override fun close() = listenLoop.close()

    override fun addMessageListener(listener: (AuthCacheInvalidationMessage) -> Unit): () -> Unit {
        messageListeners += listener
        return { messageListeners -= listener }
    }

    override fun addHealthListener(listener: (Boolean) -> Unit): () -> Unit {
        healthListeners += listener
        return { healthListeners -= listener }
    }

    private fun dispatchMessage(message: AuthCacheInvalidationMessage) {
        for (listener in messageListeners) {
            Either.catch { listener(message) }.onLeft { err ->
                logger.warn("Auth cache invalidation listener threw while handling {}: {}", message, listenLoop.redact(err.message))
            }
        }
    }

    private fun notifyHealthListeners(isConnected: Boolean) {
        for (listener in healthListeners) {
            Either.catch { listener(isConnected) }.onLeft { err ->
                logger.warn(
                    "Auth cache invalidation health listener threw (connected={}): {}",
                    isConnected,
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

        /** Builds a bus backed by a dedicated direct [java.sql.DriverManager] connection configured from [config]. */
        fun forConfig(
            config: DatabaseConfig.Postgres,
            channel: String = AuthCacheInvalidationCodec.DEFAULT_CHANNEL,
        ): PostgresAuthCacheInvalidationBus =
            PostgresAuthCacheInvalidationBus(
                channel = channel,
                connectionFactory = PostgresListenLoop.directConnectionFactory(config, "miru-auth-invalidation"),
                passwordToRedact = config.password,
            )
    }
}
