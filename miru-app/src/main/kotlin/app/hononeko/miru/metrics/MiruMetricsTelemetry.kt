package app.hononeko.miru.metrics

import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetryListener
import app.hononeko.miru.analytics.cache.StatsCacheEvictionReason
import app.hononeko.miru.analytics.cache.StatsCacheInvalidationScope
import app.hononeko.miru.analytics.cache.StatsCacheListener
import app.hononeko.miru.artwork.ArtworkCacheLookupResult
import app.hononeko.miru.artwork.ArtworkCacheMetricsListener
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscodeFailureReason
import app.hononeko.miru.artwork.ImageTranscodeMetricsListener
import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.persistence.port.DatabaseTelemetryListener
import io.micrometer.core.instrument.Timer
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.time.Duration

private val METRIC_LATENCY_SLOS: Array<Duration> =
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

@Suppress("SpreadOperator")
internal fun latencyTimerBuilder(
    name: String,
    description: String,
): Timer.Builder =
    Timer
        .builder(name)
        .description(description)
        .serviceLevelObjectives(*METRIC_LATENCY_SLOS)

/**
 * Owns the [PrometheusMeterRegistry] and coordinates synchronous domain meter binders
 * ([CacheAndAnalyticsMetricsBinder], [DatabaseAndJobMetricsBinder], [SystemAndBackupMetricsBinder])
 * so subsystems receive their telemetry listeners at construction time without post-construction wiring.
 */
class MiruMetricsTelemetry(
    val registry: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT),
) {
    val cacheAndAnalyticsBinder = CacheAndAnalyticsMetricsBinder(registry)
    val databaseAndJobBinder = DatabaseAndJobMetricsBinder(registry)
    val systemAndBackupBinder = SystemAndBackupMetricsBinder(registry)

    fun databaseTelemetryListener(): DatabaseTelemetryListener = MiruDatabaseTelemetryListener(this)

    fun statsCacheListener(): StatsCacheListener = MiruStatsCacheListener(this)

    fun analyticsQueryTelemetryListener(): AnalyticsQueryTelemetryListener =
        AnalyticsQueryTelemetryListener { endpoint, range, durationNanos ->
            recordAnalyticsQueryDuration(endpoint, range, durationNanos)
        }

    fun artworkCacheMetricsListener(): ArtworkCacheMetricsListener =
        ArtworkCacheMetricsListener(::recordArtworkCacheLookup)

    fun imageTranscodeMetricsListener(): ImageTranscodeMetricsListener =
        object : ImageTranscodeMetricsListener {
            override fun onSuccess(
                format: ImageOutputFormat,
                durationNanos: Long,
            ) {
                recordArtworkTranscodeSuccess(format, durationNanos)
            }

            override fun onFailure(
                format: ImageOutputFormat,
                reason: ImageTranscodeFailureReason,
                durationNanos: Long,
            ) {
                recordArtworkTranscodeFailure(format, reason, durationNanos)
            }
        }

    fun backupMetricsListener(): BackupMetricsListener = MiruBackupMetricsListener(this)

    fun recordStatsCacheLookup(
        endpoint: String,
        hit: Boolean,
    ) = cacheAndAnalyticsBinder.recordStatsCacheLookup(endpoint, hit)

    fun recordStatsCacheStaleHit(endpoint: String) = cacheAndAnalyticsBinder.recordStatsCacheStaleHit(endpoint)

    fun recordStatsCacheEviction(reason: StatsCacheEvictionReason) = cacheAndAnalyticsBinder.recordStatsCacheEviction(reason)

    fun recordStatsCacheInvalidation(scope: StatsCacheInvalidationScope) = cacheAndAnalyticsBinder.recordStatsCacheInvalidation(scope)

    fun recordCoreWriteDuration(
        operation: String,
        durationNanos: Long,
    ) = databaseAndJobBinder.recordCoreWriteDuration(operation, durationNanos)

    fun recordDbWriteWaitDuration(
        priority: String,
        durationNanos: Long,
    ) = databaseAndJobBinder.recordDbWriteWaitDuration(priority, durationNanos)

    fun recordDbBusyRetry() = databaseAndJobBinder.recordDbBusyRetry()

    fun recordSessionReconcileDuration(
        trigger: String,
        durationNanos: Long,
    ) = databaseAndJobBinder.recordSessionReconcileDuration(trigger, durationNanos)

    fun recordAnalyticsQueryDuration(
        endpoint: String,
        range: String?,
        durationNanos: Long,
    ) = cacheAndAnalyticsBinder.recordAnalyticsQueryDuration(endpoint, range, durationNanos)

    fun recordBackupRun(
        trigger: String,
        success: Boolean,
        durationNanos: Long,
        compressedSizeBytes: Long? = null,
        completedAtEpochSeconds: Long? = null,
    ) = systemAndBackupBinder.recordBackupRun(trigger, success, durationNanos, compressedSizeBytes, completedAtEpochSeconds)

    fun updateBackupStoredInventory(
        storedCount: Int,
        storedBytes: Long,
    ) = systemAndBackupBinder.updateBackupStoredInventory(storedCount, storedBytes)

    fun recordBackupsPruned(count: Int) = systemAndBackupBinder.recordBackupsPruned(count)

    fun recordBackupS3Upload(
        trigger: String,
        success: Boolean,
        durationNanos: Long,
    ) = systemAndBackupBinder.recordBackupS3Upload(trigger, success, durationNanos)

    fun recordBackupS3Pruned(count: Int) = systemAndBackupBinder.recordBackupS3Pruned(count)

    fun setRollupDriftPending(pending: Boolean) = databaseAndJobBinder.setRollupDriftPending(pending)

    fun recordRollupMaintenanceDuration(
        durationNanos: Long,
        rebuilt: Boolean,
    ) = databaseAndJobBinder.recordRollupMaintenanceDuration(durationNanos, rebuilt)

    fun recordArtworkCacheLookup(
        tier: ArtworkCacheTier,
        result: ArtworkCacheLookupResult,
    ) = cacheAndAnalyticsBinder.recordArtworkCacheLookup(tier, result)

    fun recordArtworkTranscodeSuccess(
        format: ImageOutputFormat,
        durationNanos: Long,
    ) = cacheAndAnalyticsBinder.recordArtworkTranscode(
        format = format,
        outcome = OUTCOME_SUCCESS,
        durationNanos = durationNanos,
    )

    fun recordArtworkTranscodeFailure(
        format: ImageOutputFormat,
        reason: ImageTranscodeFailureReason,
        durationNanos: Long,
    ) = cacheAndAnalyticsBinder.recordArtworkTranscode(
        format = format,
        outcome = OUTCOME_FAILURE,
        durationNanos = durationNanos,
        failureReason = reason,
    )

    private companion object {
        const val OUTCOME_SUCCESS = "success"
        const val OUTCOME_FAILURE = "failure"
    }
}
