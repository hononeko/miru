package app.hononeko.miru.importer.port

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.domain.error.formatBinarySize
import arrow.core.Either
import kotlinx.serialization.Serializable
import java.nio.file.Path
import java.util.Locale

private const val STREAMYSTATS_BYTES_PER_MIB = 1024.0 * 1024.0

const val STREAMYSTATS_MAX_CHUNK_BYTES: Long = 8L * 1024L * 1024L
const val DEFAULT_STREAMYSTATS_WATCHED_THRESHOLD_PERCENT = 85
const val DEFAULT_STREAMYSTATS_BATCH_SIZE = 2_500
const val DEFAULT_STREAMYSTATS_MAX_UPLOAD_BYTES: Long = 1024L * 1024L * 1024L

@Serializable
enum class StreamystatsImportPhase {
    OPENING,
    INSPECTING,
    READING_USERS,
    IMPORTING_HISTORY,
    DONE,
}

@Serializable
enum class StreamystatsImportJobStatus {
    RUNNING,
    COMPLETED,
    FAILED,
}

@Serializable
data class CreateStreamystatsUploadRequest(
    val fileName: String = "streamystats-backup.json",
    val contentEncoding: String = "identity",
    val totalSizeBytes: Long? = null,
)

@Serializable
data class CreateStreamystatsUploadResponse(
    val uploadId: String,
    val maxChunkBytes: Long,
    val maxUncompressedBytes: Long,
    val expiresAtMs: Long,
)

@Serializable
data class StreamystatsUploadChunkResponse(
    val uploadId: String,
    val chunkIndex: Int,
    val receivedBytes: Long,
)

@Serializable
data class FinalizeStreamystatsUploadResponse(
    val uploadId: String,
    val ready: Boolean,
    val uncompressedBytes: Long,
)

@Serializable
data class StreamystatsExportInfoDto(
    val timestamp: String? = null,
    val serverName: String? = null,
    val serverId: String? = null,
    val version: String? = null,
    val exportType: String? = null,
)

@Serializable
data class StreamystatsSourceServerDto(
    val id: String? = null,
    val name: String? = null,
    val version: String? = null,
    val jellyfinSystemId: String? = null,
    val excludedUserCount: Int = 0,
    val excludedLibraryCount: Int = 0,
)

@Serializable
data class StreamystatsInspectResponse(
    val exportInfo: StreamystatsExportInfoDto,
    val server: StreamystatsSourceServerDto,
    val totalSessionsReported: Long? = null,
    val totalSessionsScanned: Long = 0L,
    val inferredPlayCount: Long = 0L,
    val activeZeroDurationSkipped: Long = 0L,
    val userCount: Int = 0,
    val retiredMergedUsersCount: Int = 0,
    val suggestedMiruServerId: String? = null,
    val miruServers: List<MiruImportTargetServer> = emptyList(),
    val warnings: List<String> = emptyList(),
)

@Serializable
data class RunStreamystatsImportRequest(
    val dryRun: Boolean = false,
    val serverId: String? = null,
    val includeInferred: Boolean = false,
    val upgradeSparsePlays: Boolean = true,
    val deduplicateExistingPlays: Boolean = true,
)

data class StreamystatsImportOptions(
    val dryRun: Boolean = false,
    val serverId: String? = null,
    val includeInferred: Boolean = false,
    val watchedThresholdPercent: Int = DEFAULT_STREAMYSTATS_WATCHED_THRESHOLD_PERCENT,
    val batchSize: Int = DEFAULT_STREAMYSTATS_BATCH_SIZE,
    val upgradeSparsePlays: Boolean = true,
    val deduplicateExistingPlays: Boolean = true,
)

@Serializable
data class StreamystatsImportProgress(
    val phase: StreamystatsImportPhase,
    val rowsRead: Int = 0,
    val totalRows: Int? = null,
    val historyImported: Int = 0,
    val historyUpgraded: Int = 0,
    val historySkippedDuplicate: Int = 0,
    val historySkippedSemanticDuplicate: Int = 0,
    val inferredPlaysSkipped: Int = 0,
    val activeZeroDurationSkipped: Int = 0,
    val malformedRows: Int = 0,
)

@Serializable
data class StreamystatsImportUserSummary(
    val userId: String,
    val externalUserId: String,
    val username: String,
    val linkedAccountId: String? = null,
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
data class StreamystatsImportReport(
    val dryRun: Boolean,
    val serverId: String,
    val sourceServerId: String? = null,
    val sourceServerName: String? = null,
    val jellyfinSystemId: String? = null,
    val suggestedMiruServerId: String? = null,
    val exportVersion: String? = null,
    val usersDiscovered: Int,
    val usersUpserted: Int,
    val retiredMergedUsersCount: Int = 0,
    val historyRowsRead: Int,
    val historyImported: Int,
    val historyUpgraded: Int = 0,
    val historySkippedDuplicate: Int,
    val historySkippedSemanticDuplicate: Int = 0,
    val historySkippedShort: Int = 0,
    val historySkippedUnsupportedMedia: Int = 0,
    val inferredPlaysCount: Int = 0,
    val inferredPlaysSkipped: Int = 0,
    val inferredPlaysEmitted: Int = 0,
    val activeZeroDurationSkipped: Int = 0,
    val malformedRows: Int,
    val userSummaries: List<StreamystatsImportUserSummary> = emptyList(),
    val warnings: List<String> = emptyList(),
)

@Serializable
data class StreamystatsImportJobResponse(
    val jobId: String,
    val uploadId: String,
    val dryRun: Boolean,
    val status: StreamystatsImportJobStatus,
    val progress: StreamystatsImportProgress,
    val report: StreamystatsImportReport? = null,
    val error: ProblemDetails? = null,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
)

/** The 413 returned when a Streamystats backup upload exceeds [maxBytes]. */
fun streamystatsUploadTooLarge(
    maxBytes: Long,
    receivedBytes: Long? = null,
): MiruError.PayloadTooLarge {
    val limit = formatBinarySize(maxBytes)
    val received =
        if (receivedBytes != null) {
            "is about ${String.format(Locale.ROOT, "%.1f MiB", receivedBytes / STREAMYSTATS_BYTES_PER_MIB)}"
        } else {
            "is larger than $limit"
        }
    return MiruError.PayloadTooLarge(
        maxBytes = maxBytes,
        field = "file",
        message =
            "The Streamystats backup upload $received, which exceeds the maximum upload size of $limit. " +
                "Compress the export with gzip (.json.gz) or import it directly with 'miru import streamystats --file'.",
    )
}

/** Port for one-shot Streamystats backup JSON imports invoked by admin HTTP routes and CLI. */
interface StreamystatsDirectImporter {
    suspend fun inspect(file: Path): Either<MiruError, StreamystatsInspectResponse>

    suspend fun import(
        file: Path,
        options: StreamystatsImportOptions,
        onProgress: (StreamystatsImportProgress) -> Unit = {},
    ): Either<MiruError, StreamystatsImportReport>
}

/** Port for staged chunked Streamystats backup uploads, inspection, and async import jobs. */
interface StreamystatsImportJobPort {
    suspend fun createUpload(
        fileName: String,
        contentEncoding: String = "identity",
        totalSizeBytes: Long? = null,
    ): Either<MiruError, CreateStreamystatsUploadResponse>

    suspend fun appendChunk(
        uploadId: String,
        chunkIndex: Int,
        reader: ImportChunkReader,
        declaredLength: Long?,
    ): Either<MiruError, StreamystatsUploadChunkResponse>

    suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizeStreamystatsUploadResponse>

    suspend fun deleteUpload(uploadId: String): Either<MiruError, Unit>

    suspend fun inspectUpload(uploadId: String): Either<MiruError, StreamystatsInspectResponse>

    suspend fun startJob(
        uploadId: String,
        request: RunStreamystatsImportRequest,
        actorAccountId: String? = null,
    ): Either<MiruError, StreamystatsImportJobResponse>

    fun getJob(jobId: String): Either<MiruError, StreamystatsImportJobResponse>

    suspend fun cancelOrDeleteJob(jobId: String): Either<MiruError, Unit>
}
