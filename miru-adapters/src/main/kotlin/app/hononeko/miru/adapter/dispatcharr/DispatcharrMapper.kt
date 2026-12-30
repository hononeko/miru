package app.hononeko.miru.adapter.dispatcharr

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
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
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.roundToInt

private const val MACHINE_ID_HASH_HEX_LEN = 16
private const val CLIENT_HASH_HEX_LEN = 16
private const val RESOLUTION_4K_HEIGHT = 2160
private const val RESOLUTION_1440_HEIGHT = 1440
private const val RESOLUTION_1080_HEIGHT = 1080
private const val RESOLUTION_720_HEIGHT = 720
private const val RESOLUTION_480_HEIGHT = 480
private const val ADMIN_USER_LEVEL = 10
private const val ASCII_SPACE_CODE = 0x20
private const val ASCII_DEL_CODE = 0x7F
private val INACTIVE_CHANNEL_STATES = setOf("stopping", "stopped", "error")
private val BUFFERING_CHANNEL_STATES = setOf("buffering", "initializing", "connecting")
private val PASSTHROUGH_PROFILE_KEYWORDS = setOf("proxy", "redirect", "passthrough", "copy", "direct", "default")
private val DIMENSION_REGEX = Regex("""(\d{3,4})\s*[xX×]\s*(\d{3,4})""")
private val PREVIEW_STREAM_HASH_REGEX = Regex("""^[0-9a-fA-F]{64}(?:\.p\d+)?$""")
private val PREVIEW_WORKER_SUFFIX_REGEX = Regex("""^.+\.p\d+$""")
private val SAFE_DISPATCHARR_CHANNEL_ID_REGEX = Regex("""^[A-Za-z0-9._-]+$""")
private val CATCHUP_WALL_CLOCK_REGEX =
    Regex("""^(\d{4})-(\d{2})-(\d{2})[:_ ](\d{2})[-:](\d{2})(?:[-:](\d{2}))?$""")
private const val VOD_SESSION_PREFIX = "vod:"
private const val CATCHUP_SESSION_PREFIX = "catchup:"
private const val MILLIS_PER_SECOND = 1_000L
private const val EPOCH_SECONDS_DIGITS = 10
private const val EPOCH_MILLIS_DIGITS = 13

/** Parsed target for [DispatcharrMediaServerAdapter.terminateSession]. */
sealed interface DispatcharrSessionTarget {
    data class Live(
        val channelId: String,
        val clientId: String,
    ) : DispatcharrSessionTarget

    data class Vod(
        val clientId: String,
    ) : DispatcharrSessionTarget

    data class Catchup(
        val sessionId: String,
    ) : DispatcharrSessionTarget
}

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

    fun vodLogoArtworkPath(logoId: Int?): String? =
        logoId?.takeIf { it > 0 }?.let { "/api/vod/vodlogos/$it/cache" }

    /**
     * Detects Dispatcharr web UI stream-preview worker IDs (`{64-hex-stream-hash}` or
     * `{64-hex-stream-hash}.p{m3u_profile_id}`, matching upstream `parse_preview_worker_id`)
     * that leak into `GET /proxy/ts/status` and are not real channels.
     */
    fun isPreviewWorkerId(channelId: String): Boolean {
        val trimmed = channelId.trim()
        if (trimmed.isEmpty()) return false
        return PREVIEW_STREAM_HASH_REGEX.matches(trimmed) || PREVIEW_WORKER_SUFFIX_REGEX.matches(trimmed)
    }

    internal fun normalizePositiveUserId(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = trimmed.toLongOrNull() ?: return null
        return if (parsed > 0L) parsed.toString() else null
    }

    fun encodeSessionId(
        channelId: String,
        clientId: String,
    ): String = "${channelId.trim()}:${clientId.trim()}"

    fun parseSessionId(sessionId: String): Pair<String, String>? =
        (parseSessionTarget(sessionId) as? DispatcharrSessionTarget.Live)?.let { it.channelId to it.clientId }

    fun parseSessionTarget(sessionId: String): DispatcharrSessionTarget? {
        val trimmed = sessionId.trim()
        if (trimmed.isEmpty() || trimmed.any { it.code < ASCII_SPACE_CODE || it.code == ASCII_DEL_CODE }) {
            return null
        }
        if (trimmed.startsWith(VOD_SESSION_PREFIX)) {
            val clientId = trimmed.removePrefix(VOD_SESSION_PREFIX).trim()
            return if (clientId.isNotEmpty()) DispatcharrSessionTarget.Vod(clientId = clientId) else null
        }
        if (trimmed.startsWith(CATCHUP_SESSION_PREFIX)) {
            val catchupId = trimmed.removePrefix(CATCHUP_SESSION_PREFIX).trim()
            return if (catchupId.isNotEmpty()) DispatcharrSessionTarget.Catchup(sessionId = catchupId) else null
        }
        val colonIndex = trimmed.indexOf(':')
        if (colonIndex <= 0 || colonIndex >= trimmed.lastIndex) return null
        val channelId = trimmed.substring(0, colonIndex).trim()
        val clientId = trimmed.substring(colonIndex + 1).trim()
        val isUnsafeChannel = channelId.isEmpty() || ".." in channelId || !SAFE_DISPATCHARR_CHANNEL_ID_REGEX.matches(channelId)
        if (isUnsafeChannel || isPreviewWorkerId(channelId) || clientId.isEmpty()) {
            return null
        }
        return DispatcharrSessionTarget.Live(channelId = channelId, clientId = clientId)
    }

    fun mapUser(dto: DispatcharrUserDto): MediaUser? {
        val externalId = normalizePositiveUserId(dto.id?.contentOrNull) ?: return null
        val username = dto.username?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val fullName =
            listOfNotNull(
                dto.firstName?.trim()?.takeIf { it.isNotEmpty() },
                dto.lastName?.trim()?.takeIf { it.isNotEmpty() },
            ).joinToString(" ")
        val displayName = fullName.ifEmpty { username }
        val email = dto.email?.trim()?.takeIf { it.isNotEmpty() }
        val level = dto.userLevel?.contentOrNull?.trim()?.toIntOrNull() ?: 0
        val isAdmin = level >= ADMIN_USER_LEVEL || dto.isSuperuser || dto.isStaff
        return MediaUser(
            externalId = externalId,
            username = username,
            displayName = displayName,
            email = email,
            thumbUrl = null,
            isAdmin = isAdmin,
        )
    }

    fun mapActiveSessions(
        status: DispatcharrProxyStatusResponseDto,
        channelsByUuid: Map<String, DispatcharrChannelDto> = emptyMap(),
        currentProgramsByUuid: Map<String, DispatcharrCurrentProgramDto> = emptyMap(),
        usersByExternalId: Map<String, MediaUser> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(),
    ): List<ActiveStreamSnapshot> {
        if (status.channels.isEmpty()) return emptyList()
        val snapshots = ArrayList<ActiveStreamSnapshot>()
        for (channel in status.channels) {
            val normalizedState = channel.state?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (normalizedState in INACTIVE_CHANNEL_STATES) continue
            if (channel.clients.isEmpty()) continue

            val channelId = channel.channelId.trim()
            if (channelId.isEmpty() || isPreviewWorkerId(channelId)) continue

            val channelInfo = channelsByUuid[channelId]
            val epgProgram = currentProgramsByUuid[channelId]
            val playbackState =
                if (normalizedState in BUFFERING_CHANNEL_STATES) PlaybackState.BUFFERING else PlaybackState.PLAYING
            val media = mapDispatcharrChannelMedia(channelId, channel, channelInfo, epgProgram)
            val epgOffsetMs = resolveEpgOffsetMs(epgProgram, media.durationMs, nowMs)

            for (client in channel.clients) {
                val clientId = client.clientId.trim()
                if (clientId.isEmpty()) continue
                val (user, player) =
                    buildDispatcharrClientIdentity(
                        rawIp = client.ipAddress,
                        rawUa = client.userAgent,
                        rawUserId = client.userId?.contentOrNull,
                        fallbackUsername = null,
                        usersByExternalId = usersByExternalId,
                    )
                val technical = mapDispatcharrTechnicalInfo(channel, client)
                val encodedSessionId = encodeSessionId(channelId, clientId)
                snapshots +=
                    ActiveStreamSnapshot(
                        sessionId = encodedSessionId,
                        sessionKey = encodedSessionId,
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

    fun mapVodSessions(
        vod: DispatcharrVodStatsResponseDto,
        usersByExternalId: Map<String, MediaUser> = emptyMap(),
        vodLogoIdsByUrl: Map<String, Int> = emptyMap(),
    ): List<ActiveStreamSnapshot> = mapDispatcharrVodSessions(vod, usersByExternalId, vodLogoIdsByUrl)

    fun mapCatchupSessions(
        catchup: DispatcharrTimeshiftStatsResponseDto,
        channelsByUuid: Map<String, DispatcharrChannelDto> = emptyMap(),
        usersByExternalId: Map<String, MediaUser> = emptyMap(),
        catchupProgramsBySessionId: Map<String, DispatcharrCatchupProgramDto> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(),
    ): List<ActiveStreamSnapshot> =
        mapDispatcharrCatchupSessions(
            catchup = catchup,
            channelsByUuid = channelsByUuid,
            usersByExternalId = usersByExternalId,
            catchupProgramsBySessionId = catchupProgramsBySessionId,
            nowMs = nowMs,
        )

    internal fun parseUserAgent(rawUa: String?): Pair<String, String?> = parseDispatcharrUserAgent(rawUa)

    internal fun normalizeResolution(raw: String?): String? = normalizeDispatcharrResolution(raw)

    internal fun parseAudioChannels(raw: String?): Int? = parseDispatcharrAudioChannels(raw)

    internal fun parseIsoEpochMillis(raw: String?): Long? = IsoTimestampParser.parseEpochMillis(raw)

    internal fun isLocalAddress(rawIp: String?): Boolean = isDispatcharrLocalAddress(rawIp)
}

private fun mapDispatcharrChannelMedia(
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
        ratingKey = DispatcharrMapper.channelRatingKey(channelId),
        mediaType = MediaType.LIVE_TV,
        title = title,
        parentTitle = parentTitle,
        grandparentTitle = channelName,
        durationMs = durationMs,
        thumbPath = DispatcharrMapper.logoArtworkPath(logoId),
        librarySectionId = null,
    )
}

private fun mapDispatcharrTechnicalInfo(
    channel: DispatcharrChannelStatusDto,
    client: DispatcharrProxyClientDto,
): StreamTechnicalInfo {
    val ffmpegSpeed = parseLenientSpeed(channel.ffmpegSpeed)
    val isTranscoding = isDispatcharrChannelOrClientTranscoding(channel, client, ffmpegSpeed)
    val decision = if (isTranscoding) StreamDecision.TRANSCODE else StreamDecision.DIRECT_STREAM

    return StreamTechnicalInfo(
        decision = decision,
        videoDecision = decision,
        audioDecision = decision,
        videoCodec = channel.videoCodec?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
        audioCodec = channel.audioCodec?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
        videoResolution = normalizeDispatcharrResolution(channel.resolution),
        audioChannels = parseDispatcharrAudioChannels(channel.audioChannels?.contentOrNull),
        container =
            client.outputFormat?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                ?: channel.streamType?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
        bitrateKbps = parseLenientDouble(channel.avgBitrateKbps)?.roundToInt()?.takeIf { it > 0 },
        transcodeSpeed = ffmpegSpeed?.takeIf { it > 0.0 },
    )
}

private fun isDispatcharrChannelOrClientTranscoding(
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

private fun parseDispatcharrUserAgent(rawUa: String?): Pair<String, String?> {
    val ua = rawUa?.trim()?.takeIf { it.isNotEmpty() } ?: return "IPTV Client" to "IPTV"
    val lower = ua.lowercase(Locale.ROOT)
    return when {
        "tivimate" in lower -> "TiviMate" to "Android TV"
        "vlc" in lower || "libvlc" in lower -> "VLC" to inferDispatcharrPlatform(lower)
        "kodi" in lower -> "Kodi" to inferDispatcharrPlatform(lower)
        "plex" in lower -> "Plex" to inferDispatcharrPlatform(lower)
        "jellyfin" in lower -> "Jellyfin" to inferDispatcharrPlatform(lower)
        "emby" in lower -> "Emby" to inferDispatcharrPlatform(lower)
        "infuse" in lower -> "Infuse" to "Apple TV"
        "channels" in lower -> "Channels DVR" to inferDispatcharrPlatform(lower)
        "smarters" in lower -> "IPTV Smarters" to inferDispatcharrPlatform(lower)
        "sparkle" in lower -> "Sparkle TV" to "Android TV"
        "exoplayer" in lower || "androidx.media3" in lower -> "ExoPlayer" to "Android"
        "lavf" in lower || "ffmpeg" in lower -> "FFmpeg" to "Linux"
        "mpv" in lower -> "mpv" to inferDispatcharrPlatform(lower)
        "chrome" in lower && "edg" !in lower -> "Chrome" to inferDispatcharrPlatform(lower)
        "safari" in lower && "chrome" !in lower -> "Safari" to inferDispatcharrPlatform(lower)
        "firefox" in lower -> "Firefox" to inferDispatcharrPlatform(lower)
        else -> {
            val token = ua.substringBefore('/').substringBefore(' ').trim().take(32)
            (token.ifEmpty { "IPTV Client" }) to inferDispatcharrPlatform(lower)
        }
    }
}

private fun inferDispatcharrPlatform(lowerUa: String): String? =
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

private fun normalizeDispatcharrResolution(raw: String?): String? {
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

private fun parseDispatcharrAudioChannels(raw: String?): Int? {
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
    val startMs = IsoTimestampParser.parseEpochMillis(program?.startTime) ?: return null
    val endMs = IsoTimestampParser.parseEpochMillis(program?.endTime) ?: return null
    return (endMs - startMs).takeIf { it > 0L }
}

private fun resolveEpgOffsetMs(
    program: DispatcharrCurrentProgramDto?,
    durationMs: Long?,
    nowMs: Long,
): Long {
    val startMs = IsoTimestampParser.parseEpochMillis(program?.startTime) ?: return 0L
    val dur = durationMs?.takeIf { it > 0L } ?: return 0L
    return (nowMs - startMs).coerceIn(0L, dur)
}

private fun isDispatcharrLocalAddress(rawIp: String?): Boolean {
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

private fun buildDispatcharrClientIdentity(
    rawIp: String?,
    rawUa: String?,
    rawUserId: String?,
    fallbackUsername: String?,
    usersByExternalId: Map<String, MediaUser>,
): Pair<StreamUser, StreamPlayer> {
    val ip = rawIp?.trim()?.takeIf { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
    val ua = rawUa?.trim()?.takeIf { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
    val (product, platform) = parseDispatcharrUserAgent(ua)
    val displayLabel = if (ip != null) "$product ($ip)" else product
    val isLocal = isDispatcharrLocalAddress(ip)
    val location = if (isLocal) StreamLocation.LAN else StreamLocation.WAN

    val authenticatedUserId = DispatcharrMapper.normalizePositiveUserId(rawUserId)
    val viewerIdentity =
        if (authenticatedUserId != null) {
            val cleanFallback = fallbackUsername?.trim()?.takeIf { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
            val resolvedUsername =
                usersByExternalId[authenticatedUserId]?.username
                    ?: cleanFallback
                    ?: "User $authenticatedUserId"
            ViewerIdentity.Authenticated(
                externalUserId = authenticatedUserId,
                username = resolvedUsername,
            )
        } else {
            ViewerIdentity.fromClientProduct(product)
        }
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

private fun mapDispatcharrVodSessions(
    vod: DispatcharrVodStatsResponseDto,
    usersByExternalId: Map<String, MediaUser>,
    vodLogoIdsByUrl: Map<String, Int>,
): List<ActiveStreamSnapshot> {
    if (vod.vodConnections.isEmpty()) return emptyList()
    val snapshots = ArrayList<ActiveStreamSnapshot>()
    for (group in vod.vodConnections) {
        for (conn in group.connections) {
            val clientId = conn.clientId.trim()
            if (clientId.isEmpty()) continue
            val contentType = (conn.contentType ?: group.contentType)?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val mediaType =
                when (contentType) {
                    "movie" -> MediaType.MOVIE
                    "episode" -> MediaType.EPISODE
                    else -> continue
                }
            val contentUuid =
                (conn.contentUuid ?: group.contentUuid)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
                    ?: continue
            val contentName = conn.contentName ?: group.contentName
            val meta = conn.contentMetadata ?: group.contentMetadata
            val durationMs = parseLenientDouble(meta?.durationSecs)?.let { (it * MILLIS_PER_SECOND).toLong() }?.takeIf { it > 0L }
            val positionMs = parseLenientDouble(conn.positionSeconds)?.let { (it * MILLIS_PER_SECOND).toLong() }?.coerceAtLeast(0L) ?: 0L
            val viewOffsetMs = if (durationMs != null) positionMs.coerceAtMost(durationMs) else positionMs
            val thumbPath = meta?.logoUrl?.trim()?.let(vodLogoIdsByUrl::get)?.let(DispatcharrMapper::vodLogoArtworkPath)
            val media = mapVodStreamMedia(mediaType, contentUuid, contentName, meta, durationMs, thumbPath)
            val (user, player) =
                buildDispatcharrClientIdentity(
                    rawIp = conn.clientIp,
                    rawUa = conn.userAgent,
                    rawUserId = conn.userId?.contentOrNull,
                    fallbackUsername = null,
                    usersByExternalId = usersByExternalId,
                )
            val encodedSessionId = "$VOD_SESSION_PREFIX$clientId"
            snapshots +=
                ActiveStreamSnapshot(
                    sessionId = encodedSessionId,
                    sessionKey = encodedSessionId,
                    state = PlaybackState.PLAYING,
                    viewOffsetMs = viewOffsetMs,
                    media = media,
                    user = user,
                    player = player,
                    technical = StreamTechnicalInfo(decision = StreamDecision.DIRECT_STREAM),
                )
        }
    }
    return snapshots
}

@Suppress("LongParameterList")
private fun mapVodStreamMedia(
    mediaType: MediaType,
    contentUuid: String,
    contentName: String?,
    meta: DispatcharrVodMetadataDto?,
    durationMs: Long?,
    thumbPath: String?,
): StreamMedia {
    val guids = buildVodExternalGuids(meta)
    return if (mediaType == MediaType.EPISODE) {
        val seriesName = meta?.seriesName?.trim()?.takeIf { it.isNotEmpty() }
        val episodeTitle =
            meta?.episodeName?.trim()?.takeIf { it.isNotEmpty() }
                ?: contentName?.trim()?.takeIf { it.isNotEmpty() }
                ?: "Episode $contentUuid"
        StreamMedia(
            ratingKey = "vod:episode:$contentUuid",
            mediaType = MediaType.EPISODE,
            title = episodeTitle,
            grandparentTitle = seriesName,
            parentIndex = parseLenientNonNegativeInt(meta?.seasonNumber),
            index = parseLenientNonNegativeInt(meta?.episodeNumber),
            year = parseLenientInt(meta?.seriesYear) ?: parseLenientInt(meta?.year),
            durationMs = durationMs,
            thumbPath = thumbPath,
            providerGuid = guids.firstOrNull(),
            externalGuids = guids,
        )
    } else {
        val movieTitle = contentName?.trim()?.takeIf { it.isNotEmpty() } ?: "Movie $contentUuid"
        StreamMedia(
            ratingKey = "vod:movie:$contentUuid",
            mediaType = MediaType.MOVIE,
            title = movieTitle,
            year = parseLenientInt(meta?.year),
            durationMs = durationMs,
            thumbPath = thumbPath,
            providerGuid = guids.firstOrNull(),
            externalGuids = guids,
        )
    }
}

private fun buildVodExternalGuids(meta: DispatcharrVodMetadataDto?): List<String> {
    if (meta == null) return emptyList()
    val guids = mutableListOf<String>()
    val tmdb = meta.tmdbId?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    if (tmdb != null) guids += "tmdb://$tmdb"
    val imdb = meta.imdbId?.trim()?.takeIf { it.startsWith("tt", ignoreCase = true) && it.length > 2 }
    if (imdb != null) guids += "imdb://${imdb.lowercase(Locale.ROOT)}"
    return guids
}

private fun mapDispatcharrCatchupSessions(
    catchup: DispatcharrTimeshiftStatsResponseDto,
    channelsByUuid: Map<String, DispatcharrChannelDto>,
    usersByExternalId: Map<String, MediaUser>,
    catchupProgramsBySessionId: Map<String, DispatcharrCatchupProgramDto>,
    nowMs: Long,
): List<ActiveStreamSnapshot> {
    if (catchup.timeshiftSessions.isEmpty()) return emptyList()
    val channelsById =
        channelsByUuid.values
            .mapNotNull { ch -> ch.id?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { it to ch } }
            .toMap()
    val snapshots = ArrayList<ActiveStreamSnapshot>()
    for (session in catchup.timeshiftSessions) {
        val rawSessionId = session.sessionId.trim()
        if (rawSessionId.isEmpty() || session.connections.isEmpty()) continue
        val rawChannelUuid = session.channelUuid?.trim()?.takeIf { it.isNotEmpty() }
        val fallbackChannelId = session.channelId?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val channelInfo = rawChannelUuid?.let(channelsByUuid::get) ?: fallbackChannelId?.let(channelsById::get)
        val channelKey =
            rawChannelUuid
                ?: channelInfo?.uuid?.trim()?.takeIf { it.isNotEmpty() }
                ?: fallbackChannelId
                ?: continue
        val channelName =
            channelInfo?.effectiveName?.trim()?.takeIf { it.isNotEmpty() }
                ?: channelInfo?.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: session.channelName?.trim()?.takeIf { it.isNotEmpty() }
                ?: "Channel $channelKey"
        val logoId = session.logoId ?: channelInfo?.effectiveLogoId ?: channelInfo?.logoId
        val playbackState = if (session.paused) PlaybackState.PAUSED else PlaybackState.PLAYING
        val catchupProgram = catchupProgramsBySessionId[rawSessionId]
        val durationMs = resolveCatchupDurationMs(catchupProgram)
        val viewOffsetMs = computeCatchupOffsetMs(session, catchupProgram, durationMs, nowMs)
        val media = mapCatchupStreamMedia(channelKey, channelName, logoId, catchupProgram, durationMs)
        for (conn in session.connections) {
            val connSessionId = conn.sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: rawSessionId
            val terminateId = "$CATCHUP_SESSION_PREFIX$connSessionId"
            val clientId = conn.clientId.trim().ifEmpty { connSessionId }
            val (user, player) =
                buildDispatcharrClientIdentity(
                    rawIp = conn.ipAddress,
                    rawUa = conn.userAgent,
                    rawUserId = conn.userId?.contentOrNull,
                    fallbackUsername = conn.username,
                    usersByExternalId = usersByExternalId,
                )
            val technical =
                StreamTechnicalInfo(
                    decision = StreamDecision.DIRECT_STREAM,
                    videoDecision = StreamDecision.DIRECT_STREAM,
                    audioDecision = StreamDecision.DIRECT_STREAM,
                    videoCodec = session.videoCodec?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
                    audioCodec = session.audioCodec?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
                    videoResolution = normalizeDispatcharrResolution(session.resolution),
                    audioChannels = parseDispatcharrAudioChannels(session.audioChannels?.contentOrNull),
                    container = session.streamType?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
                    bitrateKbps = parseLenientDouble(conn.avgBitrateKbps)?.roundToInt()?.takeIf { it > 0 },
                )
            snapshots +=
                ActiveStreamSnapshot(
                    sessionId = terminateId,
                    sessionKey = "$terminateId:$clientId",
                    state = playbackState,
                    viewOffsetMs = viewOffsetMs,
                    media = media,
                    user = user,
                    player = player,
                    technical = technical,
                )
        }
    }
    return snapshots
}

private fun mapCatchupStreamMedia(
    channelKey: String,
    channelName: String,
    logoId: Int?,
    program: DispatcharrCatchupProgramDto?,
    durationMs: Long?,
): StreamMedia {
    val programTitle = program?.title?.trim()?.takeIf { it.isNotEmpty() }
    val title = programTitle ?: "$channelName (Catch-up)"
    val parentTitle =
        if (programTitle != null) {
            program.subTitle?.trim()?.takeIf {
                it.isNotEmpty() && !it.equals(title, ignoreCase = true) && !it.equals(channelName, ignoreCase = true)
            } ?: "Catch-up"
        } else {
            null
        }
    return StreamMedia(
        ratingKey = DispatcharrMapper.channelRatingKey(channelKey),
        mediaType = MediaType.LIVE_TV,
        title = title,
        parentTitle = parentTitle,
        grandparentTitle = channelName,
        durationMs = durationMs,
        thumbPath = DispatcharrMapper.logoArtworkPath(logoId),
    )
}

private fun resolveCatchupDurationMs(program: DispatcharrCatchupProgramDto?): Long? {
    if (program == null) return null
    val fromSecs = parseLenientDouble(program.durationSecs)?.let { (it * MILLIS_PER_SECOND).toLong() }?.takeIf { it > 0L }
    if (fromSecs != null) return fromSecs
    val startMs = IsoTimestampParser.parseEpochMillis(program.startTime) ?: return null
    val endMs = IsoTimestampParser.parseEpochMillis(program.endTime) ?: return null
    return (endMs - startMs).takeIf { it > 0L }
}

private fun computeCatchupOffsetMs(
    session: DispatcharrTimeshiftSessionDto,
    program: DispatcharrCatchupProgramDto?,
    durationMs: Long?,
    nowMs: Long,
): Long {
    val anchorSecs = parseLenientDouble(session.positionAnchorAt)
    val elapsedSecs =
        if (!session.paused && anchorSecs != null && anchorSecs > 0.0) {
            ((nowMs / MILLIS_PER_SECOND.toDouble()) - anchorSecs).coerceAtLeast(0.0)
        } else {
            0.0
        }
    val baseSecs = parseLenientDouble(session.playbackBaseSecs)
    val positionSecs =
        if (baseSecs != null) {
            baseSecs + elapsedSecs
        } else {
            val urlStartMs = parseCatchupStartMillis(session.programmeStart) ?: return 0L
            val epgStartMs = IsoTimestampParser.parseEpochMillis(program?.startTime) ?: return 0L
            ((urlStartMs - epgStartMs) / MILLIS_PER_SECOND.toDouble()) + elapsedSecs
        }
    val rawMs = (positionSecs.coerceAtLeast(0.0) * MILLIS_PER_SECOND).toLong()
    return if (durationMs != null) rawMs.coerceIn(0L, durationMs) else rawMs
}

private fun parseCatchupStartMillis(raw: String?): Long? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (trimmed.all(Char::isDigit)) {
        return when (trimmed.length) {
            EPOCH_SECONDS_DIGITS -> trimmed.toLongOrNull()?.times(MILLIS_PER_SECOND)
            EPOCH_MILLIS_DIGITS -> trimmed.toLongOrNull()
            else -> null
        }
    }
    IsoTimestampParser.parseEpochMillis(trimmed)?.let { return it }
    val match = CATCHUP_WALL_CLOCK_REGEX.matchEntire(trimmed) ?: return null
    val year = match.groupValues[1].toIntOrNull() ?: return null
    val month = match.groupValues[2].toIntOrNull() ?: return null
    val day = match.groupValues[3].toIntOrNull() ?: return null
    val hour = match.groupValues[4].toIntOrNull() ?: return null
    val minute = match.groupValues[5].toIntOrNull() ?: return null
    val second = match.groupValues[6].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
    return Either
        .catch { LocalDateTime.of(year, month, day, hour, minute, second).toInstant(ZoneOffset.UTC).toEpochMilli() }
        .getOrNull()
        ?.takeIf { it >= Instant.EPOCH.toEpochMilli() }
}

private fun parseLenientInt(primitive: JsonPrimitive?): Int? =
    primitive?.contentOrNull?.trim()?.toIntOrNull()?.takeIf { it > 0 }

private fun parseLenientNonNegativeInt(primitive: JsonPrimitive?): Int? =
    primitive?.contentOrNull?.trim()?.toIntOrNull()?.takeIf { it >= 0 }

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
