package app.hononeko.miru.webhook.engine

import app.hononeko.miru.webhook.WebhookEventFilter

private const val WATERMARK_KBPS_PER_MBPS = 1_000

data class ConcurrentAlertWatermark(
    val alertedCount: Int,
    val threshold: Int,
)

data class BandwidthAlertWatermark(
    val thresholdMbps: Int,
    val wanOnly: Boolean,
)

/**
 * Tracks per-(target, entity) high-water marks for stateful threshold webhook alerts
 * (`stream.concurrent_limit` and `bandwidth.threshold`) so elevated states alert once, escalate
 * on higher concurrent stream counts, tolerate single missed polls, and re-arm cleanly once usage
 * drops back to or below threshold.
 *
 * Callers must synchronize access (e.g., under [WebhookRail]'s evaluation mutex).
 */
class WebhookWatermarkTracker {
    private val concurrentWatermarks = linkedMapOf<Pair<String, String>, ConcurrentAlertWatermark>()
    private val bandwidthWatermarks = linkedMapOf<Pair<String, String>, BandwidthAlertWatermark>()

    /**
     * Evaluates whether a concurrent-stream alert should be allowed for `(targetId, userId)` under
     * [filter]. When [activeStreamCount] no longer exceeds the threshold, the watermark is only
     * cleared if [trackedStreamCount] is also at or below threshold (preventing duplicate alerts
     * across transient missed-poll hiccups).
     */
    fun shouldAlertConcurrentLimit(
        targetId: String,
        userId: String,
        filter: WebhookEventFilter.ConcurrentStream,
        activeStreamCount: Int,
        trackedStreamCount: Int,
    ): Boolean {
        val pairKey = targetId to userId
        if (!filter.exceeds(activeStreamCount)) {
            if (trackedStreamCount <= filter.threshold) {
                concurrentWatermarks.remove(pairKey)
            }
            return false
        }
        val previous = concurrentWatermarks[pairKey]
        return previous == null || activeStreamCount > previous.alertedCount
    }

    fun recordConcurrentLimitAlert(
        targetId: String,
        userId: String,
        activeStreamCount: Int,
        filter: WebhookEventFilter.ConcurrentStream,
    ) {
        concurrentWatermarks[targetId to userId] =
            ConcurrentAlertWatermark(
                alertedCount = activeStreamCount,
                threshold = filter.threshold,
            )
    }

    fun syncConcurrentStreams(
        userId: String,
        streamCount: Int,
        isStop: Boolean,
    ) {
        val iterator = concurrentWatermarks.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key.second != userId) continue
            val shouldClear =
                if (isStop) {
                    streamCount == 0 || streamCount < entry.value.alertedCount
                } else {
                    streamCount <= entry.value.threshold
                }
            if (shouldClear) {
                iterator.remove()
            }
        }
    }

    /**
     * Evaluates whether a bandwidth threshold alert should be allowed for `(targetId, serverId)`.
     * Clears any armed watermark immediately when bandwidth drops to or below threshold.
     */
    fun shouldAlertBandwidth(
        targetId: String,
        serverId: String,
        filter: WebhookEventFilter.Bandwidth,
        wanBandwidthKbps: Int,
        totalBandwidthKbps: Int,
    ): Boolean {
        val pairKey = targetId to serverId
        if (!filter.exceeds(wanBandwidthKbps, totalBandwidthKbps)) {
            bandwidthWatermarks.remove(pairKey)
            return false
        }
        return pairKey !in bandwidthWatermarks
    }

    fun recordBandwidthAlert(
        targetId: String,
        serverId: String,
        filter: WebhookEventFilter.Bandwidth,
    ) {
        bandwidthWatermarks[targetId to serverId] =
            BandwidthAlertWatermark(
                thresholdMbps = filter.thresholdMbps,
                wanOnly = filter.wanOnly,
            )
    }

    fun syncBandwidth(
        serverId: String,
        wanBandwidthKbps: Int,
        totalBandwidthKbps: Int,
    ) {
        val iterator = bandwidthWatermarks.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key.second != serverId) continue
            val effectiveKbps = if (entry.value.wanOnly) wanBandwidthKbps else totalBandwidthKbps
            if (effectiveKbps <= entry.value.thresholdMbps * WATERMARK_KBPS_PER_MBPS) {
                iterator.remove()
            }
        }
    }

    fun concurrentWatermark(
        targetId: String,
        userId: String,
    ): ConcurrentAlertWatermark? = concurrentWatermarks[targetId to userId]

    fun bandwidthWatermark(
        targetId: String,
        serverId: String,
    ): BandwidthAlertWatermark? = bandwidthWatermarks[targetId to serverId]
}
