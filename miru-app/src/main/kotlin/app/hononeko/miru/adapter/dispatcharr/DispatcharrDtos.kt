package app.hononeko.miru.adapter.dispatcharr

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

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
    @SerialName("stream_id") val streamId: Int? = null,
    @SerialName("stream_name") val streamName: String? = null,
    val uptime: Double? = null,
    @SerialName("started_at") val startedAt: Double? = null,
    @SerialName("avg_bitrate_kbps") val avgBitrateKbps: Double? = null,
    @SerialName("video_codec") val videoCodec: String? = null,
    val resolution: String? = null,
    @SerialName("source_fps") val sourceFps: Double? = null,
    @SerialName("ffmpeg_speed") val ffmpegSpeed: Double? = null,
    @SerialName("audio_codec") val audioCodec: String? = null,
    @SerialName("audio_channels") val audioChannels: String? = null,
    @SerialName("stream_type") val streamType: String? = null,
    @SerialName("client_count") val clientCount: Int? = null,
    val clients: List<DispatcharrProxyClientDto> = emptyList(),
)

@Serializable
data class DispatcharrProxyClientDto(
    @SerialName("client_id") val clientId: String,
    @SerialName("user_agent") val userAgent: String? = null,
    @SerialName("ip_address") val ipAddress: String? = null,
    @SerialName("connected_at") val connectedAt: Double? = null,
    @SerialName("user_id") val userId: String? = null,
    @SerialName("output_format") val outputFormat: String? = null,
    @SerialName("output_profile_id") val outputProfileId: Int? = null,
)

@Serializable
data class DispatcharrChannelDto(
    val id: Int? = null,
    val uuid: String? = null,
    val name: String? = null,
    @SerialName("effective_name") val effectiveName: String? = null,
    @SerialName("channel_number") val channelNumber: Double? = null,
    @SerialName("effective_channel_number") val effectiveChannelNumber: Double? = null,
    @SerialName("logo_id") val logoId: Int? = null,
    @SerialName("effective_logo_id") val effectiveLogoId: Int? = null,
    @SerialName("tvg_id") val tvgId: String? = null,
    @SerialName("effective_tvg_id") val effectiveTvgId: String? = null,
)

@Serializable
data class DispatcharrPaginatedChannelsDto(
    val results: List<DispatcharrChannelDto> = emptyList(),
)

@Serializable
data class DispatcharrCurrentProgramsRequestDto(
    @SerialName("channel_uuids") val channelUuids: List<String>,
)

@Serializable
data class DispatcharrCurrentProgramDto(
    val id: Long? = null,
    @SerialName("channel_uuid") val channelUuid: String? = null,
    @SerialName("tvg_id") val tvgId: String? = null,
    val title: String? = null,
    @SerialName("sub_title") val subTitle: String? = null,
    @SerialName("start_time") val startTime: String? = null,
    @SerialName("end_time") val endTime: String? = null,
)
