package app.hononeko.miru.importer.port

import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.domain.error.formatBinarySize
import arrow.core.Either
import kotlinx.serialization.Serializable
import java.nio.file.Path
import java.util.Locale

private const val TAUTULLI_BYTES_PER_MIB = 1024.0 * 1024.0

const val TAUTULLI_MAX_CHUNK_BYTES: Long = 8L * 1024L * 1024L
const val DEFAULT_TAUTULLI_WATCHED_THRESHOLD_PERCENT = 85
const val DEFAULT_TAUTULLI_BATCH_SIZE = 2_500

@Serializable
enum class TautulliImportPhase {
    OPENING,
    CONNECTING,
    READING_USERS,
    IMPORTING_HISTORY,
    DONE,
}

@Serializable
data class TautulliImportProgress(
    val phase: TautulliImportPhase,
    val rowsRead: Int = 0,
    val totalRows: Int? = null,
    val historyImported: Int = 0,
    val historyUpgraded: Int = 0,
    val historySkippedDuplicate: Int = 0,
    val historySkippedSemanticDuplicate: Int = 0,
    val malformedRows: Int = 0,
)

@Serializable
enum class TautulliImportJobStatus {
    RUNNING,
    COMPLETED,
    FAILED,
}

@Serializable
data class CreateTautulliUploadRequest(
    val fileName: String = "tautulli.db",
    val contentEncoding: String = "identity",
    val totalSizeBytes: Long? = null,
)

@Serializable
data class CreateTautulliUploadResponse(
    val uploadId: String,
    val maxChunkBytes: Long,
    val maxUncompressedBytes: Long,
    val expiresAtMs: Long,
)

@Serializable
data class TautulliUploadChunkResponse(
    val uploadId: String,
    val chunkIndex: Int,
    val receivedBytes: Long,
)

@Serializable
data class FinalizeTautulliUploadResponse(
    val uploadId: String,
    val ready: Boolean,
    val uncompressedBytes: Long,
)

@Serializable
data class RunTautulliImportRequest(
    val dryRun: Boolean = false,
    val serverId: String? = null,
    val upgradeSparsePlays: Boolean = true,
    val deduplicateExistingPlays: Boolean = true,
)

@Serializable
data class StartTautulliApiImportRequest(
    val baseUrl: String,
    val apiKey: String,
    val dryRun: Boolean = false,
    val serverId: String? = null,
    val upgradeSparsePlays: Boolean = true,
    val deduplicateExistingPlays: Boolean = true,
) {
    override fun toString(): String =
        "StartTautulliApiImportRequest(baseUrl=${UrlRedactor.redactUrl(baseUrl)}, apiKey=***, " +
            "dryRun=$dryRun, serverId=$serverId, upgradeSparsePlays=$upgradeSparsePlays, " +
            "deduplicateExistingPlays=$deduplicateExistingPlays)"
}

@Serializable
data class TautulliImportJobResponse(
    val jobId: String,
    val uploadId: String? = null,
    val dryRun: Boolean,
    val status: TautulliImportJobStatus,
    val progress: TautulliImportProgress,
    val report: TautulliImportReport? = null,
    val error: ProblemDetails? = null,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
)

data class TautulliImportOptions(
    val dryRun: Boolean = false,
    val serverId: String? = null,
    val watchedThresholdPercent: Int = DEFAULT_TAUTULLI_WATCHED_THRESHOLD_PERCENT,
    val batchSize: Int = DEFAULT_TAUTULLI_BATCH_SIZE,
    val upgradeSparsePlays: Boolean = true,
    val deduplicateExistingPlays: Boolean = true,
)

@Serializable
data class TautulliImportReport(
    val dryRun: Boolean,
    val serverId: String,
    val usersDiscovered: Int,
    val usersUpserted: Int,
    val historyRowsRead: Int,
    val historyImported: Int,
    val historySkippedDuplicate: Int,
    val malformedRows: Int,
    val warnings: List<String>,
    val historyUpgraded: Int = 0,
    val historySkippedSemanticDuplicate: Int = 0,
)

/** The 413 returned when a Tautulli database is larger than [maxBytes]. */
fun tautulliUploadTooLarge(
    maxBytes: Long,
    receivedBytes: Long? = null,
): MiruError.PayloadTooLarge {
    val limit = formatBinarySize(maxBytes)
    val received =
        if (receivedBytes != null) {
            "is about ${String.format(Locale.ROOT, "%.1f MiB", receivedBytes / TAUTULLI_BYTES_PER_MIB)}"
        } else {
            "is larger than $limit"
        }
    return MiruError.PayloadTooLarge(
        maxBytes = maxBytes,
        field = "file",
        message =
            "The Tautulli database upload $received, which exceeds the maximum upload size of $limit. " +
                "SQLite keeps the space of deleted rows until a VACUUM, so run VACUUM on a copy of " +
                "tautulli.db (or prune its history) and upload the smaller copy.",
    )
}

/**
 * Port for one-shot Tautulli SQLite file imports invoked by admin HTTP routes.
 */
interface TautulliDirectImporter {
    suspend fun import(
        file: Path,
        options: TautulliImportOptions,
        onProgress: (TautulliImportProgress) -> Unit = {},
    ): Either<MiruError, TautulliImportReport>
}

/**
 * Port for staged chunked Tautulli uploads and asynchronous import jobs.
 */
interface TautulliImportJobPort {
    suspend fun createUpload(
        fileName: String,
        contentEncoding: String = "identity",
        totalSizeBytes: Long? = null,
    ): Either<MiruError, CreateTautulliUploadResponse>

    suspend fun appendChunk(
        uploadId: String,
        chunkIndex: Int,
        reader: ImportChunkReader,
        declaredLength: Long?,
    ): Either<MiruError, TautulliUploadChunkResponse>

    suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizeTautulliUploadResponse>

    suspend fun deleteUpload(uploadId: String): Either<MiruError, Unit>

    suspend fun startJob(
        uploadId: String,
        dryRun: Boolean = false,
        serverId: String? = null,
        upgradeSparsePlays: Boolean = true,
        deduplicateExistingPlays: Boolean = true,
        actorAccountId: String? = null,
    ): Either<MiruError, TautulliImportJobResponse>

    suspend fun startApiJob(
        request: StartTautulliApiImportRequest,
        actorAccountId: String? = null,
    ): Either<MiruError, TautulliImportJobResponse>

    fun getJob(jobId: String): Either<MiruError, TautulliImportJobResponse>

    suspend fun cancelOrDeleteJob(jobId: String): Either<MiruError, Unit>
}
