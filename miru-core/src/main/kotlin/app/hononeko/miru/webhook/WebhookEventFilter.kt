package app.hononeko.miru.webhook

import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookTargetRecord

private const val FILTER_MILLIS_PER_SECOND = 1_000L
private const val FILTER_KBPS_PER_MBPS = 1_000

/**
 * Typed per-event filter configuration derived from a [WebhookTargetRecord]'s threshold and filter
 * columns. Replaces scattered field reads during webhook evaluation while keeping persistence rows
 * and wire DTOs unchanged.
 */
sealed interface WebhookEventFilter {
    val eventType: WebhookEventType

    data class Transcode(
        val only4k: Boolean,
        val softwareOnly: Boolean,
    ) : WebhookEventFilter {
        override val eventType: WebhookEventType = WebhookEventType.TRANSCODE_STARTED

        fun matches(
            is4k: Boolean,
            hwTranscode: Boolean,
        ): Boolean = (!only4k || is4k) && (!softwareOnly || !hwTranscode)
    }

    data class ConcurrentStream(
        val threshold: Int,
    ) : WebhookEventFilter {
        override val eventType: WebhookEventType = WebhookEventType.STREAM_CONCURRENT_LIMIT

        fun exceeds(activeStreamCount: Int): Boolean = activeStreamCount > threshold
    }

    data class BufferingSpike(
        val spikeThreshold: Int,
        val windowSeconds: Int,
    ) : WebhookEventFilter {
        override val eventType: WebhookEventType = WebhookEventType.STREAM_BUFFERING_SPIKE

        fun countWithinWindow(
            timestampsMs: List<Long>,
            nowMs: Long,
        ): Int {
            val cutoff = nowMs - windowSeconds.toLong() * FILTER_MILLIS_PER_SECOND
            return timestampsMs.count { it >= cutoff }
        }

        fun matchesCount(recentCount: Int): Boolean = recentCount >= spikeThreshold
    }

    data class Bandwidth(
        val thresholdMbps: Int,
        val wanOnly: Boolean,
    ) : WebhookEventFilter {
        override val eventType: WebhookEventType = WebhookEventType.BANDWIDTH_THRESHOLD

        val thresholdKbps: Int
            get() = thresholdMbps * FILTER_KBPS_PER_MBPS

        fun effectiveKbps(
            wanBandwidthKbps: Int,
            totalBandwidthKbps: Int,
        ): Int = if (wanOnly) wanBandwidthKbps else totalBandwidthKbps

        fun exceeds(
            wanBandwidthKbps: Int,
            totalBandwidthKbps: Int,
        ): Boolean = effectiveKbps(wanBandwidthKbps, totalBandwidthKbps) > thresholdKbps
    }

    data class StaleMedia(
        val unwatchedDays: Int,
    ) : WebhookEventFilter {
        override val eventType: WebhookEventType = WebhookEventType.LIBRARY_STALE_MEDIA_DETECTED

        fun matches(candidateUnwatchedDays: Int): Boolean = candidateUnwatchedDays == unwatchedDays
    }
}

/** Builds the typed per-event filter map for this [WebhookTargetRecord]. */
fun WebhookTargetRecord.eventFilters(): Map<WebhookEventType, WebhookEventFilter> =
    mapOf(
        WebhookEventType.TRANSCODE_STARTED to
            WebhookEventFilter.Transcode(
                only4k = transcode4kOnly,
                softwareOnly = transcodeSwOnly,
            ),
        WebhookEventType.STREAM_CONCURRENT_LIMIT to
            WebhookEventFilter.ConcurrentStream(
                threshold = concurrentStreamThreshold,
            ),
        WebhookEventType.STREAM_BUFFERING_SPIKE to
            WebhookEventFilter.BufferingSpike(
                spikeThreshold = bufferingSpikeThreshold,
                windowSeconds = bufferingWindowSeconds,
            ),
        WebhookEventType.BANDWIDTH_THRESHOLD to
            WebhookEventFilter.Bandwidth(
                thresholdMbps = bandwidthThresholdMbps,
                wanOnly = bandwidthWanOnly,
            ),
        WebhookEventType.LIBRARY_STALE_MEDIA_DETECTED to
            WebhookEventFilter.StaleMedia(
                unwatchedDays = staleMediaUnwatchedDays,
            ),
    )

/** Resolves the typed [WebhookEventFilter] configured on this target for [eventType], or `null` if none applies. */
fun WebhookTargetRecord.eventFilterOrNull(eventType: WebhookEventType): WebhookEventFilter? =
    when (eventType) {
        WebhookEventType.TRANSCODE_STARTED ->
            WebhookEventFilter.Transcode(
                only4k = transcode4kOnly,
                softwareOnly = transcodeSwOnly,
            )
        WebhookEventType.STREAM_CONCURRENT_LIMIT ->
            WebhookEventFilter.ConcurrentStream(
                threshold = concurrentStreamThreshold,
            )
        WebhookEventType.STREAM_BUFFERING_SPIKE ->
            WebhookEventFilter.BufferingSpike(
                spikeThreshold = bufferingSpikeThreshold,
                windowSeconds = bufferingWindowSeconds,
            )
        WebhookEventType.BANDWIDTH_THRESHOLD ->
            WebhookEventFilter.Bandwidth(
                thresholdMbps = bandwidthThresholdMbps,
                wanOnly = bandwidthWanOnly,
            )
        WebhookEventType.LIBRARY_STALE_MEDIA_DETECTED ->
            WebhookEventFilter.StaleMedia(
                unwatchedDays = staleMediaUnwatchedDays,
            )
        else -> null
    }

/** Looks up the typed [WebhookEventFilter] configured on this target for [eventType]. */
inline fun <reified T : WebhookEventFilter> WebhookTargetRecord.eventFilterFor(
    eventType: WebhookEventType,
): T? = eventFilterOrNull(eventType) as? T
