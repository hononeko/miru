package app.hononeko.miru.metrics

import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetryListener
import app.hononeko.miru.analytics.cache.StatsCacheListener
import app.hononeko.miru.artwork.ArtworkCacheMetricsListener
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscodeFailureReason
import app.hononeko.miru.artwork.ImageTranscodeMetricsListener
import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.notification.NotificationRoutingMetricsListener
import app.hononeko.miru.persistence.port.DatabaseTelemetryListener
import app.hononeko.miru.webhook.inbound.InboundTriggerOutcome
import app.hononeko.miru.webhook.inbound.InboundWebhookMetricsListener
import app.hononeko.miru.webhook.inbound.InboundWebhookRequestOutcome
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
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

    fun databaseTelemetryListener(): DatabaseTelemetryListener = MiruDatabaseTelemetryListener(databaseAndJobBinder)

    fun statsCacheListener(): StatsCacheListener = MiruStatsCacheListener(cacheAndAnalyticsBinder)

    fun analyticsQueryTelemetryListener(): AnalyticsQueryTelemetryListener =
        AnalyticsQueryTelemetryListener(cacheAndAnalyticsBinder::recordAnalyticsQueryDuration)

    fun artworkCacheMetricsListener(): ArtworkCacheMetricsListener =
        ArtworkCacheMetricsListener(cacheAndAnalyticsBinder::recordArtworkCacheLookup)

    fun imageTranscodeMetricsListener(): ImageTranscodeMetricsListener =
        object : ImageTranscodeMetricsListener {
            override fun onSuccess(
                format: ImageOutputFormat,
                durationNanos: Long,
            ) {
                cacheAndAnalyticsBinder.recordArtworkTranscodeSuccess(format, durationNanos)
            }

            override fun onFailure(
                format: ImageOutputFormat,
                reason: ImageTranscodeFailureReason,
                durationNanos: Long,
            ) {
                cacheAndAnalyticsBinder.recordArtworkTranscodeFailure(format, reason, durationNanos)
            }
        }

    fun backupMetricsListener(): BackupMetricsListener = MiruBackupMetricsListener(systemAndBackupBinder)

    fun notificationRoutingMetricsListener(): NotificationRoutingMetricsListener =
        NotificationRoutingMetricsListener(systemAndBackupBinder::recordNotificationRouted)

    fun inboundWebhookMetricsListener(): InboundWebhookMetricsListener =
        object : InboundWebhookMetricsListener {
            override fun onRequest(
                classifier: String,
                outcome: InboundWebhookRequestOutcome,
            ) {
                systemAndBackupBinder.recordInboundWebhookRequest(classifier, outcome)
            }

            override fun onTriggerOutcome(
                topic: InboundWebhookTopic,
                outcome: InboundTriggerOutcome,
            ) {
                systemAndBackupBinder.recordInboundTriggerOutcome(topic, outcome)
            }

            override fun onTriggerExecutionDuration(
                topic: InboundWebhookTopic,
                durationNanos: Long,
            ) {
                systemAndBackupBinder.recordInboundTriggerDuration(topic, durationNanos)
            }
        }
}
