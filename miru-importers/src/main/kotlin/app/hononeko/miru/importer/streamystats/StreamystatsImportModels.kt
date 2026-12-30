package app.hononeko.miru.importer.streamystats

internal const val STREAMYSTATS_SOURCE_NAME = "streamystats"
internal const val MAX_STREAMYSTATS_FIELD_LENGTH = 512
internal const val MAX_STREAMYSTATS_USERS = 10_000
internal const val MAX_STREAMYSTATS_IMPORT_WARNINGS = 50
internal const val MAX_STREAMYSTATS_SESSION_CHARS = 2 * 1024 * 1024
internal const val MAX_STREAMYSTATS_NESTING_DEPTH = 64
internal const val MAX_STREAMYSTATS_REASONS = 64
internal const val MAX_STREAMYSTATS_PROVIDER_IDS = 64
internal const val MAX_STREAMYSTATS_EXCLUDED_IDS = 10_000

/** Raw `exportInfo` header from a Streamystats `/api/export/[serverId]` JSON backup. */
data class StreamystatsRawExportInfo(
    val timestamp: String? = null,
    val serverName: String? = null,
    val serverId: String? = null,
    val version: String? = null,
    val exportType: String? = null,
)

/** Raw `counts` summary from a Streamystats JSON backup. */
data class StreamystatsRawCounts(
    val sessions: Long? = null,
    val hiddenRecommendations: Long? = null,
)

/** Raw `server` descriptor from a Streamystats JSON backup. */
data class StreamystatsRawServer(
    val id: String? = null,
    val name: String? = null,
    val url: String? = null,
    val version: String? = null,
    val jellyfinSystemId: String? = null,
    val excludedUserCount: Int = 0,
    val excludedLibraryCount: Int = 0,
)

/** Raw account label from `userMerges.accounts[]` (read-only; Miru never mutates or merges accounts). */
data class StreamystatsRawAccount(
    val id: String,
    val name: String? = null,
)

/** Read-only `userMerges` metadata from a Streamystats JSON backup. */
data class StreamystatsRawUserMerges(
    val retiredUsersCount: Int = 0,
    val accounts: Map<String, String> = emptyMap(),
)

/** Minimal subset of Jellyfin item JSON extracted from `sessions[].rawData`. */
data class StreamystatsRawItemData(
    val type: String? = null,
    val indexNumber: Int? = null,
    val parentIndexNumber: Int? = null,
    val productionYear: Int? = null,
    val seasonName: String? = null,
    val parentId: String? = null,
    val providerIds: Map<String, String> = emptyMap(),
)

/** Single streaming `sessions[]` entry decoded without buffering full `rawData` blobs. */
data class StreamystatsRawSession(
    val id: String? = null,
    val serverId: String? = null,
    val userId: String? = null,
    val userName: String? = null,
    val userServerId: String? = null,
    val itemId: String? = null,
    val itemName: String? = null,
    val seriesId: String? = null,
    val seriesName: String? = null,
    val seasonId: String? = null,
    val deviceId: String? = null,
    val deviceName: String? = null,
    val clientName: String? = null,
    val applicationVersion: String? = null,
    val remoteEndPoint: String? = null,
    val playDuration: Long? = null,
    val startTime: String? = null,
    val endTime: String? = null,
    val lastActivityDate: String? = null,
    val runtimeTicks: Long? = null,
    val positionTicks: Long? = null,
    val percentComplete: Double? = null,
    val completed: Boolean? = null,
    val isPaused: Boolean? = null,
    val isActive: Boolean? = null,
    val playMethod: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val resolutionWidth: Int? = null,
    val resolutionHeight: Int? = null,
    val videoBitRate: Long? = null,
    val audioBitRate: Long? = null,
    val audioChannels: Int? = null,
    val videoRangeType: String? = null,
    val isInferred: Boolean = false,
    val isTranscoded: Boolean? = null,
    val transcodingWidth: Int? = null,
    val transcodingHeight: Int? = null,
    val transcodingVideoCodec: String? = null,
    val transcodingAudioCodec: String? = null,
    val transcodingContainer: String? = null,
    val transcodingIsVideoDirect: Boolean? = null,
    val transcodingIsAudioDirect: Boolean? = null,
    val transcodingBitrate: Long? = null,
    val transcodingAudioChannels: Int? = null,
    val transcodingHardwareAccelerationType: String? = null,
    val transcodeReasons: List<String> = emptyList(),
    val rawData: StreamystatsRawItemData? = null,
)

/** Streaming envelope metadata captured as the reader scans top-level backup keys. */
data class StreamystatsBackupEnvelope(
    val exportInfo: StreamystatsRawExportInfo = StreamystatsRawExportInfo(),
    val counts: StreamystatsRawCounts = StreamystatsRawCounts(),
    val server: StreamystatsRawServer = StreamystatsRawServer(),
    val userMerges: StreamystatsRawUserMerges = StreamystatsRawUserMerges(),
    val sessionsSeen: Long = 0L,
    val hasSessionsArray: Boolean = false,
)

internal fun MutableList<String>.addStreamystatsWarning(message: String) {
    if (size < MAX_STREAMYSTATS_IMPORT_WARNINGS) {
        add(message)
    }
}

internal fun boundStreamystatsField(raw: String?): String? {
    val trimmed = raw?.trim() ?: return null
    if (trimmed.isEmpty()) return null
    return if (trimmed.length > MAX_STREAMYSTATS_FIELD_LENGTH) {
        trimmed.substring(0, MAX_STREAMYSTATS_FIELD_LENGTH)
    } else {
        trimmed
    }
}
