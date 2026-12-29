package app.hononeko.miru.persistence

import app.hononeko.miru.domain.logging.kv
import arrow.core.Either
import arrow.core.getOrElse
import org.slf4j.LoggerFactory
import java.sql.Connection
import javax.sql.DataSource
import kotlin.math.abs

enum class HistorySearchTrgmStatus {
    INDEX_PRESENT,
    EXTENSION_MISSING,
    INDEX_MISSING,
    CHECK_FAILED,
}

/**
 * Opt-in PostgreSQL physical storage tuning helpers (see `docs/architecture/adr-002-postgres-brin-and-partitioning.md`).
 *
 * A `BRIN` index on `playback_history(stopped_at_ms)` cuts wide 30d/90d/365d range-scan latency by 24–44% and
 * buffer I/O by 3.2× on chronologically correlated 1M–10M+ play tables (`|correlation| >= 0.5`), but triggers
 * PostgreSQL's `indxpath.c` bitmap-index pruning pitfall (falling back to full-table `Seq Scan`) on uncorrelated
 * tables (`|correlation| ~ 0`). It is therefore strictly opt-in via `DATABASE_PG_BRIN_ENABLED=true`.
 */
internal object PostgresStorageTuning {
    private val logger = LoggerFactory.getLogger(PostgresStorageTuning::class.java)

    internal const val BRIN_INDEX_NAME = "idx_playback_history_stopped_at_brin"
    internal const val SEARCH_TRGM_INDEX_NAME = "idx_history_media_dim_search_trgm"
    internal const val MIN_RECOMMENDED_CORRELATION = 0.5
    // Distinct from LEADER_ELECTION_LOCK_KEY ("MIRULEAD"): ASCII "MIRUBRIN" = 0x4D4952554252494E
    internal const val BRIN_TUNING_LOCK_KEY = 0x4D4952554252494EL

    private const val READ_HISTORY_SEARCH_TRGM_STATUS_SQL =
        "SELECT " +
            "EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'pg_trgm'), " +
            "EXISTS (" +
            "SELECT 1 FROM pg_class c " +
            "JOIN pg_index i ON i.indexrelid = c.oid " +
            "JOIN pg_class t ON t.oid = i.indrelid " +
            "WHERE pg_table_is_visible(t.oid) " +
            "AND t.relname = 'history_media_dim' " +
            "AND c.relname = '$SEARCH_TRGM_INDEX_NAME' " +
            "AND i.indisvalid = true" +
            ")"

    private const val CREATE_BRIN_INDEX_SQL =
        "CREATE INDEX CONCURRENTLY IF NOT EXISTS $BRIN_INDEX_NAME " +
            "ON playback_history USING brin (stopped_at_ms) " +
            "WITH (pages_per_range = 32, autosummarize = on)"

    private const val DROP_BRIN_INDEX_SQL =
        "DROP INDEX CONCURRENTLY IF EXISTS $BRIN_INDEX_NAME"

    private const val READ_BRIN_INDEX_STATE_SQL =
        "SELECT i.indisvalid " +
            "FROM pg_class c " +
            "JOIN pg_index i ON i.indexrelid = c.oid " +
            "JOIN pg_class t ON t.oid = i.indrelid " +
            "WHERE pg_table_is_visible(t.oid) " +
            "AND t.relname = 'playback_history' " +
            "AND c.relname = '$BRIN_INDEX_NAME'"

    private const val READ_CORRELATION_SQL =
        "SELECT s.correlation " +
            "FROM pg_stats s " +
            "JOIN pg_namespace n ON n.nspname = s.schemaname " +
            "JOIN pg_class t ON t.relnamespace = n.oid AND t.relname = s.tablename " +
            "WHERE pg_table_is_visible(t.oid) " +
            "AND s.tablename = 'playback_history' " +
            "AND s.attname = 'stopped_at_ms'"

    private const val TRY_ACQUIRE_TUNING_LOCK_SQL = "SELECT pg_try_advisory_lock($BRIN_TUNING_LOCK_KEY)"
    private const val RELEASE_TUNING_LOCK_SQL = "SELECT pg_advisory_unlock($BRIN_TUNING_LOCK_KEY)"
    private const val SET_STATEMENT_TIMEOUT_SQL = "SELECT set_config('statement_timeout', ?, false)"
    private const val DEFAULT_LOCK_POLL_INTERVAL_MS = 50L

    private enum class BrinIndexState {
        ABSENT,
        VALID,
        INVALID,
    }

    fun reconcileBrinIndex(
        dataSource: DataSource,
        enabled: Boolean,
        statementTimeoutMs: Int = 0,
        lockPollIntervalMs: Long = DEFAULT_LOCK_POLL_INTERVAL_MS,
    ): Double? =
        dataSource.connection.use { conn ->
            val initialState = readBrinIndexState(conn)
            if (!enabled && initialState == BrinIndexState.ABSENT) {
                return@use null
            }
            if (enabled && initialState == BrinIndexState.VALID) {
                val correlation = readStoppedAtCorrelation(conn)
                logBrinStatus(correlation)
                return@use correlation
            }

            withConcurrentDdlSession(conn, statementTimeoutMs, lockPollIntervalMs) {
                val lockedState = readBrinIndexState(conn)
                applyDesiredBrinState(conn, enabled = enabled, currentState = lockedState)
            }

            if (enabled) {
                val correlation = readStoppedAtCorrelation(conn)
                logBrinStatus(correlation)
                correlation
            } else {
                null
            }
        }

    private fun applyDesiredBrinState(
        conn: Connection,
        enabled: Boolean,
        currentState: BrinIndexState,
    ) {
        if (enabled) {
            when (currentState) {
                BrinIndexState.VALID -> Unit
                BrinIndexState.INVALID -> {
                    logger.warn(
                        "Found invalid PostgreSQL BRIN index {} on playback_history(stopped_at_ms); " +
                            "dropping and recreating online",
                        BRIN_INDEX_NAME,
                    )
                    executeStatement(conn, DROP_BRIN_INDEX_SQL)
                    executeStatement(conn, CREATE_BRIN_INDEX_SQL)
                }
                BrinIndexState.ABSENT -> executeStatement(conn, CREATE_BRIN_INDEX_SQL)
            }
        } else if (currentState != BrinIndexState.ABSENT) {
            executeStatement(conn, DROP_BRIN_INDEX_SQL)
            logger.info(
                "Dropped PostgreSQL BRIN index {} on playback_history(stopped_at_ms) " +
                    "because DATABASE_PG_BRIN_ENABLED is false",
                BRIN_INDEX_NAME,
            )
        }
    }

    private inline fun withConcurrentDdlSession(
        conn: Connection,
        statementTimeoutMs: Int,
        lockPollIntervalMs: Long,
        block: () -> Unit,
    ) {
        val previousAutoCommit = conn.autoCommit
        var timeoutDisabled = false
        var lockHeld = false
        var primaryError: Throwable? = null
        var cleanupError: Throwable? = null
        try {
            if (!previousAutoCommit) {
                conn.autoCommit = true
            }
            if (statementTimeoutMs > 0) {
                setStatementTimeout(conn, 0)
                timeoutDisabled = true
            }
            acquireAdvisoryLockNonBlocking(conn, lockPollIntervalMs)
            lockHeld = true
            block()
        } catch (t: Throwable) {
            primaryError = t
            throw t
        } finally {
            if (lockHeld) {
                cleanupError = runCleanupStep(primaryError, cleanupError) { executeQueryDiscard(conn, RELEASE_TUNING_LOCK_SQL) }
            }
            if (timeoutDisabled) {
                cleanupError =
                    runCleanupStep(primaryError, cleanupError) {
                        setStatementTimeout(conn, statementTimeoutMs)
                    }
            }
            if (!previousAutoCommit) {
                cleanupError = runCleanupStep(primaryError, cleanupError) { conn.autoCommit = false }
            }
        }
        cleanupError?.let { throw it }
    }

    /**
     * Uses non-blocking `pg_try_advisory_lock` + client-side sleep instead of blocking `pg_advisory_lock`.
     * A session blocked inside `SELECT pg_advisory_lock(...)` holds a live virtual transaction (VXID) that
     * `CREATE/DROP INDEX CONCURRENTLY` waits on, causing a PostgreSQL deadlock across concurrent pods.
     */
    private fun acquireAdvisoryLockNonBlocking(
        conn: Connection,
        pollIntervalMs: Long,
    ) {
        while (!tryAcquireAdvisoryLock(conn)) {
            if (pollIntervalMs > 0L) {
                Thread.sleep(pollIntervalMs)
            }
        }
    }

    private fun tryAcquireAdvisoryLock(conn: Connection): Boolean =
        conn.createStatement().use { stmt ->
            stmt.executeQuery(TRY_ACQUIRE_TUNING_LOCK_SQL).use { rs ->
                rs.next() && rs.getBoolean(1)
            }
        }

    private inline fun runCleanupStep(
        primaryError: Throwable?,
        existingCleanupError: Throwable?,
        step: () -> Unit,
    ): Throwable? =
        try {
            step()
            existingCleanupError
        } catch (ex: Throwable) {
            if (primaryError != null) {
                primaryError.addSuppressed(ex)
                existingCleanupError
            } else if (existingCleanupError != null) {
                existingCleanupError.addSuppressed(ex)
                existingCleanupError
            } else {
                ex
            }
        }

    private fun setStatementTimeout(
        conn: Connection,
        timeoutMs: Int,
    ) {
        conn.prepareStatement(SET_STATEMENT_TIMEOUT_SQL).use { stmt ->
            stmt.setString(1, timeoutMs.toString())
            stmt.executeQuery().use { rs ->
                rs.next()
            }
        }
    }

    private fun executeStatement(
        conn: Connection,
        sql: String,
    ) {
        conn.createStatement().use { stmt ->
            stmt.execute(sql)
        }
    }

    private fun executeQueryDiscard(
        conn: Connection,
        sql: String,
    ) {
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rs ->
                rs.next()
            }
        }
    }

    private fun readBrinIndexState(conn: Connection): BrinIndexState =
        conn.createStatement().use { stmt ->
            stmt.executeQuery(READ_BRIN_INDEX_STATE_SQL).use { rs ->
                if (!rs.next()) {
                    BrinIndexState.ABSENT
                } else if (rs.getBoolean(1)) {
                    BrinIndexState.VALID
                } else {
                    BrinIndexState.INVALID
                }
            }
        }

    private fun readStoppedAtCorrelation(conn: Connection): Double? =
        conn.createStatement().use { stmt ->
            stmt.executeQuery(READ_CORRELATION_SQL).use { rs ->
                if (rs.next()) {
                    val value = rs.getDouble(1)
                    if (rs.wasNull()) null else value
                } else {
                    null
                }
            }
        }

    fun checkHistorySearchTrgmIndex(dataSource: DataSource): HistorySearchTrgmStatus {
        val status =
            Either
                .catch {
                    dataSource.connection.use { conn ->
                        conn.createStatement().use { stmt ->
                            stmt.executeQuery(READ_HISTORY_SEARCH_TRGM_STATUS_SQL).use { rs ->
                                if (!rs.next()) {
                                    HistorySearchTrgmStatus.CHECK_FAILED
                                } else {
                                    val hasExtension = rs.getBoolean(1)
                                    val hasIndex = rs.getBoolean(2)
                                    when {
                                        hasIndex -> HistorySearchTrgmStatus.INDEX_PRESENT
                                        !hasExtension -> HistorySearchTrgmStatus.EXTENSION_MISSING
                                        else -> HistorySearchTrgmStatus.INDEX_MISSING
                                    }
                                }
                            }
                        }
                    }
                }.getOrElse { ex ->
                    logger.warn(
                        "Failed to inspect PostgreSQL pg_trgm history search index {} ({})",
                        SEARCH_TRGM_INDEX_NAME,
                        ex.message ?: ex.javaClass.simpleName,
                        kv("pg_trgm_index", SEARCH_TRGM_INDEX_NAME),
                        kv("pg_trgm_status", HistorySearchTrgmStatus.CHECK_FAILED.name.lowercase()),
                    )
                    return HistorySearchTrgmStatus.CHECK_FAILED
                }

        logHistorySearchTrgmStatus(status)
        return status
    }

    private fun logHistorySearchTrgmStatus(status: HistorySearchTrgmStatus) {
        when (status) {
            HistorySearchTrgmStatus.INDEX_PRESENT ->
                logger.info(
                    "PostgreSQL trigram history search index {} is present",
                    SEARCH_TRGM_INDEX_NAME,
                    kv("pg_trgm_extension", true),
                    kv("pg_trgm_index", SEARCH_TRGM_INDEX_NAME),
                    kv("pg_trgm_index_present", true),
                )
            HistorySearchTrgmStatus.EXTENSION_MISSING ->
                logger.warn(
                    "PostgreSQL pg_trgm extension is missing; {} was not created and history substring search " +
                        "will fall back to sequential ILIKE scans. Remediation: enable pg_trgm " +
                        "('CREATE EXTENSION IF NOT EXISTS pg_trgm;') and create {} concurrently on " +
                        "history_media_dim using gin_trgm_ops (schema-qualified as <schema>.gin_trgm_ops if " +
                        "pg_trgm is installed in a non-default schema) on LOWER(title), LOWER(parent_title), " +
                        "and LOWER(grandparent_title).",
                    SEARCH_TRGM_INDEX_NAME,
                    SEARCH_TRGM_INDEX_NAME,
                    kv("pg_trgm_extension", false),
                    kv("pg_trgm_index", SEARCH_TRGM_INDEX_NAME),
                    kv("pg_trgm_index_present", false),
                    kv("pg_trgm_status", status.name.lowercase()),
                )
            HistorySearchTrgmStatus.INDEX_MISSING ->
                logger.warn(
                    "PostgreSQL pg_trgm extension is installed, but a valid {} is missing on history_media_dim; " +
                        "history substring search will fall back to sequential ILIKE scans. Remediation: if an " +
                        "invalid index exists, run 'DROP INDEX CONCURRENTLY IF EXISTS {};', then " +
                        "CREATE INDEX CONCURRENTLY IF NOT EXISTS {} ON history_media_dim USING gin " +
                        "(LOWER(title) gin_trgm_ops, LOWER(parent_title) gin_trgm_ops, " +
                        "LOWER(grandparent_title) gin_trgm_ops) (schema-qualify <schema>.gin_trgm_ops if " +
                        "pg_trgm is installed in a non-default schema).",
                    SEARCH_TRGM_INDEX_NAME,
                    SEARCH_TRGM_INDEX_NAME,
                    SEARCH_TRGM_INDEX_NAME,
                    kv("pg_trgm_extension", true),
                    kv("pg_trgm_index", SEARCH_TRGM_INDEX_NAME),
                    kv("pg_trgm_index_present", false),
                    kv("pg_trgm_status", status.name.lowercase()),
                )
            HistorySearchTrgmStatus.CHECK_FAILED -> Unit
        }
    }

    private fun logBrinStatus(correlation: Double?) {
        if (correlation != null && abs(correlation) < MIN_RECOMMENDED_CORRELATION) {
            logger.warn(
                "PostgreSQL BRIN index {} is enabled, but playback_history.stopped_at_ms physical correlation is {} " +
                    "(|correlation| < {}). Low correlation can cause PostgreSQL to prune B-tree bitmap plans " +
                    "in favor of Seq Scan; run CLUSTER playback_history USING idx_playback_history_stopped_at " +
                    "(or pg_repack) or disable DATABASE_PG_BRIN_ENABLED.",
                BRIN_INDEX_NAME,
                correlation,
                MIN_RECOMMENDED_CORRELATION,
            )
        } else {
            logger.info(
                "PostgreSQL BRIN index {} ensured on playback_history(stopped_at_ms) (correlation={})",
                BRIN_INDEX_NAME,
                correlation ?: "unknown",
            )
        }
    }
}
