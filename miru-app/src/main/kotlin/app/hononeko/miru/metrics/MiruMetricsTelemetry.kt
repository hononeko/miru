package app.hononeko.miru.metrics

import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetryListener
import app.hononeko.miru.analytics.cache.StatsCacheEvictionReason
import app.hononeko.miru.analytics.cache.StatsCacheInvalidationScope
import app.hononeko.miru.analytics.cache.StatsCacheListener
import app.hononeko.miru.artwork.ArtworkCacheLookupResult
import app.hononeko.miru.artwork.ArtworkCacheMetricsListener
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.persistence.port.DatabaseTelemetryListener
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.Timer
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns the [PrometheusMeterRegistry] and all synchronous metric counters, latency timers,
 * backup/rollup gauges, and domain telemetry listeners so subsystems receive their listeners
 * at construction time without post-construction setter wiring.
 */
class MiruMetricsTelemetry(
    val registry: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT),
) {
    private val rollupDriftPending = AtomicInteger(0)
    private val backupLastSuccessTimestampSeconds = AtomicLong(0L)
    private val backupLastSizeBytes = AtomicLong(0L)
    private val backupStoredCount = AtomicInteger(0)
    private val backupStoredBytes = AtomicLong(0L)

    private val busyRetriesCounter: Counter =
        Counter
            .builder(MiruMetricsService.METRIC_DB_BUSY_RETRIES_TOTAL)
            .description("Total SQLite busy/lock retry attempts on write transactions")
            .register(registry)

    private val backupPrunedCounter: Counter =
        Counter
            .builder(MiruMetricsService.METRIC_BACKUP_PRUNED_TOTAL)
            .description("Total expired scheduled database backups deleted by retention pruning")
            .register(registry)

    private val backupS3PrunedCounter: Counter =
        Counter
            .builder(MiruMetricsService.METRIC_BACKUP_S3_PRUNED_TOTAL)
            .description("Total expired scheduled database backups deleted from S3 by retention pruning")
            .register(registry)

    init {
        Gauge
            .builder(MiruMetricsService.METRIC_ROLLUP_DRIFT_PENDING) { rollupDriftPending.get().toDouble() }
            .description("Whether playback stats rollup reconciliation drift is pending (1=pending, 0=in sync)")
            .register(registry)
        Gauge
            .builder(MiruMetricsService.METRIC_BACKUP_LAST_SUCCESS_TIMESTAMP_SECONDS) {
                backupLastSuccessTimestampSeconds.get().toDouble()
            }.description("Unix epoch timestamp in seconds of the most recent successful database backup")
            .register(registry)
        Gauge
            .builder(MiruMetricsService.METRIC_BACKUP_LAST_SIZE_BYTES) { backupLastSizeBytes.get().toDouble() }
            .description("Compressed size in bytes of the most recent successful database backup")
            .register(registry)
        Gauge
            .builder(MiruMetricsService.METRIC_BACKUP_STORED_COUNT) { backupStoredCount.get().toDouble() }
            .description("Number of database backup archives currently stored on disk")
            .register(registry)
        Gauge
            .builder(MiruMetricsService.METRIC_BACKUP_STORED_BYTES) { backupStoredBytes.get().toDouble() }
            .description("Total compressed size in bytes of database backups currently stored on disk")
            .register(registry)
    }

    fun databaseTelemetryListener(): DatabaseTelemetryListener = MiruDatabaseTelemetryListener(this)

    fun statsCacheListener(): StatsCacheListener = MiruStatsCacheListener(this)

    fun analyticsQueryTelemetryListener(): AnalyticsQueryTelemetryListener =
        AnalyticsQueryTelemetryListener { endpoint, range, durationNanos ->
            recordAnalyticsQueryDuration(endpoint, range, durationNanos)
        }

    fun artworkCacheMetricsListener(): ArtworkCacheMetricsListener =
        ArtworkCacheMetricsListener(::recordArtworkCacheLookup)

    fun backupMetricsListener(): BackupMetricsListener = MiruBackupMetricsListener(this)

    fun recordStatsCacheLookup(
        endpoint: String,
        hit: Boolean,
    ) {
        val builder =
            if (hit) {
                Counter
                    .builder(MiruMetricsService.METRIC_STATS_CACHE_HITS_TOTAL)
                    .description(
                        "Stats requests served without scanning playback history, including ones that joined a running scan",
                    )
            } else {
                Counter
                    .builder(MiruMetricsService.METRIC_STATS_CACHE_MISSES_TOTAL)
                    .description("Stats requests that scanned playback history because no cached result was available")
            }
        builder
            .tag(MiruMetricsService.TAG_ENDPOINT, MiruMetricsService.normalizeStatsEndpoint(endpoint))
            .register(registry)
            .increment()
    }

    fun recordStatsCacheStaleHit(endpoint: String) {
        Counter
            .builder(MiruMetricsService.METRIC_STATS_CACHE_STALE_HITS_TOTAL)
            .description("Coarse stats requests served stale within SWR grace while triggering background refresh")
            .tag(MiruMetricsService.TAG_ENDPOINT, MiruMetricsService.normalizeStatsEndpoint(endpoint))
            .register(registry)
            .increment()
    }

    fun recordStatsCacheEviction(reason: StatsCacheEvictionReason) {
        Counter
            .builder(MiruMetricsService.METRIC_STATS_CACHE_EVICTIONS_TOTAL)
            .description("Total StatsResultCache evictions by reason (capacity, expired)")
            .tag(MiruMetricsService.TAG_REASON, reason.label)
            .register(registry)
            .increment()
    }

    fun recordStatsCacheInvalidation(scope: StatsCacheInvalidationScope) {
        Counter
            .builder(MiruMetricsService.METRIC_STATS_CACHE_INVALIDATIONS_TOTAL)
            .description("Total StatsResultCache invalidations by scope (all, playback, library, user)")
            .tag(MiruMetricsService.TAG_SCOPE, scope.label)
            .register(registry)
            .increment()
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

    fun recordAnalyticsQueryDuration(
        endpoint: String,
        range: String?,
        durationNanos: Long,
    ) {
        if (durationNanos < 0L) return
        val normalizedEndpoint = AnalyticsQueryTelemetry.normalizeEndpoint(endpoint)
        val normalizedRange = AnalyticsQueryTelemetry.normalizeRange(normalizedEndpoint, range)
        latencyTimerBuilder(
            MiruMetricsService.METRIC_ANALYTICS_QUERY_DURATION_SECONDS,
            "Analytics read query duration in seconds by endpoint and range",
        ).tags(MiruMetricsService.TAG_ENDPOINT, normalizedEndpoint, MiruMetricsService.TAG_RANGE, normalizedRange)
            .register(registry)
            .record(durationNanos, TimeUnit.NANOSECONDS)
    }

    fun recordBackupRun(
        trigger: String,
        success: Boolean,
        durationNanos: Long,
        compressedSizeBytes: Long? = null,
        completedAtEpochSeconds: Long? = null,
    ) {
        val normalizedTrigger = MiruMetricsService.normalizeBackupTrigger(trigger)
        val status = if (success) BACKUP_STATUS_SUCCESS else BACKUP_STATUS_FAILURE
        Counter
            .builder(MiruMetricsService.METRIC_BACKUPS_TOTAL)
            .description("Total database backup attempts by trigger and outcome status")
            .tags(MiruMetricsService.TAG_TRIGGER, normalizedTrigger, MiruMetricsService.TAG_STATUS, status)
            .register(registry)
            .increment()
        if (durationNanos >= 0L) {
            latencyTimerBuilder(
                MiruMetricsService.METRIC_BACKUP_DURATION_SECONDS,
                "Database backup execution duration in seconds by trigger",
            ).tag(MiruMetricsService.TAG_TRIGGER, normalizedTrigger)
                .register(registry)
                .record(durationNanos, TimeUnit.NANOSECONDS)
        }
        if (success) {
            compressedSizeBytes?.let { backupLastSizeBytes.set(it.coerceAtLeast(0L)) }
            completedAtEpochSeconds?.let { backupLastSuccessTimestampSeconds.set(it.coerceAtLeast(0L)) }
        }
    }

    fun updateBackupStoredInventory(
        storedCount: Int,
        storedBytes: Long,
    ) {
        backupStoredCount.set(storedCount.coerceAtLeast(0))
        backupStoredBytes.set(storedBytes.coerceAtLeast(0L))
    }

    fun recordBackupsPruned(count: Int) {
        if (count > 0) {
            backupPrunedCounter.increment(count.toDouble())
        }
    }

    fun recordBackupS3Upload(
        trigger: String,
        success: Boolean,
        durationNanos: Long,
    ) {
        val normalizedTrigger = MiruMetricsService.normalizeBackupTrigger(trigger)
        val status = if (success) BACKUP_STATUS_SUCCESS else BACKUP_STATUS_FAILURE
        Counter
            .builder(MiruMetricsService.METRIC_BACKUP_S3_UPLOADS_TOTAL)
            .description("Total S3 off-site database backup upload attempts by trigger and outcome status")
            .tags(MiruMetricsService.TAG_TRIGGER, normalizedTrigger, MiruMetricsService.TAG_STATUS, status)
            .register(registry)
            .increment()
        if (durationNanos >= 0L) {
            latencyTimerBuilder(
                MiruMetricsService.METRIC_BACKUP_S3_UPLOAD_DURATION_SECONDS,
                "S3 off-site database backup upload duration in seconds by trigger",
            ).tag(MiruMetricsService.TAG_TRIGGER, normalizedTrigger)
                .register(registry)
                .record(durationNanos, TimeUnit.NANOSECONDS)
        }
    }

    fun recordBackupS3Pruned(count: Int) {
        if (count > 0) {
            backupS3PrunedCounter.increment(count.toDouble())
        }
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

    fun recordArtworkCacheLookup(
        tier: ArtworkCacheTier,
        result: ArtworkCacheLookupResult,
    ) {
        Counter
            .builder(MiruMetricsService.METRIC_ARTWORK_CACHE_REQUESTS_TOTAL)
            .description("Artwork cache lookups by tier and outcome (hit, miss, negative_hit, error)")
            .tags(MiruMetricsService.TAG_TIER, tier.label, MiruMetricsService.TAG_RESULT, result.label)
            .register(registry)
            .increment()
    }

    @Suppress("SpreadOperator")
    private fun latencyTimerBuilder(
        name: String,
        description: String,
    ): Timer.Builder =
        Timer
            .builder(name)
            .description(description)
            .serviceLevelObjectives(*LATENCY_SLOS)

    private companion object {
        const val BACKUP_STATUS_SUCCESS = "success"
        const val BACKUP_STATUS_FAILURE = "failure"
        val LATENCY_SLOS: Array<Duration> =
            arrayOf(
                Duration.ofMillis(1),
                Duration.ofMillis(5),
                Duration.ofMillis(10),
                Duration.ofMillis(25),
                Duration.ofMillis(50),
                Duration.ofMillis(100),
                Duration.ofMillis(250),
                Duration.ofMillis(500),
                Duration.ofSeconds(1),
                Duration.ofMillis(2_500),
                Duration.ofSeconds(5),
                Duration.ofSeconds(10),
            )
    }
}
