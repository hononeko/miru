package app.hononeko.miru.persistence.auth

import app.hononeko.miru.auth.AuthCacheInvalidationBus
import app.hononeko.miru.auth.AuthCacheInvalidationCodec
import app.hononeko.miru.auth.AuthCacheInvalidationMessage
import app.hononeko.miru.config.DatabaseConfig
import arrow.core.Either
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

private val CHANNEL_REGEX = Regex("^[a-z_][a-z0-9_]{0,62}$")

/**
 * Dedicated PostgreSQL `LISTEN/NOTIFY` subscriber outside HikariCP that distributes cross-replica
 * auth cache invalidations with fail-closed health tracking, periodic `SELECT 1` keepalives,
 * exponential reconnect backoff, and cancellation-safe shutdown.
 */
@Suppress("LongParameterList")
class PostgresAuthCacheInvalidationBus(
    val channel: String = AuthCacheInvalidationCodec.DEFAULT_CHANNEL,
    private val connectionFactory: () -> Connection,
    private val notificationPoller: (Connection, Int) -> List<Pair<String, String>> = ::pollPgNotifications,
    private val pollTimeoutMs: Int = DEFAULT_POLL_TIMEOUT_MS,
    private val healthCheckIntervalMs: Long = DEFAULT_HEALTH_CHECK_INTERVAL_MS,
    private val initialBackoffMs: Long = DEFAULT_INITIAL_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    private val passwordToRedact: String? = null,
    scope: CoroutineScope? = null,
    private val ownsScope: Boolean = scope == null,
    private val clock: () -> Long = System::currentTimeMillis,
) : AuthCacheInvalidationBus {
    init {
        require(CHANNEL_REGEX.matches(channel)) { "Invalid PostgreSQL LISTEN channel identifier: '$channel'" }
        require(pollTimeoutMs > 0) { "pollTimeoutMs must be > 0" }
        require(healthCheckIntervalMs > 0L) { "healthCheckIntervalMs must be > 0" }
        require(initialBackoffMs > 0L) { "initialBackoffMs must be > 0" }
        require(maxBackoffMs >= initialBackoffMs) { "maxBackoffMs must be >= initialBackoffMs" }
    }

    private val logger = LoggerFactory.getLogger(PostgresAuthCacheInvalidationBus::class.java)
    private val scope: CoroutineScope =
        scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("pg-auth-invalidation"))
    private val messageListeners = CopyOnWriteArrayList<(AuthCacheInvalidationMessage) -> Unit>()
    private val healthListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    private val healthy = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private val connLock = Any()
    private var connection: Connection? = null
    private var listenerJob: Job? = null

    override val isHealthy: Boolean
        get() = healthy.get()

    override fun start() {
        synchronized(lifecycleLock) {
            if (stopping.get() || closed.get() || listenerJob?.isActive == true) {
                return
            }
            listenerJob = scope.launch(CoroutineName("pg-auth-invalidation-listener")) { runListenerLoop() }
        }
    }

    override suspend fun stop() {
        stopping.set(true)
        transitionHealthy(false)
        val currentJob = synchronized(lifecycleLock) { listenerJob.also { listenerJob = null } }
        currentJob?.cancel()
        withContext(Dispatchers.IO) { closeActiveConnection() }
        currentJob?.cancelAndJoin()
        if (ownsScope && closed.compareAndSet(false, true)) {
            scope.cancel()
        }
    }

    override fun close() {
        if (stopping.get() && closed.get()) {
            return
        }
        runBlocking { stop() }
    }

    override fun addMessageListener(listener: (AuthCacheInvalidationMessage) -> Unit): () -> Unit {
        messageListeners += listener
        return { messageListeners -= listener }
    }

    override fun addHealthListener(listener: (Boolean) -> Unit): () -> Unit {
        healthListeners += listener
        return { healthListeners -= listener }
    }

    private suspend fun runListenerLoop() {
        var backoffMs = initialBackoffMs
        while (currentCoroutineContext().isActive && !stopping.get()) {
            val error =
                Either
                    .catch {
                        val conn = withContext(Dispatchers.IO) { openAndSubscribe() }
                        if (stopping.get() || !currentCoroutineContext().isActive) {
                            withContext(Dispatchers.IO) { closeConnectionIfSame(conn) }
                            return@catch
                        }
                        // Clear caches strictly before flipping healthy=true so no pre-disconnect entry survives.
                        transitionHealthy(true)
                        backoffMs = initialBackoffMs
                        logger.info("PostgreSQL auth cache invalidation listener active on channel '{}'", channel)
                        listenOnConnection(conn)
                    }.leftOrNull()
            if (error != null) {
                if (error is Error) throw error
                transitionHealthy(false)
                withContext(Dispatchers.IO) { closeActiveConnection() }
                currentCoroutineContext().ensureActive()
                if (stopping.get()) break
                logger.warn(
                    "PostgreSQL auth cache invalidation listener disconnected ({}); bypassing auth caches and retrying in {}ms",
                    redact(error.message),
                    backoffMs,
                )
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(maxBackoffMs)
            }
        }
        transitionHealthy(false)
        withContext(Dispatchers.IO) { closeActiveConnection() }
    }

    private fun openAndSubscribe(): Connection {
        closeActiveConnection()
        val conn = connectionFactory()
        try {
            synchronized(connLock) {
                if (stopping.get()) {
                    closeQuietly(conn)
                    throw SQLException("Listener stopping")
                }
                connection = conn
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

    private suspend fun listenOnConnection(conn: Connection) {
        var lastHealthCheckMs = clock()
        while (currentCoroutineContext().isActive && !stopping.get()) {
            val notifications = withContext(Dispatchers.IO) { notificationPoller(conn, pollTimeoutMs) }
            if (notifications.isNotEmpty()) {
                lastHealthCheckMs = clock()
                for ((notifChannel, payload) in notifications) {
                    if (notifChannel == channel) {
                        val message = AuthCacheInvalidationCodec.decode(payload)
                        dispatchMessage(message)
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

    private fun dispatchMessage(message: AuthCacheInvalidationMessage) {
        for (listener in messageListeners) {
            Either.catch { listener(message) }.onLeft { err ->
                logger.warn("Auth cache invalidation listener threw while handling {}: {}", message, redact(err.message))
            }
        }
    }

    private fun transitionHealthy(next: Boolean) {
        if (next) {
            // Clear caches BEFORE allowing reads/writes to use them after reconnect.
            notifyHealthListeners(true)
            healthy.set(true)
        } else {
            val wasHealthy = healthy.getAndSet(false)
            // Always clear on disconnect/error transition even if already false when stopping/retrying,
            // avoiding stale entries if a race populated cache right before health flipped.
            if (wasHealthy) {
                notifyHealthListeners(false)
            }
        }
    }

    private fun notifyHealthListeners(isConnected: Boolean) {
        for (listener in healthListeners) {
            Either.catch { listener(isConnected) }.onLeft { err ->
                logger.warn("Auth cache invalidation health listener threw (connected={}): {}", isConnected, redact(err.message))
            }
        }
    }

    private fun closeActiveConnection() {
        val current =
            synchronized(connLock) {
                connection.also { connection = null }
            }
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
            logger.debug("Ignoring error closing PostgreSQL auth invalidation connection: {}", redact(ex.message))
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

        /** Builds a bus backed by a dedicated direct [DriverManager] connection configured from [config]. */
        fun forConfig(
            config: DatabaseConfig.Postgres,
            channel: String = AuthCacheInvalidationCodec.DEFAULT_CHANNEL,
        ): PostgresAuthCacheInvalidationBus {
            val props =
                Properties().apply {
                    setProperty("user", config.user)
                    setProperty("password", config.password)
                    setProperty("ApplicationName", "miru-auth-invalidation")
                    setProperty("tcpKeepAlive", "true")
                    setProperty("connectTimeout", "5")
                    setProperty("socketTimeout", "15")
                }
            return PostgresAuthCacheInvalidationBus(
                channel = channel,
                connectionFactory = { DriverManager.getConnection(config.url, props) },
                passwordToRedact = config.password,
            )
        }
    }
}
