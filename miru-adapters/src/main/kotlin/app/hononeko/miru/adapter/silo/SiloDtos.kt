package app.hononeko.miru.adapter.silo

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class SiloServerIdentityDto(
    @SerialName("server_id") val serverId: String = "",
)

@Serializable
data class SiloSystemInfoDto(
    @SerialName("server_version") val serverVersion: String = "",
    @SerialName("api_major") val apiMajor: Int = 2,
)

@Serializable
data class SiloBrandingDto(
    @SerialName("server_name") val serverName: String = "",
)

@Serializable
data class SiloServerStatusDto(
    @SerialName("started_at") val startedAt: String? = null,
)

@Serializable
data class SiloPageInfoDto(
    @SerialName("has_more") val hasMore: Boolean = false,
    @SerialName("next_cursor") val nextCursor: String? = null,
)

@Serializable
data class SiloSessionCollectionDto(
    val items: List<SiloAdminSessionDto> = emptyList(),
    val page: SiloPageInfoDto? = null,
)

@Serializable
data class SiloSessionSubtitleDto(
    @SerialName("track_id") val trackId: String? = null,
    val language: String? = null,
    val codec: String? = null,
    val format: String? = null,
    val source: String? = null,
    val delivery: String? = null,
    val forced: Boolean = false,
    @SerialName("hearing_impaired") val hearingImpaired: Boolean = false,
)

@Serializable
data class SiloAdminSessionDto(
    @SerialName("session_id") val sessionId: String = "",
    @SerialName("user_id") val userId: String = "",
    val username: String = "",
    @SerialName("profile_id") val profileId: String = "",
    @SerialName("profile_name") val profileName: String? = null,
    @SerialName("media_file_id") val mediaFileId: String = "",
    @SerialName("media_item_id") val mediaItemId: String? = null,
    @SerialName("media_title") val mediaTitle: String = "",
    @SerialName("media_type") val mediaType: String = "",
    @SerialName("series_title") val seriesTitle: String? = null,
    @SerialName("season_number") val seasonNumber: Int? = null,
    @SerialName("episode_number") val episodeNumber: Int? = null,
    @SerialName("poster_url") val posterUrl: String? = null,
    @SerialName("play_method") val playMethod: String = "",
    @SerialName("effective_play_method") val effectivePlayMethod: String? = null,
    @SerialName("video_decision") val videoDecision: String? = null,
    @SerialName("audio_decision") val audioDecision: String? = null,
    @SerialName("transcode_audio") val transcodeAudio: Boolean = false,
    @SerialName("transcode_hw_accel") val transcodeHwAccel: String? = null,
    @SerialName("tone_map_mode") val toneMapMode: String? = null,
    @SerialName("adaptation_reasons") val adaptationReasons: List<String>? = null,
    @SerialName("source_video_codec") val sourceVideoCodec: String? = null,
    @SerialName("target_video_codec") val targetVideoCodec: String? = null,
    @SerialName("source_audio_codec") val sourceAudioCodec: String? = null,
    @SerialName("target_audio_codec") val targetAudioCodec: String? = null,
    @SerialName("source_audio_channels") val sourceAudioChannels: Int? = null,
    @SerialName("target_audio_channels") val targetAudioChannels: Int? = null,
    @SerialName("source_container") val sourceContainer: String? = null,
    @SerialName("output_container") val outputContainer: String? = null,
    @SerialName("source_video_resolution") val sourceVideoResolution: String? = null,
    @SerialName("source_video_height") val sourceVideoHeight: Int? = null,
    @SerialName("target_resolution") val targetResolution: String? = null,
    @SerialName("stream_bitrate_kbps") val streamBitrateKbps: Int? = null,
    @SerialName("target_bitrate_kbps") val targetBitrateKbps: Int? = null,
    @SerialName("source_bitrate_kbps") val sourceBitrateKbps: Int? = null,
    val subtitle: SiloSessionSubtitleDto? = null,
    @SerialName("file_duration") val fileDuration: Double? = null,
    @SerialName("position_seconds") val positionSeconds: Double = 0.0,
    @SerialName("is_paused") val isPaused: Boolean = false,
    @SerialName("stream_location") val streamLocation: String = "",
    @SerialName("client_name") val clientName: String? = null,
    @SerialName("client_label") val clientLabel: String? = null,
    @SerialName("client_label_full") val clientLabelFull: String? = null,
    @SerialName("client_ip") val clientIp: String? = null,
    @SerialName("device_id") val deviceId: String? = null,
    @SerialName("device_platform") val devicePlatform: String? = null,
    @SerialName("lifecycle_seq") val lifecycleSeq: Long? = null,
)

@Serializable
data class SiloTerminateSessionRequestDto(
    val reason: String? = null,
)

@Serializable
data class SiloUserCollectionDto(
    val items: List<SiloAdminUserDto> = emptyList(),
    val page: SiloPageInfoDto? = null,
)

@Serializable
data class SiloEffectivePolicyDto(
    @SerialName("library_ids") val libraryIds: List<String>? = null,
)

@Serializable
data class SiloAdminUserDto(
    val id: String = "",
    val username: String = "",
    val email: String? = null,
    val role: String = "user",
    val enabled: Boolean = true,
    @SerialName("library_ids") val libraryIds: List<String>? = null,
    @SerialName("effective_policy") val effectivePolicy: SiloEffectivePolicyDto? = null,
)

@Serializable
data class SiloProfileCollectionDto(
    val items: List<SiloAccountProfileDto> = emptyList(),
    val page: SiloPageInfoDto? = null,
)

@Serializable
data class SiloAccountProfileDto(
    val id: String = "",
    val name: String = "",
    @SerialName("is_primary") val isPrimary: Boolean = false,
    @SerialName("avatar_url") val avatarUrl: String? = null,
)

@Serializable
data class SiloLibraryCollectionDto(
    val items: List<SiloLibraryDto> = emptyList(),
    val page: SiloPageInfoDto? = null,
)

@Serializable
data class SiloLibraryDto(
    val id: String = "",
    val name: String = "",
    val type: String = "",
    val enabled: Boolean = true,
)

@Serializable
data class SiloLibraryInsightsDto(
    val libraries: List<SiloLibraryCoverageDto> = emptyList(),
)

@Serializable
data class SiloLibraryCoverageDto(
    @SerialName("library_id") val libraryId: String = "",
    val name: String = "",
    val titles: Int = 0,
)

@Serializable
data class SiloCatalogItemCollectionDto(
    val items: List<SiloAdminCatalogItemDto> = emptyList(),
    val page: SiloPageInfoDto? = null,
)

@Serializable
data class SiloCatalogCastCreditDto(
    val name: String = "",
    val character: String? = null,
    val order: Int? = null,
)

@Serializable
data class SiloCatalogCrewCreditDto(
    val name: String = "",
    val job: String? = null,
)

@Serializable
data class SiloCatalogVersionDto(
    @SerialName("file_id") val fileId: String = "",
    @SerialName("library_id") val libraryId: String = "",
    val resolution: String? = null,
    @SerialName("codec_video") val codecVideo: String? = null,
    @SerialName("dynamic_range") val dynamicRange: String? = null,
    @SerialName("codec_audio") val codecAudio: String? = null,
    @SerialName("audio_channels") val audioChannels: Int? = null,
    val container: String? = null,
    @SerialName("bitrate_kbps") val bitrateKbps: Int? = null,
    @SerialName("file_size") val fileSize: Long = 0L,
)

@Serializable
data class SiloAdminCatalogItemDto(
    @SerialName("content_id") val contentId: String = "",
    val type: String = "",
    val title: String = "",
    val year: Int? = null,
    @SerialName("added_at") val addedAt: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("first_air_date") val firstAirDate: String? = null,
    @SerialName("air_date") val airDate: String? = null,
    @SerialName("content_rating") val contentRating: String? = null,
    val genres: List<String>? = null,
    val studios: List<String>? = null,
    val networks: List<String>? = null,
    val cast: List<SiloCatalogCastCreditDto>? = null,
    val crew: List<SiloCatalogCrewCreditDto>? = null,
    @SerialName("library_ids") val libraryIds: List<String>? = null,
    @SerialName("poster_url") val posterUrl: String? = null,
    @SerialName("series_id") val seriesId: String? = null,
    @SerialName("series_title") val seriesTitle: String? = null,
    @SerialName("season_number") val seasonNumber: Int? = null,
    @SerialName("episode_number") val episodeNumber: Int? = null,
    @SerialName("tmdb_id") val tmdbId: String? = null,
    @SerialName("tvdb_id") val tvdbId: String? = null,
    @SerialName("imdb_id") val imdbId: String? = null,
    val versions: List<SiloCatalogVersionDto>? = null,
)

@Serializable
data class SiloEventsSocketTicketDto(
    val ticket: String = "",
    @SerialName("expires_in") val expiresIn: Long = 0L,
    @SerialName("max_connection_seconds") val maxConnectionSeconds: Long = 0L,
    val protocol: String = "",
)

@Serializable
data class SiloWsInboundFrame(
    val type: String? = null,
    val channel: String? = null,
    val event: String? = null,
    @SerialName("event_id") val eventId: String? = null,
    @SerialName("required_action") val requiredAction: String? = null,
    val data: JsonElement? = null,
    val code: String? = null,
    val message: String? = null,
)

@Serializable
data class SiloWsSubscribeFrame(
    val type: String = "subscribe",
    val channels: List<String>,
)

@Serializable
data class SiloWsSessionLifecycleDataDto(
    @SerialName("session_id") val sessionId: String? = null,
    val seq: Long? = null,
    val state: String? = null,
    val session: SiloAdminSessionDto? = null,
    val history: SiloWsStoppedHistoryDto? = null,
)

@Serializable
data class SiloWsStoppedHistoryDto(
    @SerialName("media_item_id") val mediaItemId: String? = null,
    @SerialName("media_file_id") val mediaFileId: String? = null,
    @SerialName("position_seconds") val positionSeconds: Double? = null,
)

@Serializable
data class SiloWsCatalogItemChangedDto(
    @SerialName("library_id") val libraryId: String? = null,
    @SerialName("content_id") val contentId: String? = null,
    val change: String? = null,
)

@Serializable
data class SiloPlaybackHistoryCollectionDto(
    val items: List<SiloAdminPlaybackHistoryEntryDto> = emptyList(),
    val page: SiloPageInfoDto? = null,
)

@Serializable
data class SiloAdminPlaybackHistoryEntryDto(
    @SerialName("session_id") val sessionId: String = "",
    @SerialName("user_id") val userId: String = "",
    val username: String = "",
    @SerialName("profile_id") val profileId: String = "",
    @SerialName("profile_name") val profileName: String? = null,
    @SerialName("media_item_id") val mediaItemId: String? = null,
    @SerialName("media_file_id") val mediaFileId: String = "",
    @SerialName("media_title") val mediaTitle: String = "",
    @SerialName("media_type") val mediaType: String = "",
    @SerialName("play_method") val playMethod: String = "",
    @SerialName("started_at") val startedAt: String? = null,
    @SerialName("ended_at") val endedAt: String? = null,
    @SerialName("end_position_seconds") val endPositionSeconds: Double = 0.0,
    @SerialName("duration_seconds") val durationSeconds: Double? = null,
    val completed: Boolean? = null,
    @SerialName("played_seconds") val playedSeconds: Double? = null,
    @SerialName("series_title") val seriesTitle: String? = null,
    @SerialName("season_number") val seasonNumber: Int? = null,
    @SerialName("episode_number") val episodeNumber: Int? = null,
    val measured: Boolean = false,
    @SerialName("start_position_seconds") val startPositionSeconds: Double? = null,
    @SerialName("paused_seconds") val pausedSeconds: Double? = null,
    @SerialName("client_ip") val clientIp: String? = null,
    @SerialName("device_id") val deviceId: String? = null,
    @SerialName("device_platform") val devicePlatform: String? = null,
    @SerialName("client_name") val clientName: String? = null,
    @SerialName("client_version") val clientVersion: String? = null,
    @SerialName("video_decision") val videoDecision: String? = null,
    @SerialName("audio_decision") val audioDecision: String? = null,
    @SerialName("end_reason") val endReason: String? = null,
    val subtitle: SiloSessionSubtitleDto? = null,
    @SerialName("route_facts_recorded") val routeFactsRecorded: Boolean = false,
    @SerialName("target_video_codec") val targetVideoCodec: String? = null,
    @SerialName("target_resolution") val targetResolution: String? = null,
    @SerialName("target_audio_codec") val targetAudioCodec: String? = null,
    @SerialName("target_audio_channels") val targetAudioChannels: Int? = null,
    @SerialName("output_container") val outputContainer: String? = null,
    @SerialName("target_bitrate_kbps") val targetBitrateKbps: Int? = null,
    @SerialName("transcode_hw_accel") val transcodeHwAccel: String? = null,
    @SerialName("tone_map_mode") val toneMapMode: String? = null,
    @SerialName("adaptation_reasons") val adaptationReasons: List<String>? = null,
    @SerialName("stream_location") val streamLocation: String? = null,
    @SerialName("source_video_codec") val sourceVideoCodec: String? = null,
    @SerialName("source_resolution") val sourceResolution: String? = null,
    @SerialName("source_audio_codec") val sourceAudioCodec: String? = null,
    @SerialName("source_audio_channels") val sourceAudioChannels: Int? = null,
    @SerialName("source_container") val sourceContainer: String? = null,
    @SerialName("source_bitrate_kbps") val sourceBitrateKbps: Int? = null,
    @SerialName("source_hdr") val sourceHdr: Boolean? = null,
    @SerialName("library_id") val libraryId: String? = null,
    @SerialName("library_name") val libraryName: String? = null,
)

@Serializable
data class SiloPlaybackHistoryCapabilitiesDto(
    val available: Boolean = false,
    @SerialName("watch_measurement") val watchMeasurement: Boolean = false,
    @SerialName("route_facts") val routeFacts: Boolean = false,
)
