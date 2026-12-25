package app.hononeko.miru.importer.core

import app.hononeko.miru.persistence.model.calculateCompletionPercent

private const val MILLIS_PER_SECOND = 1_000L
private const val PERCENT_SCALE = 100.0
private const val WIDTH_8K = 6400
private const val HEIGHT_8K = 4000
private const val WIDTH_4K = 3800
private const val HEIGHT_4K = 2000
private const val WIDTH_1440P = 2500
private const val HEIGHT_1440P = 1400
private const val WIDTH_1080P = 1800
private const val HEIGHT_1080P = 1000
private const val WIDTH_720P = 1200
private const val HEIGHT_720P = 700
private const val WIDTH_480P = 700
private const val HEIGHT_480P = 400

/**
 * Shared domain normalization rules for imported playback history across Tautulli, Tracearr, and
 * future importers so stream decisions, HDR tone-mapping, resolution tiers, track offsets, and
 * completion flags remain identical across all import sources.
 */
object ImportPlayNormalizer {
    fun knownCodec(
        raw: String?,
        lowercase: Boolean = false,
    ): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && it != "*" } ?: return null
        return if (lowercase) trimmed.lowercase() else trimmed
    }

    fun normalizeDecisionOrNull(raw: String?): String? {
        val norm = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return when (norm) {
            "direct play", "directplay", "direct_play" -> "direct_play"
            "copy", "direct stream", "directstream", "direct_stream" -> "direct_stream"
            "transcode" -> "transcode"
            else -> norm
        }
    }

    fun resolveStreamDecision(
        primaryDecision: String? = null,
        videoDecision: String? = null,
        audioDecision: String? = null,
        containerDecision: String? = null,
        isTranscodeHint: Boolean? = null,
    ): String {
        val primary = normalizeDecisionOrNull(primaryDecision)
        if (primary != null) return primary
        return when {
            videoDecision == "transcode" || audioDecision == "transcode" -> "transcode"
            videoDecision == "direct_stream" || audioDecision == "direct_stream" || containerDecision == "direct_stream" ->
                "direct_stream"
            isTranscodeHint == true -> "transcode"
            else -> "direct_play"
        }
    }

    fun isVideoTranscode(
        isTrack: Boolean,
        streamDecision: String,
        videoDecision: String?,
        audioDecision: String?,
    ): Boolean =
        !isTrack &&
            (
                videoDecision == "transcode" ||
                    (videoDecision == null && audioDecision != "transcode" && streamDecision == "transcode")
            )

    fun isHdrToneMapped(
        isVideoTranscode: Boolean,
        sourceDynamicRange: String?,
        streamDynamicRange: String?,
    ): Boolean {
        if (!isVideoTranscode) return false
        val src = sourceDynamicRange?.trim()?.lowercase() ?: return false
        val sourceIsHdr =
            src.contains("hdr") ||
                src.contains("dolby") ||
                src == "dv" ||
                src.contains("hlg")
        val dst = streamDynamicRange?.trim()?.lowercase()
        val outputIsSdr = dst == null || dst == "sdr"
        return sourceIsHdr && outputIsSdr
    }

    fun effectiveViewOffsetMs(
        isTrack: Boolean,
        durationMs: Long,
        viewOffsetMs: Long,
        watchedDurationSec: Int,
        hasWatchedFlag: Boolean,
    ): Long {
        val useTrackFallback = isTrack && durationMs > 0L && viewOffsetMs == 0L
        val hasTrackPlaybackSignal = hasWatchedFlag || watchedDurationSec > 0
        return if (useTrackFallback && hasTrackPlaybackSignal) {
            val fromDuration = watchedDurationSec.toLong() * MILLIS_PER_SECOND
            (if (hasWatchedFlag) maxOf(fromDuration, durationMs) else fromDuration).coerceAtMost(durationMs)
        } else {
            viewOffsetMs
        }
    }

    fun completionPercent(
        reportedPercent: Double? = null,
        effectiveViewOffsetMs: Long,
        durationMs: Long,
    ): Double =
        reportedPercent?.coerceIn(0.0, PERCENT_SCALE)
            ?: calculateCompletionPercent(effectiveViewOffsetMs, durationMs)

    fun classifyResolution(
        width: Int?,
        height: Int?,
    ): String? {
        val w = width ?: 0
        val h = height ?: 0
        if (w <= 0 && h <= 0) return null
        return when {
            w >= WIDTH_8K || h >= HEIGHT_8K -> "8k"
            w >= WIDTH_4K || h >= HEIGHT_4K -> "4k"
            w >= WIDTH_1440P || h >= HEIGHT_1440P -> "1440p"
            w >= WIDTH_1080P || h >= HEIGHT_1080P -> "1080p"
            w >= WIDTH_720P || h >= HEIGHT_720P -> "720p"
            w >= WIDTH_480P || h >= HEIGHT_480P -> "480p"
            else -> "sd"
        }
    }

    fun normalizeResolutionLabel(raw: String?): String? {
        val cleaned = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            cleaned == "8k" || cleaned.startsWith("4320") -> "8k"
            cleaned == "4k" || cleaned.startsWith("2160") -> "4k"
            cleaned.startsWith("1440") -> "1440p"
            cleaned.startsWith("1080") -> "1080p"
            cleaned.startsWith("720") -> "720p"
            cleaned.startsWith("480") || cleaned.startsWith("576") -> "480p"
            cleaned == "sd" -> "sd"
            else -> cleaned
        }
    }
}
