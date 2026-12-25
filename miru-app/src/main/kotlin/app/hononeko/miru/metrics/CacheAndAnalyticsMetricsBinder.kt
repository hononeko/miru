package app.hononeko.miru.metrics

import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.StatsCacheEvictionReason
import app.hononeko.miru.analytics.cache.StatsCacheInvalidationScope
import app.hononeko.miru.artwork.ArtworkCacheLookupResult
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.artwork.ArtworkCacheTierStats
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscodeFailureReason
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Domain meter binder for stats cache hit/miss/SWR/eviction/invalidation/footprint metrics,
 * artwork cache tier metrics, and analytics read query duration timers.
 */
class CacheAndAnalyticsMetricsBinder(
    private val registry: PrometheusMeterRegistry,
) {
    private val statsCacheGaugesRegistered = AtomicBoolean(false)

    fun registerArtworkCacheGauges(provider: (ArtworkCacheTier) -> ArtworkCacheTierStats) {
        ArtworkCacheTier.entries.forEach { tier ->
            Gauge
                .builder(MiruMetricsService.METRIC_ARTWORK_CACHE_BYTES) { provider(tier).bytes.toDouble() }
                .description("Current stored size in bytes for each artwork cache tier")
                .tag(MiruMetricsService.TAG_TIER, tier.label)
                .register(registry)
            Gauge
                .builder(MiruMetricsService.METRIC_ARTWORK_CACHE_ENTRIES) { provider(tier).entries.toDouble() }
                .description("Current stored entry count for each artwork cache tier")
                .tag(MiruMetricsService.TAG_TIER, tier.label)
                .register(registry)
        }
    }

    /** Registers live stats cache bytes/entries gauges once (safe to call from runtime wiring). */
    fun registerStatsCacheGauges(
        bytesProvider: () -> Long,
        entriesProvider: () -> Int,
    ) {
        if (!statsCacheGaugesRegistered.compareAndSet(false, true)) return
        Gauge
            .builder(MiruMetricsService.METRIC_STATS_CACHE_BYTES) { bytesProvider().toDouble() }
            .description("Current retained byte size of cached pre-serialized stats payloads")
            .register(registry)
        Gauge
            .builder(MiruMetricsService.METRIC_STATS_CACHE_ENTRIES) { entriesProvider().toDouble() }
            .description("Current number of entries stored in StatsResultCache")
            .register(registry)
    }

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

    fun recordArtworkTranscode(
        format: ImageOutputFormat,
        outcome: String,
        durationNanos: Long,
        failureReason: ImageTranscodeFailureReason? = null,
    ) {
        Counter
            .builder(MiruMetricsService.METRIC_ARTWORK_TRANSCODES_TOTAL)
            .description("Total local native artwork transcode attempts by output format and outcome")
            .tags(MiruMetricsService.TAG_FORMAT, format.cacheKeyToken, MiruMetricsService.TAG_OUTCOME, outcome)
            .register(registry)
            .increment()
        if (failureReason != null) {
            Counter
                .builder(MiruMetricsService.METRIC_ARTWORK_TRANSCODE_FAILURES_TOTAL)
                .description("Total local native artwork transcode failures by output format and bounded reason")
                .tags(MiruMetricsService.TAG_FORMAT, format.cacheKeyToken, MiruMetricsService.TAG_REASON, failureReason.label)
                .register(registry)
                .increment()
        }
        if (durationNanos >= 0L) {
            latencyTimerBuilder(
                MiruMetricsService.METRIC_ARTWORK_TRANSCODE_DURATION_SECONDS,
                "Local native artwork transcode duration in seconds by output format and outcome",
            ).tags(MiruMetricsService.TAG_FORMAT, format.cacheKeyToken, MiruMetricsService.TAG_OUTCOME, outcome)
                .register(registry)
                .record(durationNanos, TimeUnit.NANOSECONDS)
        }
    }
}
