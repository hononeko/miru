package app.hononeko.miru.importer.port

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.domain.error.formatBinarySize
import arrow.core.Either
import kotlinx.serialization.Serializable
import java.nio.file.Path
import java.util.Locale

private const val JELLYSTAT_BYTES_PER_MIB = 1024.0 * 1024.0

const val JELLYSTAT_MAX_CHUNK_BYTES: Long = 8L * 1024L * 1024L
const val DEFAULT_JELLYSTAT_MAX_UPLOAD_BYTES: Long = 1024L * 1024L * 1024L
const val DEFAULT_JELLYSTAT_WATCHED_THRESHOLD_PERCENT = 85
const val DEFAULT_JELLYSTAT_MIN_PLAY_DURATION_SECONDS = 120
const val DEFAULT_JELLYSTAT_BATCH_SIZE = 2_500
const val MAX_JELLYSTAT_IMPORT_WARNINGS = 50

@Serializable
enum class JellystatBackupFormat {
    JSONL,
    LEGACY_JSON,
}

@Serializable
enum class JellystatImportPhase {
    OPENING,
    INDEXING_METADATA,
    IMPORTING_HISTORY,
    DONE,
}

@Serializable
enum class JellystatImportJobStatus {
    RUNNING,
    COMPLETED,
    FAILED,
}

@Serializable
enum class JellystatUploadEncoding {
    @kotlinx.serialization.SerialName("identity")
    IDENTITY,

    @kotlinx.serialization.SerialName("gzip")
    GZIP,
}

@Serializable
data class CreateJellystatUploadRequest(
    val fileName: String = "jellystat-backup.jsonl",
    val contentEncoding: String = "identity",
    val totalSizeBytes: Long? = null,
)

@Serializable
data class CreateJellystatUploadResponse(
    val uploadId: String,
    val maxChunkBytes: Long,
    val maxUncompressedBytes: Long,
    val expiresAtMs: Long,
)

@Serializable
data class JellystatUploadChunkResponse(
    val uploadId: String,
    val chunkIndex: Int,
    val receivedBytes: Long,
)

@Serializable
data class FinalizeJellystatUploadResponse(
    val uploadId: String,
    val ready: Boolean,
    val uncompressedBytes: Long,
    val detectedFormat: JellystatBackupFormat,
    val suggestedServerId: String? = null,
)

@Serializable
data class RunJellystatImportRequest(
    val dryRun: Boolean = false,
    val serverId: String? = null,
    val upgradeSparsePlays: Boolean = true,
    val deduplicateExistingPlays: Boolean = true,
)

@Serializable
data class JellystatImportProgress(
    val phase: JellystatImportPhase,
    val usersIndexed: Int = 0,
    val metadataIndexed: Int = 0,
    val rowsRead: Int = 0,
    val historyImported: Int = 0,
    val historyUpgraded: Int = 0,
    val historySkippedDuplicate: Int = 0,
    val historySkippedSemanticDuplicate: Int = 0,
    val historySkippedShort: Int = 0,
    val historySkippedUnsupportedMedia: Int = 0,
    val malformedRows: Int = 0,
)

@Serializable
data class JellystatImportUserReport(
    val userId: String,
    val externalUserId: String,
    val username: String,
    val linkedAccountId: String? = null,
    val playsRead: Int,
    val playsImported: Int,
    val playsUpgraded: Int = 0,
    val playsSkippedExactDuplicate: Int,
    val playsSkippedSemanticDuplicate: Int,
    val playsSkippedShort: Int = 0,
    val playsSkippedUnsupportedMedia: Int = 0,
    val malformedPlays: Int,
)

@Serializable
data class JellystatImportReport(
    val dryRun: Boolean,
    val serverId: String,
    val suggestedServerId: String? = null,
    val detectedFormat: JellystatBackupFormat,
    val usersDiscovered: Int,
    val usersUpserted: Int,
    val historyRowsRead: Int,
    val historyImported: Int,
    val historyUpgraded: Int = 0,
    val historySkippedDuplicate: Int,
    val historySkippedSemanticDuplicate: Int = 0,
    val historySkippedShort: Int = 0,
    val historySkippedUnsupportedMedia: Int = 0,
    val malformedRows: Int,
    val users: List<JellystatImportUserReport> = emptyList(),
    val warnings: List<String>,
)

@Serializable
data class JellystatImportJobResponse(
    val jobId: String,
    val uploadId: String? = null,
    val dryRun: Boolean,
    val status: JellystatImportJobStatus,
    val progress: JellystatImportProgress,
    val report: JellystatImportReport? = null,
    val error: ProblemDetails? = null,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
)

data class JellystatImportOptions(
    val dryRun: Boolean = false,
    val serverId: String? = null,
    val watchedThresholdPercent: Int? = null,
    val minPlayDurationSeconds: Int? = null,
    val batchSize: Int = DEFAULT_JELLYSTAT_BATCH_SIZE,
    val upgradeSparsePlays: Boolean = true,
    val deduplicateExistingPlays: Boolean = true,
)

/** The 413 returned when a Jellystat backup upload exceeds [maxBytes]. */
fun jellystatUploadTooLarge(
    maxBytes: Long,
    receivedBytes: Long? = null,
): MiruError.PayloadTooLarge {
    val limit = formatBinarySize(maxBytes)
    val received =
        if (receivedBytes != null) {
            "is about ${String.format(Locale.ROOT, "%.1f MiB", receivedBytes / JELLYSTAT_BYTES_PER_MIB)}"
        } else {
            "is larger than $limit"
        }
    return MiruError.PayloadTooLarge(
        maxBytes = maxBytes,
        field = "file",
        message =
            "The Jellystat backup upload $received, which exceeds the maximum upload size of $limit. " +
                "Compress the backup with gzip (.gz) or run 'miru import jellystat --file <path>' on the Miru host.",
    )
}

/**
 * Port for one-shot Jellystat backup file imports invoked by admin HTTP routes.
 */
interface JellystatDirectImporter {
    suspend fun import(
        file: Path,
        options: JellystatImportOptions,
        onProgress: (JellystatImportProgress) -> Unit = {},
    ): Either<MiruError, JellystatImportReport>
}

/**
 * Port for staged chunked Jellystat uploads and asynchronous import jobs.
 */
interface JellystatImportJobPort {
    suspend fun createUpload(
        fileName: String,
        contentEncoding: String = "identity",
        totalSizeBytes: Long? = null,
    ): Either<MiruError, CreateJellystatUploadResponse>

    suspend fun appendChunk(
        uploadId: String,
        chunkIndex: Int,
        reader: ImportChunkReader,
        declaredLength: Long?,
    ): Either<MiruError, JellystatUploadChunkResponse>

    suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizeJellystatUploadResponse>

    suspend fun deleteUpload(uploadId: String): Either<MiruError, Unit>

    suspend fun startJob(
        uploadId: String,
        dryRun: Boolean = false,
        serverId: String? = null,
        upgradeSparsePlays: Boolean = true,
        deduplicateExistingPlays: Boolean = true,
        actorAccountId: String? = null,
    ): Either<MiruError, JellystatImportJobResponse>

    fun getJob(jobId: String): Either<MiruError, JellystatImportJobResponse>

    suspend fun cancelOrDeleteJob(jobId: String): Either<MiruError, Unit>
}
