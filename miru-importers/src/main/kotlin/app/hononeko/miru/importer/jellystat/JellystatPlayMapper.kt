package app.hononeko.miru.importer.jellystat

import app.hononeko.miru.domain.IsoTimestampParser
import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.importer.core.CanonicalImportMedia
import app.hononeko.miru.importer.core.CanonicalImportPlayer
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.CanonicalImportStreamTech
import app.hononeko.miru.importer.core.ImportPlayNormalizer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

private const val TICKS_PER_MILLISECOND = 10_000L
private const val MILLIS_PER_SECOND = 1_000L
private const val BITS_PER_KILOBIT = 1_000L

private val JELLYFIN_HDR_TRANSFER_VALUES = setOf("smpte2084", "arib-std-b67", "pq", "hlg")
private val JELLYFIN_HDR_RANGE_TOKENS = listOf("hdr", "dovi", "dolby", "hlg", "pq")
private val JELLYFIN_HDR_REASON_TOKENS = setOf("videorangetypenotsupported", "videorangenotsupported")

internal data class MappedJellystatActivity(
    val play: CanonicalImportRecord.Play,
    val userExternalId: String,
    val userName: String?,
    val sourceServerId: String?,
)

/**
 * Translates a single Jellystat `jf_playback_activity` row into a source-neutral
 * [CanonicalImportRecord.Play], resolving Jellystat's episode ID inversion / `imported = true`
 * double-trap, stop-time timestamp direction, ticks conversion, and rich stream telemetry.
 */
internal object JellystatPlayMapper {
    fun mapActivityRow(
        row: JsonObject,
        index: JellystatMetadataIndex,
        existingUsersByCompactId: Map<String, String>,
        warnings: MutableList<String>,
    ): MappedJellystatActivity? {
        val activityId = row.stringOrNull("Id") ?: row.stringOrNull("id")
        if (activityId == null) {
            warnings.addJellystatWarning("Skipped Jellystat activity row: missing Id")
            return null
        }

        val stoppedAtMs =
            IsoTimestampParser.parsePositiveEpochMillis(
                raw = row.stringOrNull("ActivityDateInserted"),
                allowUtcLocalDateTime = true,
            )
        if (stoppedAtMs == null) {
            warnings.addJellystatWarning("Skipped Jellystat activity id=$activityId: invalid or missing ActivityDateInserted")
            return null
        }

        val resolved = resolveMediaTarget(row, index)
        if (resolved.ratingKey == null) {
            warnings.addJellystatWarning("Skipped Jellystat activity id=$activityId: missing item/episode ID")
            return null
        }

        val title =
            resolved.episode?.name
                ?: resolved.directItem?.name
                ?: row.stringOrNull("NowPlayingItemName")
        if (title == null) {
            warnings.addJellystatWarning("Skipped Jellystat activity id=$activityId: missing media title")
            return null
        }

        val playbackDurationSec = (row.longOrNull("PlaybackDuration") ?: 0L).coerceAtLeast(0L)
        val startedAtMs = (stoppedAtMs - playbackDurationSec * MILLIS_PER_SECOND).coerceAtLeast(1L)
        val watchedDurationSec = playbackDurationSec.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

        val playState = row.jsonObjectOrNull("PlayState")
        val runTimeTicks =
            resolved.episode?.runTimeTicks
                ?: resolved.directItem?.runTimeTicks
                ?: playState?.longOrNull("RuntimeTicks")
        val durationMs = ticksToMs(runTimeTicks) ?: 0L
        val viewOffsetMs = ticksToMs(playState?.longOrNull("PositionTicks")) ?: 0L

        val rawUserId = row.stringOrNull("UserId")
        val normalizedUserId = normalizeJellyfinId(rawUserId) ?: "unknown"
        val reconciledUserId = existingUsersByCompactId[normalizedUserId] ?: normalizedUserId
        val userName =
            row.stringOrNull("UserName")
                ?: index.usersById[normalizedUserId]?.name

        val mediaType = resolveMediaType(row, resolved)
        val isTrack = mediaType == "track"
        val seasonMeta = resolved.episode?.seasonId?.let { index.seasonsById[it] }
        val parentIndex = resolved.episode?.parentIndexNumber ?: seasonMeta?.indexNumber ?: row.intOrNull("ParentIndexNumber")
        val mediaIndex = resolved.episode?.indexNumber ?: row.intOrNull("IndexNumber")
        val parentTitle =
            if (mediaType == "episode") {
                seasonMeta?.name ?: row.stringOrNull("SeasonName") ?: parentIndex?.let { "Season $it" }
            } else {
                row.stringOrNull("Album")
            }
        val grandparentTitle =
            if (mediaType == "episode") {
                resolved.seriesItem?.name ?: row.stringOrNull("SeriesName")
            } else if (isTrack) {
                row.stringOrNull("SeriesName") ?: row.stringOrNull("Artist")
            } else {
                null
            }

        val playerName = row.stringOrNull("DeviceName")
        val playerProduct = row.stringOrNull("Client")
        val playerVersion = row.stringOrNull("ApplicationVersion")
        val playerPlatform =
            PlayerPlatformNormalizer.resolvePlatform(
                platform = null,
                platformVersion = playerVersion,
                device = playerName,
                product = playerProduct,
                title = playerName,
            )

        val streamTech = mapStreamTech(row, playState, isTrack = isTrack)
        val play =
            CanonicalImportRecord.Play(
                sourcePlayId = activityId,
                userExternalId = reconciledUserId,
                userName = userName,
                media =
                    CanonicalImportMedia(
                        ratingKey = resolved.ratingKey,
                        mediaType = mediaType,
                        title = title,
                        parentTitle = parentTitle,
                        grandparentTitle = grandparentTitle,
                        parentIndex = parentIndex,
                        mediaIndex = mediaIndex,
                        year = resolved.directItem?.productionYear ?: resolved.seriesItem?.productionYear,
                        librarySectionKey = resolved.directItem?.parentId ?: resolved.seriesItem?.parentId,
                        durationMs = durationMs,
                    ),
                player =
                    CanonicalImportPlayer(
                        playerName = playerName,
                        playerPlatform = playerPlatform,
                        playerPlatformVersion = playerVersion,
                        playerProduct = playerProduct,
                        playerMachineId = row.stringOrNull("DeviceId"),
                        ipAddress = row.stringOrNull("RemoteEndPoint"),
                    ),
                streamTech = streamTech,
                viewOffsetMs = viewOffsetMs,
                watchedDurationSec = watchedDurationSec,
                hasMeasuredDuration = true,
                startedAtMs = startedAtMs,
                stoppedAtMs = stoppedAtMs,
            )

        return MappedJellystatActivity(
            play = play,
            userExternalId = reconciledUserId,
            userName = userName,
            sourceServerId = normalizeJellyfinId(row.stringOrNull("ServerId")),
        )
    }

    private data class ResolvedMediaTarget(
        val ratingKey: String?,
        val episode: JellystatEpisodeMeta?,
        val seriesItem: JellystatItemMeta?,
        val directItem: JellystatItemMeta?,
        val hasEpisodeId: Boolean,
    )

    /**
     * Handles Jellystat's `jf_playback_activity` episode ID inversion and `imported = true` trap:
     * - Native rows (`imported != true`): `NowPlayingItemId` is the SERIES ID; `EpisodeId` is the real episode ratingKey.
     * - Playback Reporting Plugin imports (`imported == true`): `NowPlayingItemId` is the real episode ItemId;
     *   `EpisodeId` holds the 64-char composite `item.Id + item.SeasonId`.
     */
    private fun resolveMediaTarget(
        row: JsonObject,
        index: JellystatMetadataIndex,
    ): ResolvedMediaTarget {
        val imported = row.booleanOrNull("imported") == true
        val nowPlayingId = normalizeJellyfinId(row.stringOrNull("NowPlayingItemId"))
        val episodeId = normalizeJellyfinId(row.stringOrNull("EpisodeId"))
        val hasEpisodeId = !episodeId.isNullOrBlank()

        if (imported) {
            val episode =
                episodeId?.let { index.episodesByCompositeId[it] ?: index.episodesByEpisodeId[it] }
                    ?: nowPlayingId?.let { index.episodesByEpisodeId[it] }
            val ratingKey = episode?.episodeId ?: nowPlayingId ?: episodeId
            val seriesItem = episode?.seriesId?.let { index.itemsById[it] }
            val directItem = if (episode == null && !hasEpisodeId) nowPlayingId?.let { index.itemsById[it] } else null
            return ResolvedMediaTarget(
                ratingKey = ratingKey,
                episode = episode,
                seriesItem = seriesItem,
                directItem = directItem,
                hasEpisodeId = hasEpisodeId || episode != null,
            )
        }

        if (hasEpisodeId) {
            val episode = index.episodesByCompositeId[episodeId] ?: index.episodesByEpisodeId[episodeId]
            val ratingKey = episode?.episodeId ?: episodeId
            val seriesItem =
                nowPlayingId?.let { index.itemsById[it] }
                    ?: episode?.seriesId?.let { index.itemsById[it] }
            return ResolvedMediaTarget(
                ratingKey = ratingKey,
                episode = episode,
                seriesItem = seriesItem,
                directItem = null,
                hasEpisodeId = true,
            )
        }

        val directItem = nowPlayingId?.let { index.itemsById[it] }
        return ResolvedMediaTarget(
            ratingKey = nowPlayingId,
            episode = null,
            seriesItem = null,
            directItem = directItem,
            hasEpisodeId = false,
        )
    }

    private fun resolveMediaType(
        row: JsonObject,
        resolved: ResolvedMediaTarget,
    ): String {
        if (resolved.hasEpisodeId || resolved.episode != null) return "episode"
        val rawType =
            (row.stringOrNull("NowPlayingItemType") ?: resolved.directItem?.type)
                ?.trim()
                ?.lowercase(Locale.ROOT)
        return when (rawType) {
            "movie" -> "movie"
            "episode" -> "episode"
            "audio", "music", "track" -> "track"
            "video", "musicvideo", "trailer" -> "clip"
            "tvchannel", "livetvchannel", "program", "livetvprogram", "channel" -> "live_tv"
            else -> if (!row.stringOrNull("SeriesName").isNullOrBlank()) "episode" else "unknown"
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun mapStreamTech(
        row: JsonObject,
        playState: JsonObject?,
        isTrack: Boolean,
    ): CanonicalImportStreamTech {
        val streams = row.jsonArrayOrNull("MediaStreams")?.mapNotNull { it as? JsonObject }.orEmpty()
        val videoStream = streams.firstOrNull { it.stringOrNull("Type").equals("Video", ignoreCase = true) }
        val audioStream = selectAudioStream(streams, playState?.intOrNull("AudioStreamIndex"))
        val subtitleStream = selectSubtitleStream(streams, playState?.intOrNull("SubtitleStreamIndex"))
        val transcoding = row.jsonObjectOrNull("TranscodingInfo")

        val isVideoDirect = transcoding?.booleanOrNull("IsVideoDirect")
        val isAudioDirect = transcoding?.booleanOrNull("IsAudioDirect")
        val playMethod = row.stringOrNull("PlayMethod") ?: playState?.stringOrNull("PlayMethod")
        val streamDecision = resolveStreamDecision(playMethod, transcoding, isVideoDirect, isAudioDirect)

        val videoDecision =
            resolveTrackDecision(
                hasTrack = videoStream != null || transcoding?.stringOrNull("VideoCodec") != null,
                streamDecision = streamDecision,
                isDirect = isVideoDirect,
            )
        val audioDecision =
            resolveTrackDecision(
                hasTrack = audioStream != null || transcoding?.stringOrNull("AudioCodec") != null,
                streamDecision = streamDecision,
                isDirect = isAudioDirect,
            )
        val isVideoTranscode = ImportPlayNormalizer.isVideoTranscode(isTrack, streamDecision, videoDecision, audioDecision)

        val hwAccel =
            transcoding
                ?.stringOrNull("HardwareAccelerationType")
                ?.takeIf { !it.equals("none", ignoreCase = true) }
        val hwTranscode = isVideoTranscode && hwAccel != null
        val serverReasons = parseTranscodeReasons(transcoding)
        val hdrToneMapped =
            isVideoTranscode &&
                (
                    serverReasons.any { it.lowercase(Locale.ROOT) in JELLYFIN_HDR_REASON_TOKENS } ||
                        isHdrVideoStream(videoStream)
                )

        val rawBitrateBps =
            transcoding?.longOrNull("Bitrate")
                ?: videoStream?.longOrNull("BitRate")
                ?: audioStream?.longOrNull("BitRate")
        val bandwidthKbps =
            rawBitrateBps
                ?.takeIf { it > 0L }
                ?.let { (it / BITS_PER_KILOBIT).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }

        return CanonicalImportStreamTech(
            streamDecision = streamDecision,
            videoDecision = videoDecision,
            audioDecision = audioDecision,
            hwTranscode = hwTranscode,
            videoCodec = ImportPlayNormalizer.knownCodec(videoStream?.stringOrNull("Codec")),
            audioCodec = ImportPlayNormalizer.knownCodec(audioStream?.stringOrNull("Codec")),
            videoResolution =
                ImportPlayNormalizer.classifyResolution(
                    videoStream?.intOrNull("Width"),
                    videoStream?.intOrNull("Height"),
                ),
            bandwidthKbps = bandwidthKbps,
            transcodeVideoCodec =
                ImportPlayNormalizer
                    .knownCodec(transcoding?.stringOrNull("VideoCodec"))
                    ?.takeIf { videoDecision == "transcode" },
            transcodeAudioCodec =
                ImportPlayNormalizer
                    .knownCodec(transcoding?.stringOrNull("AudioCodec"))
                    ?.takeIf { audioDecision == "transcode" },
            container = ImportPlayNormalizer.knownCodec(row.stringOrNull("OriginalContainer")),
            transcodeContainer =
                ImportPlayNormalizer
                    .knownCodec(transcoding?.stringOrNull("Container"))
                    ?.takeIf { streamDecision != "direct_play" },
            subtitleDecision = resolveSubtitleDecision(subtitleStream, serverReasons),
            subtitleCodec = TranscodeCauseClassifier.normalizeSubtitleCodec(subtitleStream?.stringOrNull("Codec")),
            transcodeVideoResolution =
                ImportPlayNormalizer
                    .classifyResolution(transcoding?.intOrNull("Width"), transcoding?.intOrNull("Height"))
                    ?.takeIf { videoDecision == "transcode" },
            audioChannels = audioStream?.intOrNull("Channels")?.takeIf { it > 0 },
            transcodeAudioChannels =
                transcoding
                    ?.intOrNull("AudioChannels")
                    ?.takeIf { it > 0 && audioDecision == "transcode" },
            hdrToneMapped = hdrToneMapped,
            serverTranscodeReasons = serverReasons,
        )
    }

    private fun resolveStreamDecision(
        playMethod: String?,
        transcoding: JsonObject?,
        isVideoDirect: Boolean?,
        isAudioDirect: Boolean?,
    ): String {
        val explicitVideoDecision =
            when (isVideoDirect) {
                false -> "transcode"
                true -> "direct_stream"
                null -> null
            }
        val explicitAudioDecision =
            when (isAudioDirect) {
                false -> "transcode"
                true -> "direct_stream"
                null -> null
            }
        return ImportPlayNormalizer.resolveStreamDecision(
            primaryDecision = playMethod,
            videoDecision = explicitVideoDecision,
            audioDecision = explicitAudioDecision,
            isTranscodeHint = transcoding != null && isVideoDirect == null && isAudioDirect == null,
        )
    }

    private fun resolveTrackDecision(
        hasTrack: Boolean,
        streamDecision: String,
        isDirect: Boolean?,
    ): String? =
        when {
            !hasTrack -> null
            streamDecision == "direct_play" -> "direct_play"
            isDirect == true -> "direct_stream"
            isDirect == false -> "transcode"
            streamDecision == "direct_stream" -> "direct_stream"
            else -> "transcode"
        }

    private fun selectAudioStream(
        streams: List<JsonObject>,
        preferredIndex: Int?,
    ): JsonObject? {
        val audioStreams = streams.filter { it.stringOrNull("Type").equals("Audio", ignoreCase = true) }
        if (preferredIndex != null) {
            audioStreams.firstOrNull { it.intOrNull("Index") == preferredIndex }?.let { return it }
        }
        return audioStreams.firstOrNull { it.booleanOrNull("IsDefault") == true } ?: audioStreams.firstOrNull()
    }

    private fun selectSubtitleStream(
        streams: List<JsonObject>,
        preferredIndex: Int?,
    ): JsonObject? {
        val subStreams = streams.filter { it.stringOrNull("Type").equals("Subtitle", ignoreCase = true) }
        if (preferredIndex != null) {
            if (preferredIndex < 0) return null
            return subStreams.firstOrNull { it.intOrNull("Index") == preferredIndex }
        }
        return subStreams.firstOrNull { !it.stringOrNull("DeliveryMethod").isNullOrBlank() }
    }

    private fun resolveSubtitleDecision(
        subtitleStream: JsonObject?,
        serverReasons: List<String>,
    ): String? {
        if (subtitleStream == null) return null
        val delivery = subtitleStream.stringOrNull("DeliveryMethod")?.lowercase(Locale.ROOT)
        return when {
            delivery == "encode" || delivery == "burn" -> "burn"
            serverReasons.any { it.contains("Subtitle", ignoreCase = true) } -> "burn"
            delivery != null -> "copy"
            else -> "copy"
        }
    }

    private fun parseTranscodeReasons(transcoding: JsonObject?): List<String> {
        if (transcoding == null) return emptyList()
        val array: JsonArray? = transcoding.jsonArrayOrNull("TranscodeReasons")
        val rawTokens =
            if (array != null) {
                array.mapNotNull { (it as? JsonPrimitive)?.content?.trim() }
            } else {
                transcoding.stringOrNull("TranscodeReasons")?.split(',').orEmpty().map { it.trim() }
            }
        return rawTokens
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase(Locale.ROOT) }
    }

    private fun isHdrVideoStream(stream: JsonObject?): Boolean {
        if (stream == null) return false
        val range = stream.stringOrNull("VideoRange")?.lowercase(Locale.ROOT)
        if (range == "hdr") return true
        val rangeType = stream.stringOrNull("VideoRangeType")?.lowercase(Locale.ROOT)
        if (rangeType != null && JELLYFIN_HDR_RANGE_TOKENS.any { rangeType.contains(it) }) return true
        val transfer = stream.stringOrNull("ColorTransfer")?.lowercase(Locale.ROOT)
        return transfer != null && transfer in JELLYFIN_HDR_TRANSFER_VALUES
    }

    private fun ticksToMs(ticks: Long?): Long? = ticks?.takeIf { it >= 0L }?.let { it / TICKS_PER_MILLISECOND }
}
