package app.hononeko.miru.importer.tracearr

import app.hononeko.miru.http.ProblemDetails
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

const val DEFAULT_TRACEARR_WATCHED_THRESHOLD_PERCENT = 85
const val DEFAULT_TRACEARR_BATCH_SIZE = 2_500
const val MAX_TRACEARR_IMPORT_WARNINGS = 50
val SUPPORTED_TRACEARR_SERVER_TYPES: Set<String> = setOf("plex", "jellyfin")
val SUPPORTED_TRACEARR_MEDIA_TYPES: Set<String> = setOf("movie", "episode", "track")

@Serializable
enum class TracearrImportPhase {
    CONNECTING,
    READING_USERS,
    IMPORTING_HISTORY,
    DONE,
}

@Serializable
enum class TracearrImportJobStatus {
    RUNNING,
    COMPLETED,
    FAILED,
}

@Serializable
enum class TracearrServerTargetMode {
    EXISTING_SERVER,
    CREATE_PLACEHOLDER,
}

@Serializable
data class InspectTracearrRequest(
    val baseUrl: String,
    val apiToken: String,
) {
    override fun toString(): String = "InspectTracearrRequest(baseUrl=$baseUrl, apiToken=***)"
}

@Serializable
data class TracearrDiscoveredServer(
    val tracearrServerId: String,
    val name: String,
    val serverType: String,
    val historical: Boolean = false,
    val version: String? = null,
    val supported: Boolean,
    val unsupportedReason: String? = null,
    val suggestedMiruServerId: String? = null,
)

@Serializable
data class MiruImportTargetServer(
    val id: String,
    val name: String,
    val serverType: String,
)

@Serializable
data class InspectTracearrResponse(
    val tracearrVersion: String? = null,
    val servers: List<TracearrDiscoveredServer>,
    val miruServers: List<MiruImportTargetServer>,
)

@Serializable
data class TracearrServerMappingRequest(
    val tracearrServerId: String,
    val targetMode: TracearrServerTargetMode,
    val miruServerId: String? = null,
)

@Serializable
data class StartTracearrImportRequest(
    val baseUrl: String,
    val apiToken: String,
    val dryRun: Boolean = false,
    val sinceMs: Long? = null,
    val serverMappings: List<TracearrServerMappingRequest>,
) {
    override fun toString(): String =
        "StartTracearrImportRequest(baseUrl=$baseUrl, apiToken=***, dryRun=$dryRun, " +
            "sinceMs=$sinceMs, serverMappings=$serverMappings)"
}

@Serializable
data class TracearrImportProgress(
    val phase: TracearrImportPhase,
    val serversCompleted: Int = 0,
    val serversTotal: Int = 0,
    val currentServerName: String? = null,
    val rowsRead: Int = 0,
    val historyImported: Int = 0,
    val historySkippedDuplicate: Int = 0,
    val historySkippedUnsupportedMedia: Int = 0,
    val historySkippedActive: Int = 0,
    val malformedRows: Int = 0,
    val rateLimitWaitMs: Long = 0L,
)

@Serializable
data class TracearrServerImportReport(
    val tracearrServerId: String,
    val tracearrServerName: String,
    val serverType: String,
    val miruServerId: String,
    val createdPlaceholder: Boolean,
    val usersDiscovered: Int,
    val usersUpserted: Int,
    val historyRowsRead: Int,
    val historyImported: Int,
    val historySkippedDuplicate: Int,
    val historySkippedUnsupportedMedia: Int,
    val historySkippedActive: Int,
    val malformedRows: Int,
)

@Serializable
data class TracearrImportReport(
    val dryRun: Boolean,
    val tracearrVersion: String? = null,
    val usersDiscovered: Int,
    val usersUpserted: Int,
    val historyRowsRead: Int,
    val historyImported: Int,
    val historySkippedDuplicate: Int,
    val historySkippedUnsupportedMedia: Int,
    val historySkippedActive: Int,
    val malformedRows: Int,
    val servers: List<TracearrServerImportReport>,
    val warnings: List<String>,
)

@Serializable
data class TracearrImportJobResponse(
    val jobId: String,
    val dryRun: Boolean,
    val status: TracearrImportJobStatus,
    val progress: TracearrImportProgress,
    val report: TracearrImportReport? = null,
    val error: ProblemDetails? = null,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
)

data class TracearrImportOptions(
    val dryRun: Boolean = false,
    val sinceMs: Long? = null,
    val serverMappings: List<TracearrServerMappingRequest>,
    val watchedThresholdPercent: Int? = null,
    val batchSize: Int = DEFAULT_TRACEARR_BATCH_SIZE,
)

data class TracearrInspectSnapshot(
    val tracearrVersion: String?,
    val servers: List<TracearrSourceServer>,
)

data class TracearrSourceServer(
    val id: String,
    val name: String,
    val serverType: String,
    val historical: Boolean,
    val version: String? = null,
)

data class TracearrSourceServerAccount(
    val serverId: String,
    val serverType: String,
    val serverUserId: String,
    val externalUserId: String,
    val username: String,
    val removedAt: String? = null,
)

data class TracearrSourceUserIdentity(
    val id: String,
    val username: String,
    val identityName: String? = null,
    val email: String? = null,
    val plexAccountId: String? = null,
    val accounts: List<TracearrSourceServerAccount> = emptyList(),
)

@Serializable
data class TracearrSourceVideoDetails(
    val bitrate: Int? = null,
    val framerate: String? = null,
    val dynamicRange: String? = null,
    val profile: String? = null,
    val level: String? = null,
    val colorSpace: String? = null,
    val colorDepth: Int? = null,
)

@Serializable
data class TracearrSourceAudioDetails(
    val bitrate: Int? = null,
    val channelLayout: String? = null,
    val language: String? = null,
    val sampleRate: Int? = null,
    val profile: String? = null,
    val atmos: Boolean? = null,
)

@Serializable
data class TracearrStreamVideoDetails(
    val bitrate: Int? = null,
    val width: Int? = null,
    val height: Int? = null,
    val framerate: String? = null,
    val dynamicRange: String? = null,
)

@Serializable
data class TracearrStreamAudioDetails(
    val bitrate: Int? = null,
    val channels: Int? = null,
    val language: String? = null,
)

@Serializable
data class TracearrTranscodeInfo(
    val containerDecision: String? = null,
    val sourceContainer: String? = null,
    val streamContainer: String? = null,
    val hwRequested: Boolean? = null,
    val hwDecoding: String? = null,
    val hwEncoding: String? = null,
    val reasons: List<String>? = null,
)

@Serializable
data class TracearrSubtitleInfo(
    val decision: String? = null,
    val codec: String? = null,
    val language: String? = null,
    val forced: Boolean? = null,
)

data class TracearrHistoryUserRef(
    val id: String? = null,
    val serverUserId: String? = null,
    val username: String? = null,
    val thumbUrl: String? = null,
)

data class TracearrSourceHistoryRow(
    val id: String? = null,
    val referenceId: String? = null,
    val serverId: String? = null,
    val serverType: String? = null,
    val state: String? = null,
    val mediaType: String? = null,
    val mediaTitle: String? = null,
    val showTitle: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val year: Int? = null,
    val artistName: String? = null,
    val albumName: String? = null,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val thumbPath: String? = null,
    val durationMs: Long? = null,
    val progressMs: Long? = null,
    val totalDurationMs: Long? = null,
    val percentComplete: Double? = null,
    val startedAt: String? = null,
    val stoppedAt: String? = null,
    val watched: Boolean = false,
    val device: String? = null,
    val player: String? = null,
    val product: String? = null,
    val platform: String? = null,
    val isTranscode: Boolean? = null,
    val videoDecision: String? = null,
    val audioDecision: String? = null,
    val bitrate: Int? = null,
    val resolution: String? = null,
    val sourceVideoCodec: String? = null,
    val sourceAudioCodec: String? = null,
    val sourceAudioChannels: Int? = null,
    val sourceVideoWidth: Int? = null,
    val sourceVideoHeight: Int? = null,
    val sourceVideoDetails: TracearrSourceVideoDetails? = null,
    val sourceAudioDetails: TracearrSourceAudioDetails? = null,
    val streamVideoCodec: String? = null,
    val streamAudioCodec: String? = null,
    val streamVideoDetails: TracearrStreamVideoDetails? = null,
    val streamAudioDetails: TracearrStreamAudioDetails? = null,
    val transcodeInfo: TracearrTranscodeInfo? = null,
    val subtitleInfo: TracearrSubtitleInfo? = null,
    val mediaId: String? = null,
    val ratingKey: String? = null,
    val libraryId: String? = null,
    val user: TracearrHistoryUserRef? = null,
)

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

internal fun MutableList<String>.addTracearrWarning(message: String) {
    if (size < MAX_TRACEARR_IMPORT_WARNINGS) {
        add(message)
    }
}
