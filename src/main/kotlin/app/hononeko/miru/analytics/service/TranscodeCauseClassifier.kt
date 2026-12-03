package app.hononeko.miru.analytics.service

import app.hononeko.miru.library.LibraryNormalizer
import app.hononeko.miru.persistence.model.EffectiveStreamDecision
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.classifyStreamDecision

enum class TranscodeCause(
    val code: String,
    val label: String,
) {
    SUBTITLE_BURN_IN("subtitle_burn_in", "Subtitle Burn-in"),
    HDR_TONE_MAPPING("hdr_tone_mapping", "HDR Tone-Mapping"),
    RESOLUTION_OR_BITRATE("resolution_or_bitrate", "Resolution / Bitrate Cap"),
    VIDEO_CODEC("video_codec", "Incompatible Video Codec"),
    AUDIO_CHANNELS("audio_channels", "Audio Channel Downmix"),
    AUDIO_CODEC("audio_codec", "Audio Codec Transcode"),
    SUBTITLE_TRANSCODE("subtitle_transcode", "Subtitle Conversion"),
    CONTAINER_REMUX("container_remux", "Container Remux"),
    OTHER("other", "Other / Unspecified"),
    ;

    companion object {
        private val byCode = entries.associateBy { it.code }

        fun fromCode(raw: String?): TranscodeCause? = raw?.trim()?.lowercase()?.let { byCode[it] }

        val validCodes: Set<String> = byCode.keys
    }
}

data class TranscodeCauseInput(
    val streamDecision: String,
    val videoDecision: String? = null,
    val audioDecision: String? = null,
    val subtitleDecision: String? = null,
    val subtitleCodec: String? = null,
    val videoCodec: String? = null,
    val transcodeVideoCodec: String? = null,
    val videoResolution: String? = null,
    val transcodeVideoResolution: String? = null,
    val audioCodec: String? = null,
    val transcodeAudioCodec: String? = null,
    val audioChannels: Int? = null,
    val transcodeAudioChannels: Int? = null,
    val container: String? = null,
    val transcodeContainer: String? = null,
    val hdrToneMapped: Boolean = false,
    val serverTranscodeReasons: List<String> = emptyList(),
    val mediaType: String? = null,
    val hwTranscode: Boolean = false,
)

data class TranscodeCauseClassification(
    val primaryCause: TranscodeCause?,
    val causes: List<TranscodeCause>,
) {
    val primaryCode: String? get() = primaryCause?.code
    val serializedCauses: String? get() = causes.takeIf { it.isNotEmpty() }?.joinToString(",") { it.code }

    companion object {
        val NONE = TranscodeCauseClassification(null, emptyList())
    }
}

private val COPY_DECISIONS = setOf("copy", "direct_stream", "directstream")

private val VIDEO_RESOLUTION_BITRATE_REASONS =
    setOf(
        "videoresolutionnotsupported",
        "videobitratenotsupported",
        "containerbitrateexceedslimit",
        "videoframeratenotsupported",
    )

private val VIDEO_CODEC_REASONS =
    setOf(
        "videocodecnotsupported",
        "videoprofilenotsupported",
        "videolevelnotsupported",
        "videobitdepthnotsupported",
        "anamorphicvideonotsupported",
        "interlacedvideonotsupported",
        "refframesnotsupported",
    )

private val HDR_REASONS =
    setOf(
        "videorangenotsupported",
        "videorangetypenotsupported",
    )

private val AUDIO_CODEC_REASONS =
    setOf(
        "audiocodecnotsupported",
        "audioprofilenotsupported",
        "audiosampleratenotsupported",
        "audiobitdepthnotsupported",
        "audiobitratenotsupported",
    )

private const val RESOLUTION_8K = 4320
private const val RESOLUTION_4K = 2160
private const val RESOLUTION_1440P = 1440
private const val RESOLUTION_1080P = 1080
private const val RESOLUTION_720P = 720
private const val RESOLUTION_576P = 576
private const val RESOLUTION_480P = 480
private const val RESOLUTION_360P = 360
private const val RESOLUTION_240P = 240

object TranscodeCauseClassifier {
    fun classify(
        streamTech: StreamTechRecord,
        mediaType: String? = null,
    ): TranscodeCauseClassification =
        classify(
            TranscodeCauseInput(
                streamDecision = streamTech.streamDecision,
                videoDecision = streamTech.videoDecision,
                audioDecision = streamTech.audioDecision,
                subtitleDecision = streamTech.subtitleDecision,
                subtitleCodec = streamTech.subtitleCodec,
                videoCodec = streamTech.videoCodec,
                transcodeVideoCodec = streamTech.transcodeVideoCodec,
                videoResolution = streamTech.videoResolution,
                transcodeVideoResolution = streamTech.transcodeVideoResolution,
                audioCodec = streamTech.audioCodec,
                transcodeAudioCodec = streamTech.transcodeAudioCodec,
                audioChannels = streamTech.audioChannels,
                transcodeAudioChannels = streamTech.transcodeAudioChannels,
                container = streamTech.container,
                transcodeContainer = streamTech.transcodeContainer,
                hdrToneMapped = streamTech.hdrToneMapped,
                serverTranscodeReasons = parseServerTranscodeReasons(streamTech.serverTranscodeReasons),
                mediaType = mediaType,
                hwTranscode = streamTech.hwTranscode,
            ),
        )

    @Suppress("CyclomaticComplexMethod")
    fun classify(input: TranscodeCauseInput): TranscodeCauseClassification {
        val effective =
            classifyStreamDecision(
                streamDecision = input.streamDecision,
                videoDecision = input.videoDecision,
                audioDecision = input.audioDecision,
                hwTranscode = input.hwTranscode,
                mediaType = input.mediaType,
            )
        if (effective == EffectiveStreamDecision.DIRECT_PLAY || effective == EffectiveStreamDecision.UNKNOWN) {
            return TranscodeCauseClassification.NONE
        }

        val normVideo = input.videoDecision?.trim()?.lowercase()
        val normAudio = input.audioDecision?.trim()?.lowercase()
        val normSubtitle = input.subtitleDecision?.trim()?.lowercase()
        val normReasons = input.serverTranscodeReasons.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

        val isVideoTranscode =
            normVideo == "transcode" ||
                effective == EffectiveStreamDecision.HW_TRANSCODE ||
                effective == EffectiveStreamDecision.SW_TRANSCODE
        val isAudioTranscode = normAudio == "transcode" || effective == EffectiveStreamDecision.AUDIO_TRANSCODE
        val isDirectStream = effective == EffectiveStreamDecision.DIRECT_STREAM

        val causes = mutableListOf<TranscodeCause>()

        val burnsSubtitles =
            (normSubtitle == "burn" && (isVideoTranscode || input.streamDecision.equals("transcode", ignoreCase = true))) ||
                (isVideoTranscode && normReasons.any { it.contains("subtitle") })
        if (burnsSubtitles) {
            causes += TranscodeCause.SUBTITLE_BURN_IN
        }

        val isHdrToneMapped =
            input.hdrToneMapped ||
                (isVideoTranscode && normReasons.any { it in HDR_REASONS })
        if (isHdrToneMapped) {
            causes += TranscodeCause.HDR_TONE_MAPPING
        }

        val isDownscaled = isResolutionDownscaled(input.videoResolution, input.transcodeVideoResolution)
        val hasResolutionOrBitrateReason =
            isVideoTranscode && (isDownscaled || normReasons.any { it in VIDEO_RESOLUTION_BITRATE_REASONS })
        if (hasResolutionOrBitrateReason) {
            causes += TranscodeCause.RESOLUTION_OR_BITRATE
        }

        val srcVideoCodec = normalizedCodecOrNull(input.videoCodec)
        val dstVideoCodec = normalizedCodecOrNull(input.transcodeVideoCodec)
        val videoCodecChanged = srcVideoCodec != null && dstVideoCodec != null && srcVideoCodec != dstVideoCodec
        val hasVideoCodecReason =
            isVideoTranscode && (videoCodecChanged || normReasons.any { it in VIDEO_CODEC_REASONS })
        if (hasVideoCodecReason) {
            causes += TranscodeCause.VIDEO_CODEC
        }

        val audioDownmixed =
            isAudioTranscode && (
                (
                    input.audioChannels != null &&
                        input.transcodeAudioChannels != null &&
                        input.audioChannels > input.transcodeAudioChannels
                ) || "audiochannelsnotsupported" in normReasons
            )
        if (audioDownmixed) {
            causes += TranscodeCause.AUDIO_CHANNELS
        }

        val srcAudioCodec = normalizedCodecOrNull(input.audioCodec)
        val dstAudioCodec = normalizedCodecOrNull(input.transcodeAudioCodec)
        val audioCodecChanged = srcAudioCodec != null && dstAudioCodec != null && srcAudioCodec != dstAudioCodec
        val hasAudioCodecReason =
            isAudioTranscode && (audioCodecChanged || normReasons.any { it in AUDIO_CODEC_REASONS } || !audioDownmixed)
        if (hasAudioCodecReason) {
            causes += TranscodeCause.AUDIO_CODEC
        }

        if (!burnsSubtitles && normSubtitle == "transcode") {
            causes += TranscodeCause.SUBTITLE_TRANSCODE
        }

        val srcContainer = input.container?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val dstContainer = input.transcodeContainer?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val containerChanged = srcContainer != null && dstContainer != null && srcContainer != dstContainer
        val explicitContainerReason = "containernotsupported" in normReasons
        val isContainerRemux =
            explicitContainerReason ||
                (!isVideoTranscode && (isDirectStream || normVideo in COPY_DECISIONS || containerChanged))
        if (isContainerRemux) {
            causes += TranscodeCause.CONTAINER_REMUX
        }

        if (causes.isEmpty()) {
            causes += TranscodeCause.OTHER
        }

        return TranscodeCauseClassification(
            primaryCause = causes.first(),
            causes = causes,
        )
    }

    fun normalizeSubtitleCodec(raw: String?): String? {
        val cleaned = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "*" } ?: return null
        return when (cleaned) {
            "pgssub", "hdmv_pgs_subtitle", "pgs" -> "pgs"
            "dvdsub", "dvd_subtitle", "vobsub" -> "vobsub"
            "subrip", "srt" -> "srt"
            "ssa", "ass" -> "ass"
            "dvbsub", "dvb_subtitle", "dvb_teletext" -> "dvbsub"
            "webvtt", "vtt" -> "vtt"
            "mov_text", "tx3g" -> "mov_text"
            "eia_608", "cea_608", "eia_708", "cea_708", "cc" -> "cc"
            else -> cleaned
        }
    }

    fun serializeServerTranscodeReasons(reasons: Collection<String>?): String? {
        if (reasons.isNullOrEmpty()) return null
        val normalized =
            reasons
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinctBy { it.lowercase() }
                .toList()
        return normalized.takeIf { it.isNotEmpty() }?.joinToString(",")
    }

    fun parseServerTranscodeReasons(raw: String?): List<String> =
        raw
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinctBy { it.lowercase() }
            .orEmpty()

    fun parsePersistedCauses(raw: String?): List<TranscodeCause> =
        raw
            ?.split(',')
            ?.mapNotNull { TranscodeCause.fromCode(it) }
            ?.distinct()
            .orEmpty()

    fun isResolutionDownscaled(
        sourceResolution: String?,
        targetResolution: String?,
    ): Boolean {
        val src = resolutionRank(sourceResolution) ?: return false
        val dst = resolutionRank(targetResolution) ?: return false
        return src > dst
    }

    fun resolutionRank(raw: String?): Int? {
        val cleaned = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return when (cleaned) {
            "8k", "4320p", "4320" -> RESOLUTION_8K
            "4k", "2160p", "2160", "uhd" -> RESOLUTION_4K
            "1440p", "1440", "2k" -> RESOLUTION_1440P
            "1080p", "1080", "1080i" -> RESOLUTION_1080P
            "720p", "720", "720i" -> RESOLUTION_720P
            "576p", "576", "576i" -> RESOLUTION_576P
            "480p", "480", "480i", "sd" -> RESOLUTION_480P
            "360p", "360" -> RESOLUTION_360P
            "240p", "240" -> RESOLUTION_240P
            else -> cleaned.trimEnd('p', 'i').toIntOrNull()?.takeIf { it > 0 }
        }
    }

    fun formatResolutionLabel(raw: String?): String? {
        val cleaned = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return when (cleaned) {
            "8k", "4320p", "4320" -> "8K"
            "4k", "2160p", "2160", "uhd" -> "4K"
            "sd" -> "SD"
            else -> {
                val numeric = cleaned.trimEnd('p', 'i').toIntOrNull()
                if (numeric != null && numeric > 0) "${numeric}p" else raw.trim().uppercase()
            }
        }
    }

    fun formatChannelLayout(channels: Int?): String? =
        when (channels) {
            null -> null
            1 -> "1.0"
            2 -> "2.0"
            6 -> "5.1"
            8 -> "7.1"
            else -> if (channels > 0) "${channels}ch" else null
        }

    fun normalizedCodecOrNull(raw: String?): String? =
        raw
            ?.takeIf { it.isNotBlank() && it.trim() != "*" }
            ?.let(LibraryNormalizer::normalizeCodec)
            ?.takeIf { !it.equals("unknown", ignoreCase = true) }
}
