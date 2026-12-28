package app.hononeko.miru.analytics.cache

import app.hononeko.miru.domain.logging.kv
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicReference

private const val ANALYTICS_NANOS_PER_MILLI = 1_000_000L

/**
 * Decoupled telemetry observer for analytics read queries implemented by
 * [app.hononeko.miru.metrics.MiruMetricsService].
 */
fun interface AnalyticsQueryTelemetryListener {
    fun onAnalyticsQuery(
        endpoint: String,
        range: String,
        durationNanos: Long,
    )
}

/**
 * Measures analytics read latency across bounded `(endpoint, range)` labels and emits structured
 * JSON `WARN` slow-query logs via [kv] whenever an analytics read exceeds [slowQueryThresholdMs]
 * (without logging SQL literals, user IDs, search filters, or titles).
 */
class AnalyticsQueryTelemetry(
    val slowQueryThresholdMs: Long = DEFAULT_SLOW_QUERY_THRESHOLD_MS,
    private val slowQueryLogger: Logger = LoggerFactory.getLogger("app.hononeko.miru.analytics.SlowQuery"),
    listener: AnalyticsQueryTelemetryListener? = null,
) {
    private val listenerRef = AtomicReference<AnalyticsQueryTelemetryListener?>(listener)

    fun attachListener(listener: AnalyticsQueryTelemetryListener?) {
        listenerRef.set(listener)
    }

    suspend fun <T> measure(
        endpoint: String,
        range: String?,
        block: suspend () -> T,
    ): T {
        val startNanos = System.nanoTime()
        return try {
            block()
        } finally {
            record(
                endpoint = endpoint,
                range = range,
                durationNanos = (System.nanoTime() - startNanos).coerceAtLeast(0L),
            )
        }
    }

    fun record(
        endpoint: String,
        range: String?,
        durationNanos: Long,
    ) {
        val safeNanos = durationNanos.coerceAtLeast(0L)
        val normalizedEndpoint = normalizeEndpoint(endpoint)
        val normalizedRange = normalizeRange(normalizedEndpoint, range)
        listenerRef.get()?.onAnalyticsQuery(normalizedEndpoint, normalizedRange, safeNanos)
        val durationMs = safeNanos / ANALYTICS_NANOS_PER_MILLI
        if (slowQueryThresholdMs > 0L && durationMs >= slowQueryThresholdMs) {
            slowQueryLogger.warn(
                "Slow analytics query {} {} {} {} {}",
                kv("db_kind", "analytics_read"),
                kv("analytics_endpoint", normalizedEndpoint),
                kv("analytics_range", normalizedRange),
                kv("duration_ms", durationMs),
                kv("threshold_ms", slowQueryThresholdMs),
            )
        }
    }

    companion object {
        const val DEFAULT_SLOW_QUERY_THRESHOLD_MS = 500L

        /** All canonical [StatsCacheEndpoint] singletons, kept exhaustive by [canonicalStatsCacheEndpointLabel]. */
        val ALL_STATS_CACHE_ENDPOINTS: List<StatsCacheEndpoint<*>> =
            listOf(
                StatsCacheEndpoint.Overview,
                StatsCacheEndpoint.OverviewDailyMedia,
                StatsCacheEndpoint.User,
                StatsCacheEndpoint.UserDailyMedia,
                StatsCacheEndpoint.Heatmap,
                StatsCacheEndpoint.Clients,
                StatsCacheEndpoint.TranscodeCauses,
                StatsCacheEndpoint.Top,
                StatsCacheEndpoint.Wrapped,
                StatsCacheEndpoint.LibraryStorageRoi,
                StatsCacheEndpoint.SectionStorageRoi,
                StatsCacheEndpoint.BundleStorageRoi,
                StatsCacheEndpoint.RequestFunnel,
                StatsCacheEndpoint.RequestFunnelRequesters,
                StatsCacheEndpoint.PersonalRequestFunnel,
            )

        /** Exhaustive compile-time guard ensuring any new [StatsCacheEndpoint] subclass is added to telemetry allowlists. */
        fun canonicalStatsCacheEndpointLabel(endpoint: StatsCacheEndpoint<*>): String =
            when (endpoint) {
                StatsCacheEndpoint.Overview,
                StatsCacheEndpoint.OverviewDailyMedia,
                StatsCacheEndpoint.User,
                StatsCacheEndpoint.UserDailyMedia,
                StatsCacheEndpoint.Heatmap,
                StatsCacheEndpoint.Clients,
                StatsCacheEndpoint.TranscodeCauses,
                StatsCacheEndpoint.Top,
                StatsCacheEndpoint.Wrapped,
                StatsCacheEndpoint.LibraryStorageRoi,
                StatsCacheEndpoint.SectionStorageRoi,
                StatsCacheEndpoint.BundleStorageRoi,
                StatsCacheEndpoint.RequestFunnel,
                StatsCacheEndpoint.RequestFunnelRequesters,
                StatsCacheEndpoint.PersonalRequestFunnel,
                -> endpoint.label
            }

        /** Bounded label allowlist of every canonical [StatsCacheEndpoint] for cache hit/miss/SWR metrics. */
        val ALL_STATS_CACHE_ENDPOINT_LABELS: Set<String> =
            ALL_STATS_CACHE_ENDPOINTS.mapTo(linkedSetOf()) { canonicalStatsCacheEndpointLabel(it) }

        private val VALID_ENDPOINTS: Set<String> =
            ALL_STATS_CACHE_ENDPOINT_LABELS + setOf("highlights", "history", "storage_roi")

        private val VALID_RANGES: Set<String> =
            setOf("0d", "1d", "7d", "30d", "90d", "365d", "all", "custom", "year", "current", "page")

        fun normalizeEndpoint(raw: String?): String {
            val candidate = raw?.trim()?.lowercase().orEmpty()
            return when (candidate) {
                StatsCacheEndpoint.LibraryStorageRoi.label,
                StatsCacheEndpoint.SectionStorageRoi.label,
                StatsCacheEndpoint.BundleStorageRoi.label,
                "storage_roi",
                -> "storage_roi"
                in VALID_ENDPOINTS -> candidate
                else -> "other"
            }
        }

        fun normalizeRange(
            endpoint: String,
            raw: String?,
        ): String {
            if (endpoint == "wrapped") return "year"
            if (endpoint == "highlights") return "current"
            if (endpoint == "history") return "page"
            val candidate = raw?.trim()?.lowercase().orEmpty()
            return if (candidate in VALID_RANGES) candidate else "other"
        }
    }
}
