package app.hononeko.miru.persistence

import org.slf4j.LoggerFactory
import java.sql.Connection
import javax.sql.DataSource
import kotlin.math.abs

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
    internal const val MIN_RECOMMENDED_CORRELATION = 0.5

    private const val CREATE_BRIN_INDEX_SQL =
        "CREATE INDEX CONCURRENTLY IF NOT EXISTS $BRIN_INDEX_NAME " +
            "ON playback_history USING brin (stopped_at_ms) " +
            "WITH (pages_per_range = 32, autosummarize = on)"

    private const val DROP_BRIN_INDEX_SQL =
        "DROP INDEX CONCURRENTLY IF EXISTS $BRIN_INDEX_NAME"

    private const val BRIN_INDEX_EXISTS_SQL =
        "SELECT 1 FROM pg_indexes " +
            "WHERE schemaname = current_schema() " +
            "AND tablename = 'playback_history' " +
            "AND indexname = '$BRIN_INDEX_NAME'"

    private const val READ_CORRELATION_SQL =
        "SELECT correlation FROM pg_stats " +
            "WHERE schemaname = current_schema() " +
            "AND tablename = 'playback_history' " +
            "AND attname = 'stopped_at_ms'"

    fun reconcileBrinIndex(
        dataSource: DataSource,
        enabled: Boolean,
    ): Double? =
        dataSource.connection.use { conn ->
            if (enabled) {
                withAutoCommit(conn) {
                    conn.createStatement().use { stmt ->
                        stmt.execute(CREATE_BRIN_INDEX_SQL)
                    }
                }
                val correlation = readStoppedAtCorrelation(conn)
                logBrinStatus(correlation)
                correlation
            } else {
                if (brinIndexExists(conn)) {
                    withAutoCommit(conn) {
                        conn.createStatement().use { stmt ->
                            stmt.execute(DROP_BRIN_INDEX_SQL)
                        }
                    }
                    logger.info(
                        "Dropped PostgreSQL BRIN index {} on playback_history(stopped_at_ms) " +
                            "because DATABASE_PG_BRIN_ENABLED is false",
                        BRIN_INDEX_NAME,
                    )
                }
                null
            }
        }

    private inline fun withAutoCommit(
        conn: Connection,
        block: () -> Unit,
    ) {
        val previousAutoCommit = conn.autoCommit
        try {
            if (!previousAutoCommit) {
                conn.autoCommit = true
            }
            block()
        } finally {
            if (!previousAutoCommit) {
                conn.autoCommit = false
            }
        }
    }

    private fun brinIndexExists(conn: Connection): Boolean =
        conn.createStatement().use { stmt ->
            stmt.executeQuery(BRIN_INDEX_EXISTS_SQL).use { rs ->
                rs.next()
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
