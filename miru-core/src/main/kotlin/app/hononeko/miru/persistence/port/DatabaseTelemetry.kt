package app.hononeko.miru.persistence.port

import app.hononeko.miru.domain.logging.kv
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicReference

private const val NANOS_PER_MILLI = 1_000_000L
private const val MAX_OPERATION_LABEL_LENGTH = 64

/**
 * Strictly bounded core write operation categories exported as the `operation` Prometheus label
 * on `miru_core_write_duration_seconds`.
 */
enum class CoreWriteOperation(
    val label: String,
) {
    SESSION_FINALIZE("session_finalize"),
    SESSION_UPSERT("session_upsert"),
    IMPORT_BATCH("import_batch"),
    LIBRARY_SYNC("library_sync"),
    MEDIA_GRAPH_UPSERT("media_graph_upsert"),
    ;

    companion object {
        private val BY_DB_OPERATION: Map<String, CoreWriteOperation> =
            mapOf(
                "active_session_finalize" to SESSION_FINALIZE,
                "playback_history_insert" to SESSION_FINALIZE,
                "playback_history_insert_if_absent" to SESSION_FINALIZE,
                "playback_history_update_merged" to SESSION_FINALIZE,
                "active_session_upsert" to SESSION_UPSERT,
                "active_session_upsert_batch" to SESSION_UPSERT,
                "active_session_delete_by_key" to SESSION_UPSERT,
                "active_session_delete_stale_missing" to SESSION_UPSERT,
                "session_fast_progress" to SESSION_UPSERT,
                "session_reconcile" to SESSION_UPSERT,
                "playback_history_insert_batch_if_absent" to IMPORT_BATCH,
                "library_upsert_section" to LIBRARY_SYNC,
                "library_insert_snapshot" to LIBRARY_SYNC,
                "library_upsert_media_items" to LIBRARY_SYNC,
                "library_delete_items_not_in" to LIBRARY_SYNC,
                "library_replace_user_access" to LIBRARY_SYNC,
                "library_compact_snapshots" to LIBRARY_SYNC,
                "media_graph_upsert" to MEDIA_GRAPH_UPSERT,
            )

        fun fromDatabaseOperation(operation: String): CoreWriteOperation? = BY_DB_OPERATION[operation]
    }
}

/**
 * Decoupled telemetry observer implemented by [app.hononeko.miru.metrics.MiruMetricsService]
 * without introducing a Micrometer dependency into `persistence`.
 */
interface DatabaseTelemetryListener {
    fun onCoreWrite(
        operation: CoreWriteOperation,
        durationNanos: Long,
    ) {}

    fun onWriteWait(
        priority: WritePriority,
        durationNanos: Long,
    ) {}

    fun onBusyRetry() {}

    fun onRollupMaintenance(
        durationNanos: Long,
        rebuilt: Boolean,
    ) {}

    fun onRollupDriftState(pending: Boolean) {}

    fun onSessionReconcile(
        trigger: String,
        durationNanos: Long,
    ) {}
}

/**
 * Per-database telemetry sink holding the slow-query threshold (`DB_SLOW_QUERY_MS`) and an optional
 * Prometheus [DatabaseTelemetryListener]. Emits structured JSON `WARN` logs via [kv] whenever a DB
 * write or read exceeds [slowQueryThresholdMs], never logging SQL literals, bind values, or PII.
 */
class DatabaseTelemetry(
    val slowQueryThresholdMs: Long = DEFAULT_SLOW_QUERY_THRESHOLD_MS,
    private val slowQueryLogger: Logger = LoggerFactory.getLogger("app.hononeko.miru.persistence.SlowQuery"),
    listener: DatabaseTelemetryListener? = null,
) {
    private val listenerRef = AtomicReference<DatabaseTelemetryListener?>(listener)

    fun attachListener(listener: DatabaseTelemetryListener?) {
        listenerRef.set(listener)
    }

    fun recordCoreWrite(
        operation: CoreWriteOperation,
        durationNanos: Long,
    ) {
        if (durationNanos < 0L) return
        listenerRef.get()?.onCoreWrite(operation, durationNanos)
    }

    fun recordWriteWait(
        priority: WritePriority,
        durationNanos: Long,
    ) {
        if (durationNanos < 0L) return
        listenerRef.get()?.onWriteWait(priority, durationNanos)
    }

    fun recordBusyRetry() {
        listenerRef.get()?.onBusyRetry()
    }

    fun recordRollupMaintenance(
        durationNanos: Long,
        rebuilt: Boolean,
    ) {
        if (durationNanos < 0L) return
        listenerRef.get()?.onRollupMaintenance(durationNanos, rebuilt)
    }

    fun recordRollupDriftPending(pending: Boolean) {
        listenerRef.get()?.onRollupDriftState(pending)
    }

    fun recordSessionReconcile(
        trigger: String,
        durationNanos: Long,
    ) {
        if (durationNanos < 0L) return
        listenerRef.get()?.onSessionReconcile(trigger, durationNanos)
    }

    fun recordDatabaseOperation(
        operation: String,
        isReadOnly: Boolean,
        durationNanos: Long,
    ) {
        val safeNanos = durationNanos.coerceAtLeast(0L)
        val coreOp = if (!isReadOnly) CoreWriteOperation.fromDatabaseOperation(operation) else null
        if (coreOp != null) {
            recordCoreWrite(coreOp, safeNanos)
        }
        val durationMs = safeNanos / NANOS_PER_MILLI
        if (slowQueryThresholdMs > 0L && durationMs >= slowQueryThresholdMs) {
            val dbKind =
                when {
                    isReadOnly -> "db_read"
                    coreOp != null -> "core_write"
                    else -> "db_write"
                }
            val safeOp = sanitizeOperationLabel(operation)
            slowQueryLogger.warn(
                "Slow database operation {} {} {} {} {}",
                kv("db_kind", dbKind),
                kv("db_operation", safeOp),
                kv("duration_ms", durationMs),
                kv("threshold_ms", slowQueryThresholdMs),
                kv("db_read_only", isReadOnly),
            )
        }
    }

    companion object {
        const val DEFAULT_SLOW_QUERY_THRESHOLD_MS = 500L

        fun sanitizeOperationLabel(raw: String): String {
            val cleaned =
                raw
                    .trim()
                    .replace(Regex("[^a-zA-Z0-9_.-]"), "_")
                    .take(MAX_OPERATION_LABEL_LENGTH)
            return cleaned.ifEmpty { "unknown" }
        }
    }
}
