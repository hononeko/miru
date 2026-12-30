package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import arrow.core.Either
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
import org.slf4j.Logger
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean

private val CHANNEL_REGEX = Regex("^[a-z_][a-z0-9_]{0,62}$")

/**
 * Shared direct-JDBC PostgreSQL `LISTEN` subscriber engine used outside HikariCP by both
 * `PostgresAuthCacheInvalidationBus` (`restartable = false`) and `PostgresTriggerRelayBus`
 * (`restartable = true`).
 *
 * Encapsulates channel validation, `LISTEN <channel>`, `PGConnection.getNotifications` polling,
 * periodic `SELECT 1` keepalive, exponential reconnect backoff, password redaction, job-identity
 * isolation across overlapping `stop()`/`start()` cycles, and `NonCancellable` JDBC socket teardown.
 */
@Suppress("LongParameterList")
internal class PostgresListenLoop(
    val channel: String,
    private val label: String,
    scopeName: String,
    private val listenerCoroutineName: String,
    private val logger: Logger,
    private val connectionFactory: () -> Connection,
    private val notificationPoller: (Connection, Int) -> List<Pair<String, String>> = ::pollPgNotifications,
    private val pollTimeoutMs: Int = DEFAULT_POLL_TIMEOUT_MS,
    private val healthCheckIntervalMs: Long = DEFAULT_HEALTH_CHECK_INTERVAL_MS,
    private val initialBackoffMs: Long = DEFAULT_INITIAL_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    private val passwordToRedact: String? = null,
    private val restartable: Boolean = false,
    private val disconnectLogSuffix: String = "",
    scope: CoroutineScope? = null,
    private val ownsScope: Boolean = scope == null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onBeforeActive: () -> Unit = {},
    private val onBecameInactive: () -> Unit = {},
    private val onNotification: (channel: String, payload: String) -> Unit,
) : AutoCloseable {
    init {
        require(CHANNEL_REGEX.matches(channel)) { "Invalid PostgreSQL LISTEN channel identifier: '$channel'" }
        require(pollTimeoutMs > 0) { "pollTimeoutMs must be > 0" }
        require(healthCheckIntervalMs > 0L) { "healthCheckIntervalMs must be > 0" }
        require(initialBackoffMs > 0L) { "initialBackoffMs must be > 0" }
        require(maxBackoffMs >= initialBackoffMs) { "maxBackoffMs must be >= initialBackoffMs" }
    }

    private val scope: CoroutineScope =
        scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName(scopeName))
    private val active = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private val connLock = Any()
    private var connection: Connection? = null
    private var listenerJob: Job? = null

    val isActive: Boolean
        get() = active.get()

    fun start() {
        synchronized(lifecycleLock) {
            val blocked = closed.get() || (!restartable && stopping.get())
            if (blocked || listenerJob?.isActive == true) {
                return
            }
            if (restartable) {
                stopping.set(false)
            }
            listenerJob = scope.launch(CoroutineName(listenerCoroutineName)) { runListenerLoop() }
        }
    }

    suspend fun stop() {
        val currentJob: Job?
        val becameInactive: Boolean
        synchronized(lifecycleLock) {
            stopping.set(true)
            becameInactive = active.getAndSet(false)
            currentJob = listenerJob.also { listenerJob = null }
        }
        if (becameInactive) {
            onBecameInactive()
        }
        currentJob?.cancel()
        withContext(NonCancellable + Dispatchers.IO) { closeActiveConnection() }
        currentJob?.cancelAndJoin()
        if (!restartable && ownsScope && closed.compareAndSet(false, true)) {
            scope.cancel()
        }
    }

    override fun close() {
        if (!restartable) {
            if (stopping.get() && closed.get()) {
                return
            }
            runBlocking { stop() }
            return
        }
        if (!closed.compareAndSet(false, true)) {
            return
        }
        runBlocking { stop() }
        if (ownsScope) {
            scope.cancel()
        }
    }

    fun redact(message: String?): String {
        var sanitized = message ?: "Unexpected JDBC error"
        if (!passwordToRedact.isNullOrEmpty()) {
            sanitized = sanitized.replace(passwordToRedact, "***")
        }
        return sanitized.replace(Regex("""(?i)(password=)[^&\s;]+"""), "$1***")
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
                            if (!activateIfCurrent(ownJob)) {
                                activeConn = null
                                withContext(NonCancellable + Dispatchers.IO) { closeConnectionIfSame(conn) }
                                return@catch
                            }
                            backoffMs = initialBackoffMs
                            logger.info("{} active on channel '{}'", label, channel)
                            listenOnConnection(conn, ownJob)
                        }.leftOrNull()
                if (error != null) {
                    if (error is Error) throw error
                    deactivateIfCurrent(ownJob)
                    val failedConn = activeConn
                    activeConn = null
                    withContext(NonCancellable + Dispatchers.IO) {
                        failedConn?.let(::closeConnectionIfSame)
                    }
                    currentCoroutineContext().ensureActive()
                    if (!isCurrentListenerJob(ownJob)) break
                    logger.warn(
                        "{} disconnected ({}); {}retrying in {}ms",
                        label,
                        redact(error.message),
                        disconnectLogSuffix,
                        backoffMs,
                    )
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2L).coerceAtMost(maxBackoffMs)
                }
            }
        } finally {
            deactivateIfCurrent(ownJob)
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

    private fun activateIfCurrent(ownJob: Job?): Boolean {
        if (!isCurrentListenerJob(ownJob)) return false
        // Invoke pre-activation hook (e.g. cache clear) strictly before active flips true.
        onBeforeActive()
        return synchronized(lifecycleLock) {
            val stillCurrent = !stopping.get() && !closed.get() && listenerJob === ownJob
            if (stillCurrent) {
                active.set(true)
            }
            stillCurrent
        }
    }

    private fun deactivateIfCurrent(ownJob: Job?) {
        val becameInactive =
            synchronized(lifecycleLock) {
                if (listenerJob === ownJob || listenerJob == null) {
                    active.getAndSet(false)
                } else {
                    false
                }
            }
        if (becameInactive) {
            onBecameInactive()
        }
    }

    private fun openAndSubscribe(ownJob: Job?): Connection {
        if (!isCurrentListenerJob(ownJob)) {
            throw SQLException("$label stopping")
        }
        val conn = connectionFactory()
        try {
            synchronized(connLock) {
                if (!isCurrentListenerJob(ownJob)) {
                    closeQuietly(conn)
                    throw SQLException("$label stopping")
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
                    if (notifChannel == channel) {
                        onNotification(notifChannel, payload)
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
            logger.debug("Ignoring error closing {} connection: {}", label, redact(ex.message))
        }
    }

    companion object {
        const val DEFAULT_POLL_TIMEOUT_MS: Int = 250
        const val DEFAULT_HEALTH_CHECK_INTERVAL_MS: Long = 5_000L
        const val DEFAULT_INITIAL_BACKOFF_MS: Long = 200L
        const val DEFAULT_MAX_BACKOFF_MS: Long = 5_000L

        fun pollPgNotifications(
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

        fun directConnectionFactory(
            config: DatabaseConfig.Postgres,
            applicationName: String,
        ): () -> Connection {
            val props =
                Properties().apply {
                    setProperty("user", config.user)
                    setProperty("password", config.password)
                    setProperty("ApplicationName", applicationName)
                    setProperty("tcpKeepAlive", "true")
                    setProperty("connectTimeout", "5")
                    setProperty("socketTimeout", "15")
                }
            return { DriverManager.getConnection(config.url, props) }
        }
    }
}
