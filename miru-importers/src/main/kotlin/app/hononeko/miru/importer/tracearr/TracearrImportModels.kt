package app.hononeko.miru.importer.tracearr

import app.hononeko.miru.importer.port.DEFAULT_TRACEARR_BATCH_SIZE
import app.hononeko.miru.importer.port.TracearrServerMappingRequest
import kotlinx.serialization.Serializable

const val MAX_TRACEARR_IMPORT_WARNINGS = 50
val SUPPORTED_TRACEARR_SERVER_TYPES: Set<String> = setOf("plex", "jellyfin")
val SUPPORTED_TRACEARR_MEDIA_TYPES: Set<String> = setOf("movie", "episode", "track")

data class TracearrImportOptions(
    val dryRun: Boolean = false,
    val sinceMs: Long? = null,
    val serverMappings: List<TracearrServerMappingRequest>,
    val watchedThresholdPercent: Int? = null,
    val batchSize: Int = DEFAULT_TRACEARR_BATCH_SIZE,
    val upgradeSparsePlays: Boolean = true,
    val deduplicateExistingPlays: Boolean = true,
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

fun MutableList<String>.addTracearrWarning(message: String) {
    if (size < MAX_TRACEARR_IMPORT_WARNINGS) {
        add(message)
    }
}
