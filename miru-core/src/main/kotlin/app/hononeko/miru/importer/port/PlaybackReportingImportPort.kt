package app.hononeko.miru.importer.port

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.domain.error.formatBinarySize
import arrow.core.Either
import kotlinx.serialization.Serializable
import java.nio.file.Path
import java.util.Locale

private const val PLAYBACK_REPORTING_BYTES_PER_MIB = 1024.0 * 1024.0

const val PLAYBACK_REPORTING_MAX_CHUNK_BYTES: Long = 8L * 1024L * 1024L
const val DEFAULT_PLAYBACK_REPORTING_MAX_UPLOAD_BYTES: Long = 1_073_741_824L
const val DEFAULT_PLAYBACK_REPORTING_WATCHED_THRESHOLD_PERCENT = 85
const val DEFAULT_PLAYBACK_REPORTING_BATCH_SIZE = 2_500
const val DEFAULT_PLAYBACK_REPORTING_MIN_PLAY_DURATION_SECONDS = 120
const val DEFAULT_PLAYBACK_REPORTING_TIMEZONE = "UTC"

@Serializable
enum class PlaybackReportingFormat {
    SQLITE,
    TSV,
}

@Serializable
enum class PlaybackReportingImportPhase {
    OPENING,
    READING_USERS,
    IMPORTING_HISTORY,
    DONE,
}

@Serializable
enum class PlaybackReportingImportJobStatus {
    RUNNING,
    COMPLETED,
    FAILED,
}

@Serializable
data class PlaybackReportingImportProgress(
    val phase: PlaybackReportingImportPhase,
    val rowsRead: Int = 0,
    val historyImported: Int = 0,
    val historyUpgraded: Int = 0,
    val historySkippedDuplicate: Int = 0,
    val historySkippedSemanticDuplicate: Int = 0,
    val malformedRows: Int = 0,
)

@Serializable
data class CreatePlaybackReportingUploadRequest(
    val fileName: String = "playback_reporting.db",
    val contentEncoding: String = "identity",
    val totalSizeBytes: Long? = null,
)

@Serializable
data class CreatePlaybackReportingUploadResponse(
    val uploadId: String,
    val maxChunkBytes: Long,
    val maxUncompressedBytes: Long,
    val expiresAtMs: Long,
)

@Serializable
data class PlaybackReportingUploadChunkResponse(
    val uploadId: String,
    val chunkIndex: Int,
    val receivedBytes: Long,
)

@Serializable
data class FinalizePlaybackReportingUploadResponse(
    val uploadId: String,
    val ready: Boolean,
    val uncompressedBytes: Long,
    val format: PlaybackReportingFormat,
)

@Serializable
data class RunPlaybackReportingImportRequest(
    val dryRun: Boolean = false,
    val serverId: String? = null,
    val sourceTimezone: String = DEFAULT_PLAYBACK_REPORTING_TIMEZONE,
    val upgradeSparsePlays: Boolean = true,
    val deduplicateExistingPlays: Boolean = true,
)

@Serializable
data class PlaybackReportingUserSummaryDto(
    val userId: String,
    val externalUserId: String,
    val username: String,
    val resolvedFromServer: Boolean,
    val playsRead: Int = 0,
    val playsImported: Int = 0,
    val playsUpgraded: Int = 0,
    val playsSkippedExactDuplicate: Int = 0,
    val playsSkippedSemanticDuplicate: Int = 0,
    val playsSkippedShort: Int = 0,
    val playsSkippedUnsupportedMedia: Int = 0,
    val malformedPlays: Int = 0,
)

@Serializable
data class PlaybackReportingImportReport(
    val dryRun: Boolean,
    val serverId: String,
    val format: PlaybackReportingFormat,
    val sourceTimezone: String,
    val usersDiscovered: Int,
    val usersUpserted: Int,
    val historyRowsRead: Int,
    val historyImported: Int,
    val historySkippedDuplicate: Int,
    val malformedRows: Int,
    val warnings: List<String>,
    val historyUpgraded: Int = 0,
    val historySkippedSemanticDuplicate: Int = 0,
    val historySkippedShort: Int = 0,
    val historySkippedUnsupportedMedia: Int = 0,
    val userSummaries: List<PlaybackReportingUserSummaryDto> = emptyList(),
)

@Serializable
data class PlaybackReportingImportJobResponse(
    val jobId: String,
    val uploadId: String? = null,
    val dryRun: Boolean,
    val status: PlaybackReportingImportJobStatus,
    val progress: PlaybackReportingImportProgress,
    val report: PlaybackReportingImportReport? = null,
    val error: ProblemDetails? = null,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
)

data class PlaybackReportingImportOptions(
    val dryRun: Boolean = false,
    val serverId: String? = null,
    val sourceTimezone: String = DEFAULT_PLAYBACK_REPORTING_TIMEZONE,
    val watchedThresholdPercent: Int = DEFAULT_PLAYBACK_REPORTING_WATCHED_THRESHOLD_PERCENT,
    val batchSize: Int = DEFAULT_PLAYBACK_REPORTING_BATCH_SIZE,
    val upgradeSparsePlays: Boolean = true,
    val deduplicateExistingPlays: Boolean = true,
)

/** The 413 returned when a Playback Reporting upload exceeds [maxBytes]. */
fun playbackReportingUploadTooLarge(
    maxBytes: Long,
    receivedBytes: Long? = null,
): MiruError.PayloadTooLarge {
    val limit = formatBinarySize(maxBytes)
    val received =
        if (receivedBytes != null) {
            "is about ${String.format(Locale.ROOT, "%.1f MiB", receivedBytes / PLAYBACK_REPORTING_BYTES_PER_MIB)}"
        } else {
            "is larger than $limit"
        }
    return MiruError.PayloadTooLarge(
        maxBytes = maxBytes,
        field = "file",
        message =
            "The Jellyfin Playback Reporting upload $received, which exceeds the maximum upload size of $limit. " +
                "Compress the file with gzip or import directly via 'miru import playback-reporting --file <path>'.",
    )
}

/** Port for one-shot Jellyfin Playback Reporting SQLite/TSV imports invoked by admin HTTP routes. */
interface PlaybackReportingDirectImporter {
    suspend fun import(
        file: Path,
        options: PlaybackReportingImportOptions,
        onProgress: (PlaybackReportingImportProgress) -> Unit = {},
    ): Either<MiruError, PlaybackReportingImportReport>
}

/** Port for staged chunked Jellyfin Playback Reporting uploads and asynchronous import jobs. */
interface PlaybackReportingImportJobPort {
    suspend fun createUpload(
        fileName: String,
        contentEncoding: String = "identity",
        totalSizeBytes: Long? = null,
    ): Either<MiruError, CreatePlaybackReportingUploadResponse>

    suspend fun appendChunk(
        uploadId: String,
        chunkIndex: Int,
        reader: ImportChunkReader,
        declaredLength: Long?,
    ): Either<MiruError, PlaybackReportingUploadChunkResponse>

    suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizePlaybackReportingUploadResponse>

    suspend fun deleteUpload(uploadId: String): Either<MiruError, Unit>

    suspend fun startJob(
        uploadId: String,
        dryRun: Boolean = false,
        serverId: String? = null,
        sourceTimezone: String = DEFAULT_PLAYBACK_REPORTING_TIMEZONE,
        upgradeSparsePlays: Boolean = true,
        deduplicateExistingPlays: Boolean = true,
        actorAccountId: String? = null,
    ): Either<MiruError, PlaybackReportingImportJobResponse>

    fun getJob(jobId: String): Either<MiruError, PlaybackReportingImportJobResponse>

    suspend fun cancelOrDeleteJob(jobId: String): Either<MiruError, Unit>
}
