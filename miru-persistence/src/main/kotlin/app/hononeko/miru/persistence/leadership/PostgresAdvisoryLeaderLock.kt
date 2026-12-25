package app.hononeko.miru.persistence.leadership

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.LeaderElectionConfig
import arrow.core.Either
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.SQLException
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import app.hononeko.miru.leadership.LeaderLock

/**
 * PostgreSQL session-level advisory lock backed by a dedicated direct JDBC connection outside HikariCP.
 */
class PostgresAdvisoryLeaderLock(
    private val lockKey: Long,
    private val connectionFactory: () -> Connection,
    private val passwordToRedact: String? = null,
) : LeaderLock {
    private val logger = LoggerFactory.getLogger(PostgresAdvisoryLeaderLock::class.java)
    private val mutex = Mutex()
    private var connection: Connection? = null
    private var acquired = false

    override suspend fun tryAcquire(): Boolean =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                if (acquired) {
                    return@withContext true
                }
                try {
                    val conn = runInterruptible { ensureConnectionLocked() }
                    conn.prepareStatement(SQL_TRY_ADVISORY_LOCK).use { stmt ->
                        stmt.setLong(1, lockKey)
                        executeQueryCancellable(stmt) { rs ->
                            val granted = rs.next() && rs.getBoolean(1)
                            if (granted) {
                                acquired = true
                            }
                            granted
                        }
                    }
                } catch (ex: SQLException) {
                    closeConnectionLocked()
                    currentCoroutineContext().ensureActive()
                    logger.warn("Failed to acquire PostgreSQL advisory leader lock: {}", redact(ex.message))
                    false
                }
            }
        }

    override suspend fun verifyHeld(): Boolean =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val conn = connection
                if (!acquired || conn == null) {
                    acquired = false
                    closeConnectionLocked()
                    return@withContext false
                }
                try {
                    if (conn.isClosed) {
                        acquired = false
                        closeConnectionLocked()
                        return@withContext false
                    }
                    val held =
                        conn.prepareStatement(SQL_VERIFY_LOCK_HELD).use { stmt ->
                            executeQueryCancellable(stmt) { rs -> rs.next() && rs.getBoolean(1) }
                        }
                    if (!held) {
                        acquired = false
                        closeConnectionLocked()
                    }
                    held
                } catch (ex: SQLException) {
                    acquired = false
                    closeConnectionLocked()
                    currentCoroutineContext().ensureActive()
                    logger.warn("Failed to verify PostgreSQL advisory leader lock: {}", redact(ex.message))
                    false
                }
            }
        }

    override suspend fun release() {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val conn = connection
                try {
                    if (acquired && conn != null && !conn.isClosed) {
                        conn.prepareStatement(SQL_ADVISORY_UNLOCK).use { stmt ->
                            stmt.setLong(1, lockKey)
                            stmt.executeQuery().use { rs -> rs.next() }
                        }
                    }
                } catch (ex: SQLException) {
                    logger.debug(
                        "Best-effort PostgreSQL advisory unlock failed (connection close releases lock): {}",
                        redact(ex.message),
                    )
                } finally {
                    acquired = false
                    closeConnectionLocked()
                }
            }
        }
    }

    private suspend inline fun <T> executeQueryCancellable(
        stmt: PreparedStatement,
        crossinline block: (java.sql.ResultSet) -> T,
    ): T =
        coroutineScope {
            val completed = AtomicBoolean(false)
            val watcher =
                launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!completed.get()) {
                            Either.catch { stmt.cancel() }.fold(ifLeft = {}, ifRight = {})
                        }
                    }
                }
            try {
                stmt.executeQuery().use(block)
            } finally {
                completed.set(true)
                watcher.cancel()
            }
        }

    private fun ensureConnectionLocked(): Connection {
        val existing = connection
        if (existing != null && !existing.isClosed) {
            return existing
        }
        closeConnectionLocked()
        return connectionFactory().also { connection = it }
    }

    private fun closeConnectionLocked() {
        val current = connection
        connection = null
        if (current != null) {
            Either.catch { current.close() }.fold(
                ifLeft = { ex ->
                    logger.debug("Ignoring error closing PostgreSQL leader lock connection: {}", redact(ex.message))
                },
                ifRight = {},
            )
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
        internal const val SQL_TRY_ADVISORY_LOCK = "SELECT pg_try_advisory_lock(?)"
        internal const val SQL_VERIFY_LOCK_HELD =
            "SELECT EXISTS (SELECT 1 FROM pg_locks WHERE pid = pg_backend_pid() AND locktype = 'advisory' AND granted AND objsubid = 1)"
        internal const val SQL_ADVISORY_UNLOCK = "SELECT pg_advisory_unlock(?)"

        /** Builds a lock using direct [DriverManager] connections configured from [config]. */
        fun forConfig(
            config: DatabaseConfig.Postgres,
            lockKey: Long = LeaderElectionConfig.DEFAULT_LOCK_KEY,
        ): PostgresAdvisoryLeaderLock {
            val props =
                Properties().apply {
                    setProperty("user", config.user)
                    setProperty("password", config.password)
                    setProperty("ApplicationName", "miru-leader-lock")
                    setProperty("tcpKeepAlive", "true")
                    setProperty("connectTimeout", "5")
                    setProperty("socketTimeout", "10")
                }
            return PostgresAdvisoryLeaderLock(
                lockKey = lockKey,
                connectionFactory = { DriverManager.getConnection(config.url, props) },
                passwordToRedact = config.password,
            )
        }
    }
}
