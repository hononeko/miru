package app.hononeko.miru.metrics

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Domain meter binder for core database write latencies, SQLite write-gate waits and busy retries,
 * active session reconciliation cycles, and playback rollup drift/maintenance telemetry.
 */
class DatabaseAndJobMetricsBinder(
    private val registry: PrometheusMeterRegistry,
) {
    private val rollupDriftPending = AtomicInteger(0)

    private val busyRetriesCounter: Counter =
        Counter
            .builder(MiruMetricsService.METRIC_DB_BUSY_RETRIES_TOTAL)
            .description("Total SQLite busy/lock retry attempts on write transactions")
            .register(registry)

    init {
        Gauge
            .builder(MiruMetricsService.METRIC_ROLLUP_DRIFT_PENDING) { rollupDriftPending.get().toDouble() }
            .description("Whether playback stats rollup reconciliation drift is pending (1=pending, 0=in sync)")
            .register(registry)
    }

    fun recordCoreWriteDuration(
        operation: String,
        durationNanos: Long,
    ) {
        if (durationNanos < 0L) return
        latencyTimerBuilder(
            MiruMetricsService.METRIC_CORE_WRITE_DURATION_SECONDS,
            "Core database write transaction duration in seconds by bounded operation",
        ).tag(MiruMetricsService.TAG_OPERATION, MiruMetricsService.normalizeCoreWriteOperation(operation))
            .register(registry)
            .record(durationNanos, TimeUnit.NANOSECONDS)
    }

    fun recordDbWriteWaitDuration(
        priority: String,
        durationNanos: Long,
    ) {
        if (durationNanos < 0L) return
        latencyTimerBuilder(
            MiruMetricsService.METRIC_DB_WRITE_WAIT_DURATION_SECONDS,
            "Time spent waiting to acquire the database write gate in seconds",
        ).tag(MiruMetricsService.TAG_PRIORITY, MiruMetricsService.normalizeWritePriority(priority))
            .register(registry)
            .record(durationNanos, TimeUnit.NANOSECONDS)
    }

    fun recordDbBusyRetry() {
        busyRetriesCounter.increment()
    }

    fun recordSessionReconcileDuration(
        trigger: String,
        durationNanos: Long,
    ) {
        if (durationNanos < 0L) return
        latencyTimerBuilder(
            MiruMetricsService.METRIC_SESSION_RECONCILE_DURATION_SECONDS,
            "Active session reconciliation cycle duration in seconds by trigger",
        ).tag(MiruMetricsService.TAG_TRIGGER, MiruMetricsService.normalizeReconcileTrigger(trigger))
            .register(registry)
            .record(durationNanos, TimeUnit.NANOSECONDS)
    }

    fun setRollupDriftPending(pending: Boolean) {
        rollupDriftPending.set(if (pending) 1 else 0)
    }

    fun recordRollupMaintenanceDuration(
        durationNanos: Long,
        rebuilt: Boolean,
    ) {
        if (durationNanos < 0L) return
        latencyTimerBuilder(
            MiruMetricsService.METRIC_ROLLUP_MAINTENANCE_DURATION_SECONDS,
            "Duration of playback stats rollup reconciliation/maintenance runs in seconds",
        ).tag(MiruMetricsService.TAG_REBUILT, rebuilt.toString())
            .register(registry)
            .record(durationNanos, TimeUnit.NANOSECONDS)
    }
}
