package app.hononeko.miru.persistence.webhook

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.webhook.inbound.InboundWebhookTrigger
import app.hononeko.miru.webhook.inbound.TriggerRelayBus
import app.hononeko.miru.webhook.inbound.TriggerRelayCodec
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.postgresql.PGConnection
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

private val CHANNEL_REGEX = Regex("^[a-z_][a-z0-9_]{0,62}$")
private const val RELAY_UNAVAILABLE_RETRY_AFTER_SECONDS = 2L

/**
 * Leader-only PostgreSQL `LISTEN/NOTIFY` follower-to-leader relay for inbound webhook triggers.
 *
 * - Standby followers never call [start] and never hold a dedicated `LISTEN` connection; they
 *   relay verified internal trigger metadata via [publish] (`SELECT pg_notify(...)` on HikariCP).
 * - Only the active leader calls [start], adding at most `+1` dedicated JDBC connection
 *   cluster-wide. Unlike always-on listeners, [start]/[stop] is restartable across leader
 *   step-down and re-acquisition; permanent teardown happens in [close].
 */
@Suppress("LongParameterList")
class PostgresTriggerRelayBus(
    val channel: String = TriggerRelayCodec.DEFAULT_CHANNEL,
    private val publishConnectionProvider: () -> Connection,
    private val listenConnectionFactory: () -> Connection,
    private val notificationPoller: (Connection, Int) -> List<Pair<String, String>> = ::pollPgNotifications,
    private val pollTimeoutMs: Int = DEFAULT_POLL_TIMEOUT_MS,
    private val healthCheckIntervalMs: Long = DEFAULT_HEALTH_CHECK_INTERVAL_MS,
    private val initialBackoffMs: Long = DEFAULT_INITIAL_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    private val passwordToRedact: String? = null,
    scope: CoroutineScope? = null,
    private val ownsScope: Boolean = scope == null,
    private val clock: () -> Long = System::currentTimeMillis,
) : TriggerRelayBus {
    init {
        require(CHANNEL_REGEX.matches(channel)) { "Invalid PostgreSQL LISTEN channel identifier: '$channel'" }
        require(pollTimeoutMs > 0) { "pollTimeoutMs must be > 0" }
        require(healthCheckIntervalMs > 0L) { "healthCheckIntervalMs must be > 0" }
        require(initialBackoffMs > 0L) { "initialBackoffMs must be > 0" }
        require(maxBackoffMs >= initialBackoffMs) { "maxBackoffMs must be >= initialBackoffMs" }
    }

    private val logger = LoggerFactory.getLogger(PostgresTriggerRelayBus::class.java)
    private val scope: CoroutineScope =
        scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("pg-inbound-trigger-relay"))
    private val triggerListeners = CopyOnWriteArrayList<(InboundWebhookTrigger) -> Unit>()

    private val listening = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private val connLock = Any()
    private var connection: Connection? = null
    private var listenerJob: Job? = null

    val isListening: Boolean
        get() = listening.get()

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
                    redact(err.message),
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

    override fun start() {
        synchronized(lifecycleLock) {
            if (closed.get() || listenerJob?.isActive == true) {
                return
            }
            stopping.set(false)
            listenerJob = scope.launch(CoroutineName("pg-inbound-trigger-listener")) { runListenerLoop() }
        }
    }

    override suspend fun stop() {
        val currentJob =
            synchronized(lifecycleLock) {
                stopping.set(true)
                listening.set(false)
                listenerJob.also { listenerJob = null }
            }
        currentJob?.cancel()
        withContext(NonCancellable + Dispatchers.IO) { closeActiveConnection() }
        currentJob?.cancelAndJoin()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) {
            return
        }
        runBlocking { stop() }
        if (ownsScope) {
            scope.cancel()
        }
    }

    private suspend fun runListenerLoop() {
        val ownJob = currentCoroutineContext()[Job]
        var backoffMs = initialBackoffMs
        var activeConn: Connection? = null
        try {
            while (currentCoroutineContext().isActive && isCurrentListenerJob(ownJob)) {
                val error =
                    Either
                        .catch {
                            val conn = withContext(Dispatchers.IO) { openAndSubscribe(ownJob) }
                            activeConn = conn
                            if (!markListeningIfCurrent(ownJob)) {
                                activeConn = null
                                withContext(NonCancellable + Dispatchers.IO) { closeConnectionIfSame(conn) }
                                return@catch
                            }
                            backoffMs = initialBackoffMs
                            logger.info("PostgreSQL inbound trigger relay listener active on channel '{}'", channel)
                            listenOnConnection(conn, ownJob)
                        }.leftOrNull()
                if (error != null) {
                    if (error is Error) throw error
                    clearListeningIfCurrent(ownJob)
                    val failedConn = activeConn
                    activeConn = null
                    withContext(NonCancellable + Dispatchers.IO) {
                        failedConn?.let(::closeConnectionIfSame)
                    }
                    currentCoroutineContext().ensureActive()
                    if (!isCurrentListenerJob(ownJob)) break
                    logger.warn(
                        "PostgreSQL inbound trigger relay listener disconnected ({}); retrying in {}ms",
                        redact(error.message),
                        backoffMs,
                    )
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2L).coerceAtMost(maxBackoffMs)
                }
            }
        } finally {
            clearListeningIfCurrent(ownJob)
            val exitingConn = activeConn
            activeConn = null
            if (exitingConn != null) {
                withContext(NonCancellable + Dispatchers.IO) { closeConnectionIfSame(exitingConn) }
            }
        }
    }

    private fun isCurrentListenerJob(ownJob: Job?): Boolean =
        synchronized(lifecycleLock) {
            !stopping.get() && !closed.get() && listenerJob === ownJob
        }

    private fun markListeningIfCurrent(ownJob: Job?): Boolean =
        synchronized(lifecycleLock) {
            val active = !stopping.get() && !closed.get() && listenerJob === ownJob
            if (active) {
                listening.set(true)
            }
            active
        }

    private fun clearListeningIfCurrent(ownJob: Job?) {
        synchronized(lifecycleLock) {
            if (listenerJob === ownJob || listenerJob == null) {
                listening.set(false)
            }
        }
    }

    private fun openAndSubscribe(ownJob: Job?): Connection {
        if (!isCurrentListenerJob(ownJob)) {
            throw SQLException("Relay listener stopping")
        }
        val conn = listenConnectionFactory()
        try {
            synchronized(connLock) {
                if (!isCurrentListenerJob(ownJob)) {
                    closeQuietly(conn)
                    throw SQLException("Relay listener stopping")
                }
                val previous = connection
                connection = conn
                if (previous != null && previous !== conn) {
                    closeQuietly(previous)
                }
            }
            conn.createStatement().use { stmt ->
                stmt.execute("LISTEN $channel")
            }
            return conn
        } catch (ex: Throwable) {
            closeConnectionIfSame(conn)
            throw ex
        }
    }

    private suspend fun listenOnConnection(
        conn: Connection,
        ownJob: Job?,
    ) {
        var lastHealthCheckMs = clock()
        while (currentCoroutineContext().isActive && isCurrentListenerJob(ownJob)) {
            val notifications = withContext(Dispatchers.IO) { notificationPoller(conn, pollTimeoutMs) }
            if (notifications.isNotEmpty()) {
                lastHealthCheckMs = clock()
                for ((notifChannel, payload) in notifications) {
                    if (notifChannel != channel) continue
                    val trigger = TriggerRelayCodec.decode(payload)
                    if (trigger == null) {
                        logger.warn("Ignoring malformed inbound trigger relay payload on channel '{}'", channel)
                    } else {
                        dispatchTrigger(trigger)
                    }
                }
                continue
            }
            val nowMs = clock()
            if (nowMs - lastHealthCheckMs >= healthCheckIntervalMs) {
                withContext(Dispatchers.IO) {
                    conn.createStatement().use { stmt ->
                        stmt.executeQuery("SELECT 1").use { rs -> rs.next() }
                    }
                }
                lastHealthCheckMs = nowMs
            }
        }
    }

    private fun dispatchTrigger(trigger: InboundWebhookTrigger) {
        for (listener in triggerListeners) {
            Either.catch { listener(trigger) }.onLeft { err ->
                logger.warn(
                    "Inbound trigger relay listener failed for topic {}: {}",
                    trigger.topic.wireValue,
                    redact(err.message),
                )
            }
        }
    }

    private fun closeActiveConnection() {
        val current = synchronized(connLock) { connection.also { connection = null } }
        if (current != null) {
            closeQuietly(current)
        }
    }

    private fun closeConnectionIfSame(target: Connection) {
        synchronized(connLock) {
            if (connection === target) {
                connection = null
            }
        }
        closeQuietly(target)
    }

    private fun closeQuietly(conn: Connection) {
        Either.catch { conn.close() }.onLeft { ex ->
            logger.debug("Ignoring error closing PostgreSQL inbound trigger relay connection: {}", redact(ex.message))
        }
    }

    private fun redact(message: String?): String {
        var sanitized = message ?: "Unexpected JDBC error"
        if (!passwordToRedact.isNullOrEmpty()) {
            sanitized = sanitized.replace(passwordToRedact, "***")
        }
        return sanitized.replace(Regex("""(?i)(password=)[^&\s;]+"""), "$1***")
    }

    companion object {
        const val DEFAULT_POLL_TIMEOUT_MS: Int = 250
        const val DEFAULT_HEALTH_CHECK_INTERVAL_MS: Long = 5_000L
        const val DEFAULT_INITIAL_BACKOFF_MS: Long = 200L
        const val DEFAULT_MAX_BACKOFF_MS: Long = 5_000L

        internal fun pollPgNotifications(
            conn: Connection,
            timeoutMs: Int,
        ): List<Pair<String, String>> {
            val pgConn =
                if (conn.isWrapperFor(PGConnection::class.java)) {
                    conn.unwrap(PGConnection::class.java)
                } else {
                    throw SQLException("Connection does not implement org.postgresql.PGConnection")
                }
            val raw = pgConn.getNotifications(timeoutMs) ?: return emptyList()
            return raw.map { notification -> notification.name to notification.parameter }
        }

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
        ): PostgresTriggerRelayBus {
            val props =
                Properties().apply {
                    setProperty("user", config.user)
                    setProperty("password", config.password)
                    setProperty("ApplicationName", "miru-inbound-trigger-relay")
                    setProperty("tcpKeepAlive", "true")
                    setProperty("connectTimeout", "5")
                    setProperty("socketTimeout", "15")
                }
            return PostgresTriggerRelayBus(
                channel = channel,
                publishConnectionProvider = { dataSource.connection },
                listenConnectionFactory = { DriverManager.getConnection(config.url, props) },
                passwordToRedact = config.password,
            )
        }
    }
}
