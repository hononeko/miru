package app.hononeko.miru.adapter.dispatcharr

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.domain.IsoTimestampParser
import arrow.core.Either
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.roundToInt

private const val MACHINE_ID_HASH_HEX_LEN = 16
private const val CLIENT_HASH_HEX_LEN = 16
private const val RESOLUTION_4K_HEIGHT = 2160
private const val RESOLUTION_1440_HEIGHT = 1440
private const val RESOLUTION_1080_HEIGHT = 1080
private const val RESOLUTION_720_HEIGHT = 720
private const val RESOLUTION_480_HEIGHT = 480
private val INACTIVE_CHANNEL_STATES = setOf("stopping", "stopped", "error")
private val BUFFERING_CHANNEL_STATES = setOf("buffering", "initializing", "connecting")
private val PASSTHROUGH_PROFILE_KEYWORDS = setOf("proxy", "redirect", "passthrough", "copy", "direct", "default")
private val DIMENSION_REGEX = Regex("""(\d{3,4})\s*[xX×]\s*(\d{3,4})""")

/**
 * Pure translation functions mapping Dispatcharr proxy status, channel catalog, and EPG payloads
 * into canonical Miru domain snapshots.
 */
object DispatcharrMapper {
    private const val CHANNEL_RATING_KEY_PREFIX = "channel:"
    private const val MACHINE_ID_PREFIX = "dispatcharr-"

    /**
     * Resolves a stable `machineIdentifier` for a Dispatcharr server:
     * 1. Persisted/configured [stableMachineId] for an existing registered server (preserving server
     *    identity across `baseUrl` edits and upstream Dispatcharr upgrades that introduce
     *    `server_id` / `instance_id`, preventing duplicate `media_servers` rows and history splits).
     * 2. Upstream server-reported `server_id` / `instance_id` when present on new servers.
     * 3. Legacy deterministic origin hash ([deterministicMachineId]) for initial onboarding and
     *    backward compatibility with existing Dispatcharr installations.
     */
    fun resolveMachineId(
        upstreamInstanceId: String?,
        stableMachineId: String?,
        normalizedBaseUrl: String,
    ): String {
        val persisted = stableMachineId?.trim()?.takeIf { it.isNotEmpty() }
        if (persisted != null) {
            return persisted
        }
        val upstream = upstreamInstanceId?.trim()?.takeIf { it.isNotEmpty() }
        if (upstream != null) {
            return if (upstream.startsWith(MACHINE_ID_PREFIX)) upstream else "$MACHINE_ID_PREFIX$upstream"
        }
        return deterministicMachineId(normalizedBaseUrl)
    }

    fun deterministicMachineId(normalizedBaseUrl: String): String {
        val canonicalOrigin =
            ServerOrigin.fromHttpUrl(normalizedBaseUrl)?.toOriginString()
                ?: normalizedBaseUrl.trim().trimEnd('/').lowercase(Locale.ROOT)
        return "$MACHINE_ID_PREFIX${sha256Hex(canonicalOrigin).take(MACHINE_ID_HASH_HEX_LEN)}"
    }

    fun channelRatingKey(channelId: String): String = "$CHANNEL_RATING_KEY_PREFIX${channelId.trim()}"

    fun parseChannelIdFromRatingKey(ratingKey: String): String? {
        val trimmed = ratingKey.trim()
        if (!trimmed.startsWith(CHANNEL_RATING_KEY_PREFIX)) return null
        return trimmed.removePrefix(CHANNEL_RATING_KEY_PREFIX).trim().takeIf { it.isNotEmpty() }
    }

    fun logoArtworkPath(logoId: Int?): String? =
        logoId?.takeIf { it > 0 }?.let { "/api/channels/logos/$it/cache" }

    fun mapActiveSessions(
        status: DispatcharrProxyStatusResponseDto,
        channelsByUuid: Map<String, DispatcharrChannelDto> = emptyMap(),
        currentProgramsByUuid: Map<String, DispatcharrCurrentProgramDto> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(),
    ): List<ActiveStreamSnapshot> {
        if (status.channels.isEmpty()) return emptyList()
        val snapshots = ArrayList<ActiveStreamSnapshot>()
        for (channel in status.channels) {
            val normalizedState = channel.state?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (normalizedState in INACTIVE_CHANNEL_STATES) continue
            if (channel.clients.isEmpty()) continue

            val channelId = channel.channelId.trim()
            if (channelId.isEmpty()) continue

            val channelInfo = channelsByUuid[channelId]
            val epgProgram = currentProgramsByUuid[channelId]
            val playbackState =
                if (normalizedState in BUFFERING_CHANNEL_STATES) PlaybackState.BUFFERING else PlaybackState.PLAYING
            val media = mapChannelMedia(channelId, channel, channelInfo, epgProgram)
            val epgOffsetMs = resolveEpgOffsetMs(epgProgram, media.durationMs, nowMs)

            for (client in channel.clients) {
                val clientId = client.clientId.trim()
                if (clientId.isEmpty()) continue
                val (user, player) = mapClientIdentity(client)
                val technical = mapTechnicalInfo(channel, client)
                snapshots +=
                    ActiveStreamSnapshot(
                        sessionId = null,
                        sessionKey = "$channelId:$clientId",
                        state = playbackState,
                        viewOffsetMs = epgOffsetMs,
                        media = media,
                        user = user,
                        player = player,
                        technical = technical,
                    )
            }
        }
        return snapshots
    }

    private fun mapChannelMedia(
        channelId: String,
        channel: DispatcharrChannelStatusDto,
        channelInfo: DispatcharrChannelDto?,
        epgProgram: DispatcharrCurrentProgramDto?,
    ): StreamMedia {
        val channelName =
            channelInfo?.effectiveName?.trim()?.takeIf { it.isNotEmpty() }
                ?: channelInfo?.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: channel.channelName?.trim()?.takeIf { it.isNotEmpty() }
                ?: channel.streamName?.trim()?.takeIf { it.isNotEmpty() }
                ?: "Channel $channelId"
        val programTitle = epgProgram?.title?.trim()?.takeIf { it.isNotEmpty() }
        val title = programTitle ?: channelName
        val parentTitle =
            epgProgram?.subTitle?.trim()?.takeIf {
                it.isNotEmpty() && !it.equals(title, ignoreCase = true) && !it.equals(channelName, ignoreCase = true)
            }
        val logoId = channel.logoId ?: channelInfo?.effectiveLogoId ?: channelInfo?.logoId
        val durationMs = resolveEpgDurationMs(epgProgram)

        return StreamMedia(
            ratingKey = channelRatingKey(channelId),
            mediaType = MediaType.LIVE_TV,
            title = title,
            parentTitle = parentTitle,
            grandparentTitle = channelName,
            durationMs = durationMs,
            thumbPath = logoArtworkPath(logoId),
            librarySectionId = null,
        )
    }

    private fun mapClientIdentity(client: DispatcharrProxyClientDto): Pair<StreamUser, StreamPlayer> {
        val ip = client.ipAddress?.trim()?.takeIf { it.isNotEmpty() }
        val ua = client.userAgent?.trim()?.takeIf { it.isNotEmpty() }
        val (product, platform) = parseUserAgent(ua)
        val displayLabel = if (ip != null) "$product ($ip)" else product
        val isLocal = isLocalAddress(ip)
        val location = if (isLocal) StreamLocation.LAN else StreamLocation.WAN

        // Key anonymous viewers on normalized app/product so the users table stays bounded across
        // DHCP/IPv6/mobile IP rotations; exact client IP is preserved on StreamPlayer + playback_history.
        val viewerIdentity = ViewerIdentity.fromClientProduct(product)
        val user = StreamUser.fromIdentity(viewerIdentity)
        val player =
            StreamPlayer(
                machineIdentifier = sha256Hex("${ip.orEmpty()}|${ua.orEmpty()}").take(CLIENT_HASH_HEX_LEN),
                product = product,
                platform = platform,
                device = ip,
                title = displayLabel,
                address = ip,
                location = location,
                isLocal = isLocal,
            )
        return user to player
    }

    private fun mapTechnicalInfo(
        channel: DispatcharrChannelStatusDto,
        client: DispatcharrProxyClientDto,
    ): StreamTechnicalInfo {
        val ffmpegSpeed = parseLenientSpeed(channel.ffmpegSpeed)
        val isTranscoding = isChannelOrClientTranscoding(channel, client, ffmpegSpeed)
        val decision = if (isTranscoding) StreamDecision.TRANSCODE else StreamDecision.DIRECT_STREAM

        return StreamTechnicalInfo(
            decision = decision,
            videoDecision = decision,
            audioDecision = decision,
            videoCodec = channel.videoCodec?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
            audioCodec = channel.audioCodec?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
            videoResolution = normalizeResolution(channel.resolution),
            audioChannels = parseAudioChannels(channel.audioChannels?.contentOrNull),
            container =
                client.outputFormat?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                    ?: channel.streamType?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
            bitrateKbps = parseLenientDouble(channel.avgBitrateKbps)?.roundToInt()?.takeIf { it > 0 },
            transcodeSpeed = ffmpegSpeed?.takeIf { it > 0.0 },
        )
    }

    private fun isChannelOrClientTranscoding(
        channel: DispatcharrChannelStatusDto,
        client: DispatcharrProxyClientDto,
        ffmpegSpeed: Double?,
    ): Boolean {
        if (!client.outputProfileId?.contentOrNull.isNullOrBlank()) return true
        if (ffmpegSpeed != null && ffmpegSpeed > 0.0) {
            val profile = channel.streamProfile?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (profile.isNotEmpty() && PASSTHROUGH_PROFILE_KEYWORDS.none { profile.contains(it) }) {
                return true
            }
        }
        return false
    }

    internal fun parseUserAgent(rawUa: String?): Pair<String, String?> {
        val ua = rawUa?.trim()?.takeIf { it.isNotEmpty() } ?: return "IPTV Client" to "IPTV"
        val lower = ua.lowercase(Locale.ROOT)
        return when {
            "tivimate" in lower -> "TiviMate" to "Android TV"
            "vlc" in lower || "libvlc" in lower -> "VLC" to inferPlatform(lower)
            "kodi" in lower -> "Kodi" to inferPlatform(lower)
            "plex" in lower -> "Plex" to inferPlatform(lower)
            "jellyfin" in lower -> "Jellyfin" to inferPlatform(lower)
            "emby" in lower -> "Emby" to inferPlatform(lower)
            "infuse" in lower -> "Infuse" to "Apple TV"
            "channels" in lower -> "Channels DVR" to inferPlatform(lower)
            "smarters" in lower -> "IPTV Smarters" to inferPlatform(lower)
            "sparkle" in lower -> "Sparkle TV" to "Android TV"
            "exoplayer" in lower || "androidx.media3" in lower -> "ExoPlayer" to "Android"
            "lavf" in lower || "ffmpeg" in lower -> "FFmpeg" to "Linux"
            "mpv" in lower -> "mpv" to inferPlatform(lower)
            "chrome" in lower && "edg" !in lower -> "Chrome" to inferPlatform(lower)
            "safari" in lower && "chrome" !in lower -> "Safari" to inferPlatform(lower)
            "firefox" in lower -> "Firefox" to inferPlatform(lower)
            else -> {
                val token = ua.substringBefore('/').substringBefore(' ').trim().take(32)
                (token.ifEmpty { "IPTV Client" }) to inferPlatform(lower)
            }
        }
    }

    private fun inferPlatform(lowerUa: String): String? =
        when {
            "android tv" in lowerUa || "aft" in lowerUa -> "Android TV"
            "android" in lowerUa -> "Android"
            "appletv" in lowerUa || "tvos" in lowerUa -> "tvOS"
            "iphone" in lowerUa || "ipad" in lowerUa || "ios" in lowerUa -> "iOS"
            "macintosh" in lowerUa || "mac os" in lowerUa || "darwin" in lowerUa -> "macOS"
            "windows" in lowerUa -> "Windows"
            "linux" in lowerUa -> "Linux"
            else -> null
        }

    internal fun normalizeResolution(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val match = DIMENSION_REGEX.find(trimmed)
        val height =
            match?.groupValues?.getOrNull(2)?.toIntOrNull()
                ?: trimmed.lowercase(Locale.ROOT).removeSuffix("p").removeSuffix("i").toIntOrNull()
        return when {
            height == null -> trimmed.lowercase(Locale.ROOT)
            height >= RESOLUTION_4K_HEIGHT -> "4k"
            height >= RESOLUTION_1440_HEIGHT -> "1440p"
            height >= RESOLUTION_1080_HEIGHT -> "1080p"
            height >= RESOLUTION_720_HEIGHT -> "720p"
            height >= RESOLUTION_480_HEIGHT -> "480p"
            height > 0 -> "${height}p"
            else -> null
        }
    }

    internal fun parseAudioChannels(raw: String?): Int? {
        val cleaned =
            raw
                ?.trim()
                ?.substringBefore('(')
                ?.trim()
                ?.lowercase(Locale.ROOT)
                ?.takeIf { it.isNotEmpty() }
                ?: return null
        cleaned.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
        return when (cleaned) {
            "mono" -> 1
            "stereo", "2.0" -> 2
            "2.1" -> 3
            "quad", "4.0" -> 4
            "5.1" -> 6
            "7.1" -> 8
            else -> {
                val dotIdx = cleaned.indexOf('.')
                if (dotIdx > 0) {
                    val validMain = cleaned.substring(0, dotIdx).toIntOrNull()?.takeIf { it > 0 }
                    val validLfe = cleaned.substring(dotIdx + 1).toIntOrNull()?.takeIf { it >= 0 }
                    if (validMain != null && validLfe != null) validMain + validLfe else null
                } else {
                    null
                }
            }
        }
    }

    private fun resolveEpgDurationMs(program: DispatcharrCurrentProgramDto?): Long? {
        val startMs = parseIsoEpochMillis(program?.startTime) ?: return null
        val endMs = parseIsoEpochMillis(program?.endTime) ?: return null
        return (endMs - startMs).takeIf { it > 0L }
    }

    private fun resolveEpgOffsetMs(
        program: DispatcharrCurrentProgramDto?,
        durationMs: Long?,
        nowMs: Long,
    ): Long {
        val startMs = parseIsoEpochMillis(program?.startTime) ?: return 0L
        val dur = durationMs?.takeIf { it > 0L } ?: return 0L
        return (nowMs - startMs).coerceIn(0L, dur)
    }

    internal fun parseIsoEpochMillis(raw: String?): Long? = IsoTimestampParser.parseEpochMillis(raw)

    internal fun isLocalAddress(rawIp: String?): Boolean {
        val firstHop = rawIp?.substringBefore(',')?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val host =
            if (firstHop.startsWith("[")) {
                firstHop.substringAfter('[').substringBefore(']')
            } else if (firstHop.count { it == ':' } == 1) {
                firstHop.substringBefore(':')
            } else {
                firstHop
            }
        val literal = host.substringBefore('%').trim()
        if (literal.equals("localhost", ignoreCase = true)) return true
        val addr = Either.catch { InetAddress.ofLiteral(literal) }.getOrNull() ?: return false
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress) return true
        val bytes = addr.address
        // RFC 6598 CGNAT 100.64.0.0/10
        if (bytes.size == IPV4_BYTES && (bytes[0].toInt() and BYTE_MASK) == CGNAT_FIRST_OCTET) {
            val second = bytes[1].toInt() and BYTE_MASK
            if (second in CGNAT_SECOND_MIN..CGNAT_SECOND_MAX) return true
        }
        // RFC 4193 IPv6 ULA fc00::/7
        if (bytes.size == IPV6_BYTES && (bytes[0].toInt() and ULA_MASK) == ULA_PREFIX) {
            return true
        }
        return false
    }

    private fun sha256Hex(value: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private const val IPV4_BYTES = 4
    private const val IPV6_BYTES = 16
    private const val BYTE_MASK = 0xFF
    private const val CGNAT_FIRST_OCTET = 100
    private const val CGNAT_SECOND_MIN = 64
    private const val CGNAT_SECOND_MAX = 127
    private const val ULA_MASK = 0xFE
    private const val ULA_PREFIX = 0xFC
}

private fun parseLenientDouble(primitive: JsonPrimitive?): Double? =
    primitive?.contentOrNull?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() }

private fun parseLenientSpeed(primitive: JsonPrimitive?): Double? =
    primitive
        ?.contentOrNull
        ?.trim()
        ?.trimEnd('x', 'X')
        ?.trim()
        ?.toDoubleOrNull()
        ?.takeIf { it.isFinite() }
