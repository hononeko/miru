package app.hononeko.miru.analytics.service

import app.hononeko.miru.domain.TranscodeCause
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.domain.TranscodeCauseInput
import app.hononeko.miru.analytics.http.TranscodeAffectedFormatDto
import app.hononeko.miru.analytics.http.TranscodeCauseDetailDto
import app.hononeko.miru.analytics.http.TranscodeCauseItemDto
import app.hononeko.miru.analytics.http.TranscodeCauseTakeawayDto
import app.hononeko.miru.analytics.http.TranscodeCausesStatsResponse
import app.hononeko.miru.analytics.http.TranscodeClientCauseDto
import app.hononeko.miru.domain.normalizePlatformKey
import app.hononeko.miru.domain.EffectiveStreamDecision
import app.hononeko.miru.persistence.model.TranscodeCauseStatsGroup
import app.hononeko.miru.persistence.model.TranscodeCauseStatsRow
import app.hononeko.miru.domain.classifyStreamDecision
import kotlin.math.roundToInt

enum class TranscodeCausesScope(
    val code: String,
) {
    VIDEO_TRANSCODE("video_transcode"),
    ALL_CONVERSIONS("all_conversions"),
    ;

    companion object {
        fun parse(raw: String?): TranscodeCausesScope? {
            val trimmed = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return VIDEO_TRANSCODE
            return entries.firstOrNull { it.code == trimmed }
        }
    }
}

private const val MAX_DETAILS_PER_CAUSE = 3
private const val MAX_PLAYERS_PER_CAUSE = 3
private const val MAX_CLIENT_CAUSES = 8
private const val MAX_AFFECTED_FORMATS = 8
private const val MAX_TAKEAWAYS = 3
private const val DOMINANT_CLIENT_SHARE_THRESHOLD = 0.5
private const val SECONDARY_CAUSE_SHARE_THRESHOLD = 15.0
private const val SW_TAKEAWAY_SHARE_THRESHOLD = 0.5
private const val MIN_VIDEO_TRANSCODES_FOR_SW_TAKEAWAY = 2L

private class CauseBucket {
    var playCount: Long = 0L
    var watchDurationSec: Long = 0L
    var hwCount: Long = 0L
    var swCount: Long = 0L
    val details = HashMap<String, CountDuration>()
    val players = HashMap<String, CountDuration>()
}

private class ClientCauseBucket {
    var playCount: Long = 0L
    var watchDurationSec: Long = 0L
    val details = HashMap<String, CountDuration>()
}

internal class TranscodeCausesAccumulator(
    private val scope: TranscodeCausesScope,
) {
    var totalPlays: Long = 0L
        private set
    var analyzedPlays: Long = 0L
        private set
    var analyzedWatchDurationSec: Long = 0L
        private set
    var videoTranscodePlays: Long = 0L
        private set
    var hwTranscodePlays: Long = 0L
        private set
    var swTranscodePlays: Long = 0L
        private set
    var lightweightConversionPlays: Long = 0L
        private set

    private val causes = HashMap<TranscodeCause, CauseBucket>()
    private val clientCauses = HashMap<Triple<String, String?, TranscodeCause>, ClientCauseBucket>()
    private val affectedFormats = HashMap<Pair<String, String>, CountDuration>()

    fun setTotalPlays(total: Long) {
        totalPlays = total.coerceAtLeast(0L)
    }

    fun record(group: TranscodeCauseStatsGroup) {
        val row = group.row
        val plays = group.playCount
        val duration = group.watchDurationSec
        if (plays <= 0L) return

        totalPlays += plays

        val effective =
            classifyStreamDecision(
                streamDecision = row.streamDecision,
                videoDecision = row.videoDecision,
                audioDecision = row.audioDecision,
                hwTranscode = row.hwTranscode,
                mediaType = row.mediaType,
            )

        when (effective) {
            EffectiveStreamDecision.DIRECT_PLAY,
            EffectiveStreamDecision.UNKNOWN,
            -> return
            EffectiveStreamDecision.HW_TRANSCODE -> {
                videoTranscodePlays += plays
                hwTranscodePlays += plays
            }
            EffectiveStreamDecision.SW_TRANSCODE -> {
                videoTranscodePlays += plays
                swTranscodePlays += plays
            }
            EffectiveStreamDecision.DIRECT_STREAM,
            EffectiveStreamDecision.AUDIO_TRANSCODE,
            -> {
                lightweightConversionPlays += plays
            }
        }

        val isVideoTranscode =
            effective == EffectiveStreamDecision.HW_TRANSCODE ||
                effective == EffectiveStreamDecision.SW_TRANSCODE
        if (scope == TranscodeCausesScope.VIDEO_TRANSCODE && !isVideoTranscode) {
            return
        }

        val primaryCause = resolvePrimaryCause(row) ?: return
        analyzedPlays += plays
        analyzedWatchDurationSec += duration

        val playerKey = resolvePlayerKey(row)
        val platformKey = normalizePlatformKey(row.playerPlatform, row.playerProduct, row.playerName).takeIf { it != "Unknown" }
        val detailLabel = buildCauseDetailLabel(primaryCause, row)

        val bucket = causes.getOrPut(primaryCause) { CauseBucket() }
        bucket.playCount += plays
        bucket.watchDurationSec += duration
        if (effective == EffectiveStreamDecision.HW_TRANSCODE) {
            bucket.hwCount += plays
        } else if (effective == EffectiveStreamDecision.SW_TRANSCODE) {
            bucket.swCount += plays
        }
        if (detailLabel != null) {
            bucket.details.getOrPut(detailLabel) { CountDuration() }.add(plays, duration)
        }
        bucket.players.getOrPut(playerKey) { CountDuration() }.add(plays, duration)

        val ccBucket = clientCauses.getOrPut(Triple(playerKey, platformKey, primaryCause)) { ClientCauseBucket() }
        ccBucket.playCount += plays
        ccBucket.watchDurationSec += duration
        if (detailLabel != null) {
            ccBucket.details.getOrPut(detailLabel) { CountDuration() }.add(plays, duration)
        }

        recordAffectedFormat(primaryCause, row, plays, duration)
    }

    fun buildResponse(
        rangeLabel: String,
        fromMs: Long?,
        metric: AnalyticsMetric,
    ): TranscodeCausesStatsResponse {
        val causeItems =
            causes.entries
                .map { (cause, bucket) ->
                    val pct =
                        when (metric) {
                            AnalyticsMetric.PLAYS -> computeStatsPercent(bucket.playCount, analyzedPlays)
                            AnalyticsMetric.DURATION -> computeStatsPercent(bucket.watchDurationSec, analyzedWatchDurationSec)
                        }
                    val topDetails =
                        bucket.details.entries
                            .map { (label, cd) ->
                                TranscodeCauseDetailDto(
                                    label = label,
                                    playCount = cd.playCount,
                                    watchDurationSec = cd.watchDurationSec,
                                )
                            }.sortedWith(detailComparator(metric))
                            .take(MAX_DETAILS_PER_CAUSE)
                    val topPlayers =
                        bucket.players.entries
                            .sortedWith(countDurationEntryComparator(metric))
                            .take(MAX_PLAYERS_PER_CAUSE)
                            .map { it.key }
                    TranscodeCauseItemDto(
                        cause = cause.code,
                        label = cause.label,
                        playCount = bucket.playCount,
                        watchDurationSec = bucket.watchDurationSec,
                        percent = pct,
                        hwCount = bucket.hwCount,
                        swCount = bucket.swCount,
                        topDetails = topDetails,
                        topPlayers = topPlayers,
                    )
                }.sortedWith(causeItemComparator(metric))

        val clientCauseItems =
            clientCauses.entries
                .map { (key, bucket) ->
                    val (player, platform, cause) = key
                    val pct =
                        when (metric) {
                            AnalyticsMetric.PLAYS -> computeStatsPercent(bucket.playCount, analyzedPlays)
                            AnalyticsMetric.DURATION -> computeStatsPercent(bucket.watchDurationSec, analyzedWatchDurationSec)
                        }
                    val topDetail =
                        bucket.details.entries
                            .sortedWith(countDurationEntryComparator(metric))
                            .firstOrNull()
                            ?.key
                    TranscodeClientCauseDto(
                        player = player,
                        platform = platform,
                        cause = cause.code,
                        causeLabel = cause.label,
                        playCount = bucket.playCount,
                        watchDurationSec = bucket.watchDurationSec,
                        percent = pct,
                        topDetail = topDetail,
                    )
                }.sortedWith(clientCauseComparator(metric))
                .take(MAX_CLIENT_CAUSES)

        val formatItems =
            affectedFormats.entries
                .map { (key, cd) ->
                    val (kind, format) = key
                    val pct =
                        when (metric) {
                            AnalyticsMetric.PLAYS -> computeStatsPercent(cd.playCount, analyzedPlays)
                            AnalyticsMetric.DURATION -> computeStatsPercent(cd.watchDurationSec, analyzedWatchDurationSec)
                        }
                    TranscodeAffectedFormatDto(
                        kind = kind,
                        format = format,
                        playCount = cd.playCount,
                        watchDurationSec = cd.watchDurationSec,
                        percent = pct,
                    )
                }.sortedWith(affectedFormatComparator(metric))
                .take(MAX_AFFECTED_FORMATS)

        val takeaways = buildTakeaways(causeItems, clientCauseItems, metric)

        return TranscodeCausesStatsResponse(
            range = rangeLabel,
            fromMs = fromMs,
            scope = scope.code,
            totalPlays = totalPlays,
            analyzedPlays = analyzedPlays,
            analyzedWatchDurationSec = analyzedWatchDurationSec,
            videoTranscodePlays = videoTranscodePlays,
            hwTranscodePlays = hwTranscodePlays,
            swTranscodePlays = swTranscodePlays,
            lightweightConversionPlays = lightweightConversionPlays,
            takeaways = takeaways,
            causes = causeItems,
            clientCauses = clientCauseItems,
            affectedFormats = formatItems,
        )
    }

    private fun buildTakeaways(
        causeItems: List<TranscodeCauseItemDto>,
        clientCauseItems: List<TranscodeClientCauseDto>,
        metric: AnalyticsMetric,
    ): List<TranscodeCauseTakeawayDto> {
        if (analyzedPlays <= 0L || causeItems.isEmpty()) return emptyList()
        val scopeNoun = if (scope == TranscodeCausesScope.VIDEO_TRANSCODE) "video transcodes" else "conversions"
        val result = mutableListOf<TranscodeCauseTakeawayDto>()

        val topCause = causeItems.first()
        val topCauseDetail = topCause.topDetails.firstOrNull()?.label
        val topCausePhrase =
            if (topCauseDetail != null) "${topCause.label} ($topCauseDetail)" else topCause.label
        val topClientForCause = clientCauseItems.firstOrNull { it.cause == topCause.cause }
        val dominantClient =
            topClientForCause?.takeIf {
                it.player != "Unknown" &&
                    metricValue(it.playCount, it.watchDurationSec, metric).toDouble() >=
                    metricValue(topCause.playCount, topCause.watchDurationSec, metric).toDouble() * DOMINANT_CLIENT_SHARE_THRESHOLD
            }

        if (dominantClient != null) {
            result +=
                TranscodeCauseTakeawayDto(
                    text = "${topCause.percent.roundToInt()}% of $scopeNoun were $topCausePhrase on ${dominantClient.player}.",
                    cause = topCause.cause,
                    player = dominantClient.player,
                    platform = dominantClient.platform,
                )
        } else {
            val clientSuffix =
                topClientForCause
                    ?.takeIf { it.player != "Unknown" }
                    ?.let { ", led by ${it.player}" }
                    .orEmpty()
            result +=
                TranscodeCauseTakeawayDto(
                    text = "${topCause.percent.roundToInt()}% of $scopeNoun were $topCausePhrase$clientSuffix.",
                    cause = topCause.cause,
                    player = topClientForCause?.player?.takeIf { it != "Unknown" },
                    platform = topClientForCause?.platform,
                )
        }

        val secondCause = causeItems.getOrNull(1)
        if (secondCause != null && secondCause.percent >= SECONDARY_CAUSE_SHARE_THRESHOLD) {
            val secondDetail = secondCause.topDetails.firstOrNull()?.label
            val secondPhrase = if (secondDetail != null) "${secondCause.label} ($secondDetail)" else secondCause.label
            val secondClient = clientCauseItems.firstOrNull { it.cause == secondCause.cause && it.player != "Unknown" }
            result +=
                TranscodeCauseTakeawayDto(
                    text = "$secondPhrase accounted for ${secondCause.percent.roundToInt()}% of $scopeNoun.",
                    cause = secondCause.cause,
                    player = secondClient?.player,
                    platform = secondClient?.platform,
                )
        }

        if (result.size < MAX_TAKEAWAYS && videoTranscodePlays >= MIN_VIDEO_TRANSCODES_FOR_SW_TAKEAWAY) {
            val swShare = swTranscodePlays.toDouble() / videoTranscodePlays.toDouble()
            if (swShare >= SW_TAKEAWAY_SHARE_THRESHOLD) {
                val swPct = (swShare * 100.0).roundToInt()
                result +=
                    TranscodeCauseTakeawayDto(
                        text = "$swPct% of video transcodes ran on CPU (software).",
                        cause = topCause.cause,
                    )
            }
        }

        return result.take(MAX_TAKEAWAYS)
    }

    private fun recordAffectedFormat(
        primaryCause: TranscodeCause,
        row: TranscodeCauseStatsRow,
        plays: Long,
        duration: Long,
    ) {
        val entry: Pair<String, String>? =
            when (primaryCause) {
                TranscodeCause.SUBTITLE_BURN_IN,
                TranscodeCause.SUBTITLE_TRANSCODE,
                ->
                    row.subtitleCodec?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }?.let { "subtitle" to it }
                TranscodeCause.VIDEO_CODEC,
                TranscodeCause.HDR_TONE_MAPPING,
                TranscodeCause.RESOLUTION_OR_BITRATE,
                ->
                    TranscodeCauseClassifier.normalizedCodecOrNull(row.videoCodec)?.let { "video_codec" to it }
                TranscodeCause.AUDIO_CODEC,
                TranscodeCause.AUDIO_CHANNELS,
                ->
                    TranscodeCauseClassifier.normalizedCodecOrNull(row.audioCodec)?.let { "audio_codec" to it }
                TranscodeCause.CONTAINER_REMUX ->
                    row.container?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }?.let { "container" to it }
                TranscodeCause.OTHER ->
                    TranscodeCauseClassifier.normalizedCodecOrNull(row.videoCodec)?.let { "video_codec" to it }
                        ?: TranscodeCauseClassifier.normalizedCodecOrNull(row.audioCodec)?.let { "audio_codec" to it }
            }
        if (entry != null) {
            affectedFormats.getOrPut(entry) { CountDuration() }.add(plays, duration)
        }
    }

    private fun resolvePrimaryCause(row: TranscodeCauseStatsRow): TranscodeCause? {
        TranscodeCause.fromCode(row.primaryTranscodeCause)?.let { return it }
        return TranscodeCauseClassifier
            .classify(
                TranscodeCauseInput(
                    streamDecision = row.streamDecision,
                    videoDecision = row.videoDecision,
                    audioDecision = row.audioDecision,
                    subtitleDecision = row.subtitleDecision,
                    subtitleCodec = row.subtitleCodec,
                    videoCodec = row.videoCodec,
                    transcodeVideoCodec = row.transcodeVideoCodec,
                    videoResolution = row.videoResolution,
                    transcodeVideoResolution = row.transcodeVideoResolution,
                    audioCodec = row.audioCodec,
                    transcodeAudioCodec = row.transcodeAudioCodec,
                    audioChannels = row.audioChannels,
                    transcodeAudioChannels = row.transcodeAudioChannels,
                    container = row.container,
                    transcodeContainer = row.transcodeContainer,
                    hdrToneMapped = row.hdrToneMapped,
                    serverTranscodeReasons = TranscodeCauseClassifier.parseServerTranscodeReasons(row.serverTranscodeReasons),
                    mediaType = row.mediaType,
                    hwTranscode = row.hwTranscode,
                ),
            ).primaryCause
    }

    private fun resolvePlayerKey(row: TranscodeCauseStatsRow): String =
        (row.playerProduct?.trim()?.takeIf { it.isNotEmpty() } ?: row.playerName?.trim()?.takeIf { it.isNotEmpty() } ?: "Unknown")
            .ifBlank { "Unknown" }

    private fun buildCauseDetailLabel(
        cause: TranscodeCause,
        row: TranscodeCauseStatsRow,
    ): String? =
        when (cause) {
            TranscodeCause.SUBTITLE_BURN_IN,
            TranscodeCause.SUBTITLE_TRANSCODE,
            ->
                row.subtitleCodec?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
            TranscodeCause.HDR_TONE_MAPPING -> "HDR → SDR"
            TranscodeCause.RESOLUTION_OR_BITRATE -> {
                val src = TranscodeCauseClassifier.formatResolutionLabel(row.videoResolution)
                val dst = TranscodeCauseClassifier.formatResolutionLabel(row.transcodeVideoResolution)
                when {
                    src != null && dst != null && src != dst -> "$src → $dst"
                    dst != null -> "→ $dst"
                    src != null -> src
                    else -> null
                }
            }
            TranscodeCause.VIDEO_CODEC ->
                formatCodecPair(
                    TranscodeCauseClassifier.normalizedCodecOrNull(row.videoCodec),
                    TranscodeCauseClassifier.normalizedCodecOrNull(row.transcodeVideoCodec),
                )
            TranscodeCause.AUDIO_CHANNELS -> {
                val src = TranscodeCauseClassifier.formatChannelLayout(row.audioChannels)
                val dst = TranscodeCauseClassifier.formatChannelLayout(row.transcodeAudioChannels)
                when {
                    src != null && dst != null && src != dst -> "$src → $dst"
                    src != null -> src
                    else -> null
                }
            }
            TranscodeCause.AUDIO_CODEC ->
                formatCodecPair(
                    TranscodeCauseClassifier.normalizedCodecOrNull(row.audioCodec),
                    TranscodeCauseClassifier.normalizedCodecOrNull(row.transcodeAudioCodec),
                )
            TranscodeCause.CONTAINER_REMUX -> {
                val src = row.container?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
                val dst = row.transcodeContainer?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
                formatCodecPair(src, dst)
            }
            TranscodeCause.OTHER -> null
        }

    private fun formatCodecPair(
        src: String?,
        dst: String?,
    ): String? =
        when {
            src != null && dst != null && src != dst -> "$src → $dst"
            src != null && dst != null -> src
            dst != null -> "→ $dst"
            src != null -> src
            else -> null
        }

    private fun metricValue(
        plays: Long,
        durationSec: Long,
        metric: AnalyticsMetric,
    ): Long =
        when (metric) {
            AnalyticsMetric.PLAYS -> plays
            AnalyticsMetric.DURATION -> durationSec
        }
}

private fun countDurationEntryComparator(metric: AnalyticsMetric): Comparator<Map.Entry<String, CountDuration>> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<Map.Entry<String, CountDuration>> { it.value.playCount }
                .thenByDescending { it.value.watchDurationSec }
                .thenBy { it.key.lowercase() }
        AnalyticsMetric.DURATION ->
            compareByDescending<Map.Entry<String, CountDuration>> { it.value.watchDurationSec }
                .thenByDescending { it.value.playCount }
                .thenBy { it.key.lowercase() }
    }

private fun detailComparator(metric: AnalyticsMetric): Comparator<TranscodeCauseDetailDto> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<TranscodeCauseDetailDto> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { it.label.lowercase() }
        AnalyticsMetric.DURATION ->
            compareByDescending<TranscodeCauseDetailDto> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.label.lowercase() }
    }

private fun causeItemComparator(metric: AnalyticsMetric): Comparator<TranscodeCauseItemDto> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<TranscodeCauseItemDto> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { it.cause }
        AnalyticsMetric.DURATION ->
            compareByDescending<TranscodeCauseItemDto> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.cause }
    }

private fun clientCauseComparator(metric: AnalyticsMetric): Comparator<TranscodeClientCauseDto> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<TranscodeClientCauseDto> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { it.player.lowercase() }
                .thenBy { it.cause }
        AnalyticsMetric.DURATION ->
            compareByDescending<TranscodeClientCauseDto> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.player.lowercase() }
                .thenBy { it.cause }
    }

private fun affectedFormatComparator(metric: AnalyticsMetric): Comparator<TranscodeAffectedFormatDto> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<TranscodeAffectedFormatDto> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { it.format.lowercase() }
        AnalyticsMetric.DURATION ->
            compareByDescending<TranscodeAffectedFormatDto> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.format.lowercase() }
    }
