package app.hononeko.miru.importer.playbackreporting

import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.importer.core.CanonicalImportPlayer
import app.hononeko.miru.importer.core.CanonicalImportStreamTech
import app.hononeko.miru.importer.core.ImportPlayNormalizer
import arrow.core.Either
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.util.Locale

private val HEX_DIGITS = "0123456789abcdef".toCharArray()
private const val FALLBACK_USER_PREFIX_LENGTH = 8

private val LOCAL_SPACE_DATE_FORMATTER: DateTimeFormatter =
    DateTimeFormatterBuilder()
        .appendPattern("yyyy-MM-dd HH:mm:ss")
        .optionalStart()
        .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
        .optionalEnd()
        .toFormatter(Locale.ROOT)

private val LOCAL_ISO_DATE_FORMATTER: DateTimeFormatter =
    DateTimeFormatterBuilder()
        .appendPattern("yyyy-MM-dd'T'HH:mm:ss")
        .optionalStart()
        .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
        .optionalEnd()
        .toFormatter(Locale.ROOT)

private val EPISODE_SE_WITH_TITLE_REGEX =
    Regex("""^(.+?)\s*-\s*s(\d+)\s*e(\d+)\s*-\s*(.+)$""", RegexOption.IGNORE_CASE)
private val EPISODE_X_WITH_TITLE_REGEX =
    Regex("""^(.+?)\s*-\s*(\d+)x(\d+)\s*-\s*(.+)$""", RegexOption.IGNORE_CASE)
private val EPISODE_SE_ONLY_REGEX =
    Regex("""^(.+?)\s*-\s*s(\d+)\s*e(\d+)$""", RegexOption.IGNORE_CASE)
private val EPISODE_X_ONLY_REGEX =
    Regex("""^(.+?)\s*-\s*(\d+)x(\d+)$""", RegexOption.IGNORE_CASE)

private val TRANSCODE_CODEC_SUFFIX_REGEX =
    Regex("""\(([^)]*)\)""")
private val VIDEO_CODEC_TOKEN_REGEX =
    Regex("""\bv\s*:\s*([^,\s)]+)""", RegexOption.IGNORE_CASE)
private val AUDIO_CODEC_TOKEN_REGEX =
    Regex("""\ba\s*:\s*([^,\s)]+)""", RegexOption.IGNORE_CASE)

internal data class ParsedPlaybackReportingMedia(
    val mediaType: String,
    val title: String,
    val grandparentTitle: String?,
    val parentIndex: Int?,
    val mediaIndex: Int?,
)

internal object PlaybackReportingParsers {
    /** Validates an IANA timezone identifier, defaulting blank input to UTC. */
    fun parseTimeZone(raw: String?): Either<String, ZoneId> {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return Either.Right(ZoneId.of("UTC"))
        return Either
            .catch { ZoneId.of(trimmed) }
            .mapLeft { "Invalid IANA timezone '$trimmed'" }
    }

    /** Normalizes Jellyfin user and item GUIDs by trimming, removing hyphens, and lowercasing. */
    fun normalizeJellyfinId(raw: String?): String? {
        val cleaned =
            raw
                ?.trim()
                ?.replace("-", "")
                ?.lowercase(Locale.ROOT)
                ?.takeIf { it.isNotEmpty() }
                ?: return null
        return boundedText(cleaned)
    }

    fun boundedText(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (trimmed.length > MAX_PLAYBACK_REPORTING_FIELD_LENGTH) {
            trimmed.substring(0, MAX_PLAYBACK_REPORTING_FIELD_LENGTH)
        } else {
            trimmed
        }
    }

    fun fallbackUsername(normalizedUserId: String): String =
        "jellyfin-user-${normalizedUserId.take(FALLBACK_USER_PREFIX_LENGTH)}"

    /**
     * Parses Playback Reporting Plugin `DateCreated` (local start time without offset, optional
     * fractional seconds, or ISO-8601 with `T`/offset) into epoch milliseconds.
     */
    fun parseDateCreatedToEpochMs(
        raw: String?,
        zoneId: ZoneId,
    ): Long? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val instant =
            Either.catch { OffsetDateTime.parse(trimmed).toInstant() }.getOrNull()
                ?: Either.catch { Instant.parse(trimmed) }.getOrNull()
                ?: Either
                    .catch { LocalDateTime.parse(trimmed, LOCAL_SPACE_DATE_FORMATTER).atZone(zoneId).toInstant() }
                    .getOrNull()
                ?: Either
                    .catch { LocalDateTime.parse(trimmed, LOCAL_ISO_DATE_FORMATTER).atZone(zoneId).toInstant() }
                    .getOrNull()
                ?: return null
        val epochMs = instant.toEpochMilli()
        return epochMs.takeIf { it > 0L }
    }

    /** Parses `PlaybackMethod` including optional `(v:<codec> a:<codec>)` transcode detail suffixes. */
    fun parsePlaybackMethod(raw: String?): CanonicalImportStreamTech {
        val cleaned = boundedText(raw) ?: return CanonicalImportStreamTech()
        val parenMatch = TRANSCODE_CODEC_SUFFIX_REGEX.find(cleaned)
        val leadingToken =
            (if (parenMatch != null) cleaned.substring(0, parenMatch.range.first) else cleaned)
                .trim()
                .ifEmpty { "DirectPlay" }
        val suffix = parenMatch?.groupValues?.getOrNull(1).orEmpty()

        val rawVideoToken = VIDEO_CODEC_TOKEN_REGEX.find(suffix)?.groupValues?.getOrNull(1)
        val rawAudioToken = AUDIO_CODEC_TOKEN_REGEX.find(suffix)?.groupValues?.getOrNull(1)

        val (videoDecision, transcodeVideoCodec) = parseStreamTrackToken(rawVideoToken)
        val (audioDecision, transcodeAudioCodec) = parseStreamTrackToken(rawAudioToken)

        val resolvedDecision =
            ImportPlayNormalizer.resolveStreamDecision(
                primaryDecision = leadingToken,
                videoDecision = videoDecision,
                audioDecision = audioDecision,
            )

        val finalVideoDecision =
            videoDecision
                ?: when (resolvedDecision) {
                    "direct_play" -> "direct_play"
                    "direct_stream" -> "direct_stream"
                    else -> null
                }
        val finalAudioDecision =
            audioDecision
                ?: when (resolvedDecision) {
                    "direct_play" -> "direct_play"
                    "direct_stream" -> "direct_stream"
                    else -> null
                }

        return CanonicalImportStreamTech(
            streamDecision = resolvedDecision,
            videoDecision = finalVideoDecision,
            audioDecision = finalAudioDecision,
            transcodeVideoCodec = transcodeVideoCodec,
            transcodeAudioCodec = transcodeAudioCodec,
        )
    }

    private fun parseStreamTrackToken(rawToken: String?): Pair<String?, String?> {
        val token = rawToken?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null to null
        return if (token == "direct") {
            "direct_play" to null
        } else {
            "transcode" to ImportPlayNormalizer.knownCodec(token, lowercase = true)
        }
    }

    /**
     * Maps Playback Reporting `ItemType` to Miru canonical media types and parses episode labels
     * (`Series Name - s01e02 - Episode Title`, `Series Name - 1x02 - Title`) when present.
     */
    fun parseMediaMetadata(
        itemType: String?,
        itemName: String?,
    ): ParsedPlaybackReportingMedia {
        val normalizedType = mapItemType(itemType)
        val safeName = boundedText(itemName).orEmpty()
        if (normalizedType == "episode" && safeName.isNotEmpty()) {
            parseEpisodeName(safeName)?.let { return it }
        }
        return ParsedPlaybackReportingMedia(
            mediaType = normalizedType,
            title = safeName,
            grandparentTitle = null,
            parentIndex = null,
            mediaIndex = null,
        )
    }

    private fun mapItemType(raw: String?): String {
        val norm = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when (norm) {
            "movie" -> "movie"
            "episode" -> "episode"
            "audio", "track" -> "track"
            "video" -> "clip"
            "tvchannel", "livetv", "live_tv" -> "live_tv"
            "" -> "unknown"
            else -> norm
        }
    }

    private fun parseEpisodeName(raw: String): ParsedPlaybackReportingMedia? {
        val withTitle =
            EPISODE_SE_WITH_TITLE_REGEX.matchEntire(raw)
                ?: EPISODE_X_WITH_TITLE_REGEX.matchEntire(raw)
        if (withTitle != null) {
            val series = withTitle.groupValues[1].trim().takeIf { it.isNotEmpty() }
            val season = withTitle.groupValues[2].toIntOrNull()
            val episode = withTitle.groupValues[3].toIntOrNull()
            val title = withTitle.groupValues[4].trim().takeIf { it.isNotEmpty() } ?: raw
            return ParsedPlaybackReportingMedia(
                mediaType = "episode",
                title = title,
                grandparentTitle = series,
                parentIndex = season,
                mediaIndex = episode,
            )
        }
        val withoutTitle =
            EPISODE_SE_ONLY_REGEX.matchEntire(raw)
                ?: EPISODE_X_ONLY_REGEX.matchEntire(raw)
        if (withoutTitle != null) {
            val series = withoutTitle.groupValues[1].trim().takeIf { it.isNotEmpty() }
            val season = withoutTitle.groupValues[2].toIntOrNull()
            val episode = withoutTitle.groupValues[3].toIntOrNull()
            return ParsedPlaybackReportingMedia(
                mediaType = "episode",
                title = raw,
                grandparentTitle = series,
                parentIndex = season,
                mediaIndex = episode,
            )
        }
        return null
    }

    fun parsePlayer(
        clientName: String?,
        deviceName: String?,
    ): CanonicalImportPlayer {
        val product = boundedText(clientName)
        val device = boundedText(deviceName)
        val platform = PlayerPlatformNormalizer.resolvePlatform(platform = null, product = product, device = device)
        return CanonicalImportPlayer(
            playerName = device,
            playerPlatform = platform,
            playerProduct = product,
        )
    }

    fun computeBaseSourcePlayId(
        rawDateCreated: String,
        normalizedUserId: String,
        normalizedItemId: String,
        playDurationSec: Long,
    ): String {
        val payload = "${rawDateCreated.trim()}|$normalizedUserId|$normalizedItemId|$playDurationSec"
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        val hex = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = HEX_DIGITS[v ushr 4]
            hex[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
        }
        return String(hex)
    }

    fun withOccurrenceSuffix(
        baseHash: String,
        occurrenceIndex: Int,
    ): String = if (occurrenceIndex <= 0) baseHash else "$baseHash:$occurrenceIndex"
}
