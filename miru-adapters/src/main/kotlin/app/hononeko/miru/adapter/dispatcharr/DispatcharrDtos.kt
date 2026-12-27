package app.hononeko.miru.adapter.dispatcharr

import app.hononeko.miru.domain.MiruJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/**
 * Lenient JSON configuration for Dispatcharr's Django REST Framework payloads (stringified
 * `DecimalField` values such as `"channel_number": "206.0"`, numeric/string primitive variants,
 * and explicit `null` lists coerced to empty defaults).
 */
internal val DispatcharrJson: Json =
    Json(MiruJson) {
        isLenient = true
        coerceInputValues = true
    }

@Serializable
data class DispatcharrTokenRequestDto(
    val username: String,
    val password: String,
) {
    override fun toString(): String = "DispatcharrTokenRequestDto(username=$username, password=[REDACTED])"
}

@Serializable
data class DispatcharrTokenPairResponseDto(
    val access: String,
    val refresh: String? = null,
) {
    override fun toString(): String =
        "DispatcharrTokenPairResponseDto(access=[REDACTED], refresh=${if (refresh != null) "[REDACTED]" else "null"})"
}

@Serializable
data class DispatcharrTokenRefreshRequestDto(
    val refresh: String,
) {
    override fun toString(): String = "DispatcharrTokenRefreshRequestDto(refresh=[REDACTED])"
}

@Serializable
data class DispatcharrTokenRefreshResponseDto(
    val access: String,
    val refresh: String? = null,
) {
    override fun toString(): String =
        "DispatcharrTokenRefreshResponseDto(access=[REDACTED], refresh=${if (refresh != null) "[REDACTED]" else "null"})"
}

@Serializable
data class DispatcharrVersionDto(
    val version: String? = null,
    val timestamp: String? = null,
    @SerialName("server_id") val serverId: String? = null,
    @SerialName("instance_id") val instanceId: String? = null,
)

@Serializable
data class DispatcharrProxyStatusResponseDto(
    val channels: List<DispatcharrChannelStatusDto> = emptyList(),
    val count: Int? = null,
)

@Serializable
data class DispatcharrChannelStatusDto(
    @SerialName("channel_id") val channelId: String,
    @SerialName("channel_name") val channelName: String? = null,
    @SerialName("logo_id") val logoId: Int? = null,
    val state: String? = null,
    @SerialName("stream_profile") val streamProfile: String? = null,
    @SerialName("stream_id") val streamId: JsonPrimitive? = null,
    @SerialName("stream_name") val streamName: String? = null,
    val uptime: JsonPrimitive? = null,
    @SerialName("started_at") val startedAt: JsonPrimitive? = null,
    @SerialName("avg_bitrate_kbps") val avgBitrateKbps: JsonPrimitive? = null,
    @SerialName("video_codec") val videoCodec: String? = null,
    val resolution: String? = null,
    @SerialName("source_fps") val sourceFps: JsonPrimitive? = null,
    @SerialName("ffmpeg_speed") val ffmpegSpeed: JsonPrimitive? = null,
    @SerialName("audio_codec") val audioCodec: String? = null,
    @SerialName("audio_channels") val audioChannels: JsonPrimitive? = null,
    @SerialName("stream_type") val streamType: String? = null,
    @SerialName("client_count") val clientCount: JsonPrimitive? = null,
    val clients: List<DispatcharrProxyClientDto> = emptyList(),
)

@Serializable
data class DispatcharrProxyClientDto(
    @SerialName("client_id") val clientId: String,
    @SerialName("user_agent") val userAgent: String? = null,
    @SerialName("ip_address") val ipAddress: String? = null,
    @SerialName("connected_at") val connectedAt: JsonPrimitive? = null,
    @SerialName("user_id") val userId: JsonPrimitive? = null,
    @SerialName("output_format") val outputFormat: String? = null,
    @SerialName("output_profile_id") val outputProfileId: JsonPrimitive? = null,
)

@Serializable
data class DispatcharrChannelDto(
    val id: JsonPrimitive? = null,
    val uuid: String? = null,
    val name: String? = null,
    @SerialName("effective_name") val effectiveName: String? = null,
    @SerialName("channel_number") val channelNumber: JsonPrimitive? = null,
    @SerialName("effective_channel_number") val effectiveChannelNumber: JsonPrimitive? = null,
    @SerialName("logo_id") val logoId: Int? = null,
    @SerialName("effective_logo_id") val effectiveLogoId: Int? = null,
    @SerialName("tvg_id") val tvgId: String? = null,
    @SerialName("effective_tvg_id") val effectiveTvgId: String? = null,
)

@Serializable
data class DispatcharrPaginatedChannelsDto(
    val results: List<DispatcharrChannelDto> = emptyList(),
    val next: String? = null,
)

@Serializable
data class DispatcharrCurrentProgramsRequestDto(
    @SerialName("channel_uuids") val channelUuids: List<String>,
)

@Serializable
data class DispatcharrCurrentProgramDto(
    val id: JsonPrimitive? = null,
    @SerialName("channel_uuid") val channelUuid: String? = null,
    @SerialName("tvg_id") val tvgId: String? = null,
    val title: String? = null,
    @SerialName("sub_title") val subTitle: String? = null,
    @SerialName("start_time") val startTime: String? = null,
    @SerialName("end_time") val endTime: String? = null,
)

/**
 * Minimal non-secret projection of Dispatcharr's `UserSerializer` (`GET /api/accounts/users/`).
 * Intentionally omits `api_key`, `password`, and `custom_properties` (which may carry `xc_password`)
 * so upstream secrets are never materialized in memory or logged.
 */
@Serializable
data class DispatcharrUserDto(
    val id: JsonPrimitive? = null,
    val username: String? = null,
    val email: String? = null,
    @SerialName("first_name") val firstName: String? = null,
    @SerialName("last_name") val lastName: String? = null,
    @SerialName("user_level") val userLevel: JsonPrimitive? = null,
    @SerialName("is_staff") val isStaff: Boolean = false,
    @SerialName("is_superuser") val isSuperuser: Boolean = false,
)

@Serializable
data class DispatcharrPaginatedUsersDto(
    val results: List<DispatcharrUserDto> = emptyList(),
    val next: String? = null,
)

@Serializable
data class DispatcharrStopClientRequestDto(
    @SerialName("client_id") val clientId: String,
)

@Serializable
data class DispatcharrStopSessionRequestDto(
    @SerialName("session_id") val sessionId: String,
)

@Serializable
data class DispatcharrCombinedStatsResponseDto(
    val live: DispatcharrProxyStatusResponseDto? = null,
    val vod: DispatcharrVodStatsResponseDto? = null,
    val catchup: DispatcharrTimeshiftStatsResponseDto? = null,
    val timestamp: JsonPrimitive? = null,
)

@Serializable
data class DispatcharrVodStatsResponseDto(
    @SerialName("vod_connections") val vodConnections: List<DispatcharrVodContentGroupDto> = emptyList(),
    @SerialName("total_connections") val totalConnections: Int? = null,
)

@Serializable
data class DispatcharrVodContentGroupDto(
    @SerialName("content_type") val contentType: String? = null,
    @SerialName("content_uuid") val contentUuid: String? = null,
    @SerialName("content_name") val contentName: String? = null,
    @SerialName("content_metadata") val contentMetadata: DispatcharrVodMetadataDto? = null,
    @SerialName("connection_count") val connectionCount: Int? = null,
    val connections: List<DispatcharrVodConnectionDto> = emptyList(),
)

@Serializable
data class DispatcharrVodConnectionDto(
    @SerialName("content_type") val contentType: String? = null,
    @SerialName("content_uuid") val contentUuid: String? = null,
    @SerialName("content_name") val contentName: String? = null,
    @SerialName("content_metadata") val contentMetadata: DispatcharrVodMetadataDto? = null,
    @SerialName("client_id") val clientId: String = "",
    @SerialName("client_ip") val clientIp: String? = null,
    @SerialName("user_id") val userId: JsonPrimitive? = null,
    @SerialName("user_agent") val userAgent: String? = null,
    @SerialName("connected_at") val connectedAt: JsonPrimitive? = null,
    @SerialName("position_seconds") val positionSeconds: JsonPrimitive? = null,
    @SerialName("bytes_sent") val bytesSent: JsonPrimitive? = null,
    val duration: JsonPrimitive? = null,
)

@Serializable
data class DispatcharrVodMetadataDto(
    val year: JsonPrimitive? = null,
    @SerialName("series_year") val seriesYear: JsonPrimitive? = null,
    @SerialName("duration_secs") val durationSecs: JsonPrimitive? = null,
    @SerialName("series_name") val seriesName: String? = null,
    @SerialName("episode_name") val episodeName: String? = null,
    @SerialName("season_number") val seasonNumber: JsonPrimitive? = null,
    @SerialName("episode_number") val episodeNumber: JsonPrimitive? = null,
    @SerialName("tmdb_id") val tmdbId: JsonPrimitive? = null,
    @SerialName("imdb_id") val imdbId: String? = null,
    @SerialName("logo_url") val logoUrl: String? = null,
)

@Serializable
data class DispatcharrVodLogoDto(
    val id: Int,
    val name: String? = null,
    val url: String? = null,
)

@Serializable
data class DispatcharrPaginatedVodLogosDto(
    val results: List<DispatcharrVodLogoDto> = emptyList(),
    val next: String? = null,
)

@Serializable
data class DispatcharrTimeshiftStatsResponseDto(
    @SerialName("timeshift_sessions") val timeshiftSessions: List<DispatcharrTimeshiftSessionDto> = emptyList(),
    @SerialName("total_connections") val totalConnections: Int? = null,
)

@Serializable
data class DispatcharrTimeshiftSessionDto(
    @SerialName("session_id") val sessionId: String = "",
    @SerialName("channel_id") val channelId: JsonPrimitive? = null,
    @SerialName("channel_uuid") val channelUuid: String? = null,
    @SerialName("channel_name") val channelName: String? = null,
    @SerialName("logo_id") val logoId: Int? = null,
    @SerialName("programme_start") val programmeStart: String? = null,
    @SerialName("position_anchor_at") val positionAnchorAt: JsonPrimitive? = null,
    @SerialName("playback_base_secs") val playbackBaseSecs: JsonPrimitive? = null,
    val paused: Boolean = false,
    val resolution: String? = null,
    @SerialName("video_codec") val videoCodec: String? = null,
    @SerialName("audio_codec") val audioCodec: String? = null,
    @SerialName("audio_channels") val audioChannels: JsonPrimitive? = null,
    @SerialName("stream_type") val streamType: String? = null,
    val connections: List<DispatcharrTimeshiftConnectionDto> = emptyList(),
)

@Serializable
data class DispatcharrCatchupProgramRequestItemDto(
    @SerialName("session_id") val sessionId: String,
    @SerialName("channel_uuid") val channelUuid: String,
    @SerialName("programme_start") val programmeStart: String,
)

@Serializable
data class DispatcharrCatchupProgramsRequestDto(
    val sessions: List<DispatcharrCatchupProgramRequestItemDto>,
)

@Serializable
data class DispatcharrCatchupProgramDto(
    @SerialName("session_id") val sessionId: String? = null,
    @SerialName("channel_uuid") val channelUuid: String? = null,
    @SerialName("programme_start") val programmeStart: String? = null,
    val title: String? = null,
    @SerialName("sub_title") val subTitle: String? = null,
    val description: String? = null,
    @SerialName("start_time") val startTime: String? = null,
    @SerialName("end_time") val endTime: String? = null,
    @SerialName("duration_secs") val durationSecs: JsonPrimitive? = null,
)

@Serializable
data class DispatcharrCatchupProgramsResponseDto(
    val sessions: List<DispatcharrCatchupProgramDto> = emptyList(),
)

@Serializable
data class DispatcharrTimeshiftConnectionDto(
    @SerialName("client_id") val clientId: String = "",
    @SerialName("session_id") val sessionId: String? = null,
    @SerialName("ip_address") val ipAddress: String? = null,
    @SerialName("user_agent") val userAgent: String? = null,
    @SerialName("user_id") val userId: JsonPrimitive? = null,
    val username: String? = null,
    @SerialName("connected_at") val connectedAt: JsonPrimitive? = null,
    @SerialName("avg_bitrate_kbps") val avgBitrateKbps: JsonPrimitive? = null,
)
