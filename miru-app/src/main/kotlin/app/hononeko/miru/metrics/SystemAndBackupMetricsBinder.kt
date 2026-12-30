package app.hononeko.miru.metrics

import app.hononeko.miru.notification.NotificationRoutingOutcome
import app.hononeko.miru.notification.NotificationTopic
import app.hononeko.miru.webhook.inbound.InboundTriggerOutcome
import app.hononeko.miru.webhook.inbound.InboundWebhookRequestOutcome
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val BACKUP_STATUS_SUCCESS = "success"
private const val BACKUP_STATUS_FAILURE = "failure"

/**
 * Domain meter binder for local database backup lifecycle metrics (runs, durations, last success,
 * stored inventory, retention pruning) and S3 off-site backup upload/pruning telemetry.
 */
class SystemAndBackupMetricsBinder(
    private val registry: PrometheusMeterRegistry,
) {
    private val backupLastSuccessTimestampSeconds = AtomicLong(0L)
    private val backupLastSizeBytes = AtomicLong(0L)
    private val backupStoredCount = AtomicInteger(0)
    private val backupStoredBytes = AtomicLong(0L)

    private val backupPrunedCounter: Counter =
        Counter
            .builder(MiruMetricNames.METRIC_BACKUP_PRUNED_TOTAL)
            .description("Total expired scheduled database backups deleted by retention pruning")
            .register(registry)

    private val backupS3PrunedCounter: Counter =
        Counter
            .builder(MiruMetricNames.METRIC_BACKUP_S3_PRUNED_TOTAL)
            .description("Total expired scheduled database backups deleted from S3 by retention pruning")
            .register(registry)

    init {
        Gauge
            .builder(MiruMetricNames.METRIC_BACKUP_LAST_SUCCESS_TIMESTAMP_SECONDS) {
                backupLastSuccessTimestampSeconds.get().toDouble()
            }.description("Unix epoch timestamp in seconds of the most recent successful database backup")
            .register(registry)
        Gauge
            .builder(MiruMetricNames.METRIC_BACKUP_LAST_SIZE_BYTES) { backupLastSizeBytes.get().toDouble() }
            .description("Compressed size in bytes of the most recent successful database backup")
            .register(registry)
        Gauge
            .builder(MiruMetricNames.METRIC_BACKUP_STORED_COUNT) { backupStoredCount.get().toDouble() }
            .description("Number of database backup archives currently stored on disk")
            .register(registry)
        Gauge
            .builder(MiruMetricNames.METRIC_BACKUP_STORED_BYTES) { backupStoredBytes.get().toDouble() }
            .description("Total compressed size in bytes of database backups currently stored on disk")
            .register(registry)
    }

    fun recordBackupRun(
        trigger: String,
        success: Boolean,
        durationNanos: Long,
        compressedSizeBytes: Long? = null,
        completedAtEpochSeconds: Long? = null,
    ) {
        val normalizedTrigger = MetricTagNormalizer.normalizeBackupTrigger(trigger)
        val status = if (success) BACKUP_STATUS_SUCCESS else BACKUP_STATUS_FAILURE
        Counter
            .builder(MiruMetricNames.METRIC_BACKUPS_TOTAL)
            .description("Total database backup attempts by trigger and outcome status")
            .tags(MiruMetricNames.TAG_TRIGGER, normalizedTrigger, MiruMetricNames.TAG_STATUS, status)
            .register(registry)
            .increment()
        if (durationNanos >= 0L) {
            latencyTimerBuilder(
                MiruMetricNames.METRIC_BACKUP_DURATION_SECONDS,
                "Database backup execution duration in seconds by trigger",
            ).tag(MiruMetricNames.TAG_TRIGGER, normalizedTrigger)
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
        val normalizedTrigger = MetricTagNormalizer.normalizeBackupTrigger(trigger)
        val status = if (success) BACKUP_STATUS_SUCCESS else BACKUP_STATUS_FAILURE
        Counter
            .builder(MiruMetricNames.METRIC_BACKUP_S3_UPLOADS_TOTAL)
            .description("Total S3 off-site database backup upload attempts by trigger and outcome status")
            .tags(MiruMetricNames.TAG_TRIGGER, normalizedTrigger, MiruMetricNames.TAG_STATUS, status)
            .register(registry)
            .increment()
        if (durationNanos >= 0L) {
            latencyTimerBuilder(
                MiruMetricNames.METRIC_BACKUP_S3_UPLOAD_DURATION_SECONDS,
                "S3 off-site database backup upload duration in seconds by trigger",
            ).tag(MiruMetricNames.TAG_TRIGGER, normalizedTrigger)
                .register(registry)
                .record(durationNanos, TimeUnit.NANOSECONDS)
        }
    }

    fun recordBackupS3Pruned(count: Int) {
        if (count > 0) {
            backupS3PrunedCounter.increment(count.toDouble())
        }
    }

    fun recordNotificationRouted(
        topic: NotificationTopic,
        outcome: NotificationRoutingOutcome,
    ) {
        Counter
            .builder(MiruMetricNames.METRIC_USER_NOTIFICATIONS_ROUTED_TOTAL)
            .description("Total interactive user notifications routed by semantic topic and outcome")
            .tags(
                MiruMetricNames.TAG_TOPIC,
                topic.wireValue,
                MiruMetricNames.TAG_OUTCOME,
                outcome.wireValue,
            ).register(registry)
            .increment()
    }

    fun recordInboundWebhookRequest(
        classifier: String,
        outcome: InboundWebhookRequestOutcome,
    ) {
        val normalizedClassifier = MetricTagNormalizer.normalizeInboundClassifier(classifier)
        Counter
            .builder(MiruMetricNames.METRIC_INBOUND_WEBHOOK_REQUESTS_TOTAL)
            .description("Total inbound webhook ingress requests by classifier and outcome")
            .tags(
                MiruMetricNames.TAG_CLASSIFIER,
                normalizedClassifier,
                MiruMetricNames.TAG_OUTCOME,
                outcome.wireValue,
            ).register(registry)
            .increment()
    }

    fun recordInboundTriggerOutcome(
        topic: InboundWebhookTopic,
        outcome: InboundTriggerOutcome,
    ) {
        Counter
            .builder(MiruMetricNames.METRIC_INBOUND_TRIGGER_EXECUTIONS_TOTAL)
            .description("Total inbound webhook trigger executions and coalescing outcomes by topic")
            .tags(
                MiruMetricNames.TAG_TOPIC,
                topic.wireValue,
                MiruMetricNames.TAG_OUTCOME,
                outcome.wireValue,
            ).register(registry)
            .increment()
    }

    fun recordInboundTriggerDuration(
        topic: InboundWebhookTopic,
        durationNanos: Long,
    ) {
        if (durationNanos < 0L) return
        latencyTimerBuilder(
            MiruMetricNames.METRIC_INBOUND_TRIGGER_DURATION_SECONDS,
            "Inbound webhook trigger handler execution duration in seconds by topic",
        ).tag(MiruMetricNames.TAG_TOPIC, topic.wireValue)
            .register(registry)
            .record(durationNanos, TimeUnit.NANOSECONDS)
    }
}
