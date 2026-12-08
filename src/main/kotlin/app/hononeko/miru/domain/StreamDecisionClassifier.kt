package app.hononeko.miru.domain

private val DIRECT_PLAY_DECISION_VALUES = setOf("direct_play", "directplay")
private val DIRECT_STREAM_DECISION_VALUES = setOf("direct_stream", "directstream", "copy")
private val DIRECT_STREAM_TRACK_DECISION_VALUES = DIRECT_PLAY_DECISION_VALUES + DIRECT_STREAM_DECISION_VALUES

/**
 * Effective delivery tier derived from raw `stream_decision` plus per-track `video_decision`, `audio_decision`,
 * `hw_transcode`, and `media_type`.
 *
 * Video-copy + audio-only transcodes are classified as [DIRECT_STREAM] (remux + lightweight audio conversion),
 * audio-only media (`track`) transcodes are classified as [AUDIO_TRANSCODE], and [HW_TRANSCODE] / [SW_TRANSCODE]
 * are reserved for video (or unknown-track legacy) transcodes.
 */
enum class EffectiveStreamDecision(
    val rollupKey: String,
    val metricDecision: String,
) {
    DIRECT_PLAY(rollupKey = "direct_play", metricDecision = "direct_play"),
    DIRECT_STREAM(rollupKey = "direct_stream", metricDecision = "direct_stream"),
    AUDIO_TRANSCODE(rollupKey = "audio_transcode", metricDecision = "transcode"),
    HW_TRANSCODE(rollupKey = "transcode", metricDecision = "transcode"),
    SW_TRANSCODE(rollupKey = "transcode", metricDecision = "transcode"),
    UNKNOWN(rollupKey = "unknown", metricDecision = "unknown"),
}

fun classifyStreamDecision(
    streamDecision: String?,
    videoDecision: String? = null,
    audioDecision: String? = null,
    hwTranscode: Boolean = false,
    mediaType: String? = null,
): EffectiveStreamDecision {
    val normStream = streamDecision?.trim()?.lowercase().orEmpty()
    if (normStream in DIRECT_PLAY_DECISION_VALUES) return EffectiveStreamDecision.DIRECT_PLAY
    if (normStream in DIRECT_STREAM_DECISION_VALUES) return EffectiveStreamDecision.DIRECT_STREAM
    if (normStream != "transcode") return EffectiveStreamDecision.UNKNOWN

    val normVideo = videoDecision?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    val normAudio = audioDecision?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    val isTrack = mediaType?.trim()?.equals("track", ignoreCase = true) == true

    if (normAudio == "transcode") {
        if (normVideo != null && normVideo in DIRECT_STREAM_TRACK_DECISION_VALUES) {
            return EffectiveStreamDecision.DIRECT_STREAM
        }
        if (normVideo == null) {
            return if (isTrack || mediaType.isNullOrBlank()) {
                EffectiveStreamDecision.AUDIO_TRANSCODE
            } else {
                EffectiveStreamDecision.DIRECT_STREAM
            }
        }
    }

    if (isTrack && normVideo != "transcode") {
        return EffectiveStreamDecision.AUDIO_TRANSCODE
    }

    return if (hwTranscode) EffectiveStreamDecision.HW_TRANSCODE else EffectiveStreamDecision.SW_TRANSCODE
}
