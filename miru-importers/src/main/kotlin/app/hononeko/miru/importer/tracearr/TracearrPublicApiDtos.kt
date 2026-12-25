package app.hononeko.miru.importer.tracearr

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class TracearrPublicServersEnvelope(
    val data: List<TracearrPublicServerDto> = emptyList(),
    @SerialName("tracearr_version") val tracearrVersion: String? = null,
)

@Serializable
internal data class TracearrPublicServerDto(
    @SerialName("server_id") val serverId: String,
    @SerialName("server_name") val serverName: String,
    @SerialName("server_type") val serverType: String,
    val historical: Boolean = false,
    val version: String? = null,
)

@Serializable
internal data class TracearrCursorMeta(
    val nextCursor: String? = null,
    val pageSize: Int? = null,
)

@Serializable
internal data class TracearrPublicUsersEnvelope(
    val data: List<TracearrPublicUserDto> = emptyList(),
    val meta: TracearrCursorMeta = TracearrCursorMeta(),
)

@Serializable
internal data class TracearrPublicUserDto(
    val id: String,
    val username: String,
    @SerialName("identity_name") val identityName: String? = null,
    val email: String? = null,
    @SerialName("plex_account_id") val plexAccountId: String? = null,
    val accounts: List<TracearrPublicUserAccountDto> = emptyList(),
)

@Serializable
internal data class TracearrPublicUserAccountDto(
    @SerialName("server_id") val serverId: String,
    @SerialName("server_type") val serverType: String,
    @SerialName("server_user_id") val serverUserId: String,
    @SerialName("external_user_id") val externalUserId: String,
    val username: String,
    @SerialName("removed_at") val removedAt: String? = null,
)

@Serializable
internal data class TracearrPublicHistoryEnvelope(
    val data: List<TracearrPublicHistoryDto> = emptyList(),
    val meta: TracearrCursorMeta = TracearrCursorMeta(),
)

@Serializable
internal data class TracearrPublicHistoryUserDto(
    val id: String? = null,
    @SerialName("server_user_id") val serverUserId: String? = null,
    val username: String? = null,
    @SerialName("thumb_url") val thumbUrl: String? = null,
)

@Serializable
internal data class TracearrPublicHistoryDto(
    val id: String? = null,
    @SerialName("reference_id") val referenceId: String? = null,
    @SerialName("server_id") val serverId: String? = null,
    @SerialName("server_type") val serverType: String? = null,
    val state: String? = null,
    @SerialName("media_type") val mediaType: String? = null,
    @SerialName("media_title") val mediaTitle: String? = null,
    @SerialName("show_title") val showTitle: String? = null,
    @SerialName("season_number") val seasonNumber: Int? = null,
    @SerialName("episode_number") val episodeNumber: Int? = null,
    val year: Int? = null,
    @SerialName("artist_name") val artistName: String? = null,
    @SerialName("album_name") val albumName: String? = null,
    @SerialName("track_number") val trackNumber: Int? = null,
    @SerialName("disc_number") val discNumber: Int? = null,
    @SerialName("thumb_path") val thumbPath: String? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
    @SerialName("progress_ms") val progressMs: Long? = null,
    @SerialName("total_duration_ms") val totalDurationMs: Long? = null,
    @SerialName("percent_complete") val percentComplete: Double? = null,
    @SerialName("started_at") val startedAt: String? = null,
    @SerialName("stopped_at") val stoppedAt: String? = null,
    val watched: Boolean = false,
    val device: String? = null,
    val player: String? = null,
    val product: String? = null,
    val platform: String? = null,
    @SerialName("is_transcode") val isTranscode: Boolean? = null,
    @SerialName("video_decision") val videoDecision: String? = null,
    @SerialName("audio_decision") val audioDecision: String? = null,
    val bitrate: Int? = null,
    val resolution: String? = null,
    @SerialName("source_video_codec") val sourceVideoCodec: String? = null,
    @SerialName("source_audio_codec") val sourceAudioCodec: String? = null,
    @SerialName("source_audio_channels") val sourceAudioChannels: Int? = null,
    @SerialName("source_video_width") val sourceVideoWidth: Int? = null,
    @SerialName("source_video_height") val sourceVideoHeight: Int? = null,
    @SerialName("source_video_details") val sourceVideoDetails: TracearrSourceVideoDetails? = null,
    @SerialName("source_audio_details") val sourceAudioDetails: TracearrSourceAudioDetails? = null,
    @SerialName("stream_video_codec") val streamVideoCodec: String? = null,
    @SerialName("stream_audio_codec") val streamAudioCodec: String? = null,
    @SerialName("stream_video_details") val streamVideoDetails: TracearrStreamVideoDetails? = null,
    @SerialName("stream_audio_details") val streamAudioDetails: TracearrStreamAudioDetails? = null,
    @SerialName("transcode_info") val transcodeInfo: TracearrTranscodeInfo? = null,
    @SerialName("subtitle_info") val subtitleInfo: TracearrSubtitleInfo? = null,
    @SerialName("media_id") val mediaId: String? = null,
    @SerialName("rating_key") val ratingKey: String? = null,
    @SerialName("library_id") val libraryId: String? = null,
    val user: TracearrPublicHistoryUserDto? = null,
)
