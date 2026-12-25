package app.hononeko.miru.importer

import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.domain.error.formatBinarySize
import kotlinx.serialization.Serializable
import java.util.Locale

private const val TAUTULLI_BYTES_PER_MIB = 1024.0 * 1024.0

const val DEFAULT_TAUTULLI_WATCHED_THRESHOLD_PERCENT = 85
const val DEFAULT_TAUTULLI_BATCH_SIZE = 2_500
const val DEFAULT_TAUTULLI_API_PAGE_SIZE = 1_000
const val MAX_TAUTULLI_IMPORT_WARNINGS = 50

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

data class TautulliUserRow(
    val userId: String?,
    val username: String?,
    val friendlyName: String?,
    val email: String?,
    val thumb: String?,
    val isAdmin: Boolean,
)

data class TautulliHistoryRow(
    val id: Long,
    val referenceId: Long?,
    val started: Long?,
    val stopped: Long?,
    val pausedCounter: Long?,
    val viewOffset: Long?,
    val watchedStatus: Int? = null,
    val userId: String?,
    val user: String?,
    val ratingKey: String?,
    val mediaType: String?,
    val sectionId: String?,
    val player: String?,
    val product: String?,
    val platform: String?,
    val platformVersion: String? = null,
    val machineId: String?,
    val ipAddress: String?,
    val location: String?,
    val title: String?,
    val parentTitle: String?,
    val grandparentTitle: String?,
    val parentMediaIndex: Int?,
    val mediaIndex: Int?,
    val fullTitle: String?,
    val year: Int?,
    val thumb: String?,
    val duration: Long?,
    val transcodeDecision: String?,
    val videoDecision: String?,
    val audioDecision: String?,
    val transcodeHwDecoding: Int?,
    val transcodeHwEncoding: Int?,
    val videoCodec: String?,
    val audioCodec: String?,
    val videoResolution: String?,
    val streamVideoResolution: String?,
    val streamVideoCodec: String?,
    val streamAudioCodec: String?,
    val container: String? = null,
    val streamContainer: String? = null,
    val transcodeContainer: String? = null,
    val transcodeVideoCodec: String? = null,
    val transcodeAudioCodec: String? = null,
    val streamSubtitleDecision: String? = null,
    val subtitleCodec: String? = null,
    val streamSubtitleCodec: String? = null,
    val audioChannels: Int? = null,
    val streamAudioChannels: Int? = null,
    val videoDynamicRange: String? = null,
    val streamVideoDynamicRange: String? = null,
    val bandwidth: Int?,
    val bitrate: Int?,
    val live: Boolean = false,
)

data class TautulliApiHistoryRow(
    val referenceId: Long?,
    val rowId: Long?,
    val id: Long?,
    val date: Long?,
    val started: Long?,
    val stopped: Long?,
    val playDurationSec: Long?,
    val durationSec: Long?,
    val pausedCounterSec: Long?,
    val percentComplete: Double?,
    val watchedStatus: Double?,
    val userId: String?,
    val user: String?,
    val friendlyName: String?,
    val ratingKey: String?,
    val mediaType: String?,
    val sectionId: String?,
    val title: String?,
    val parentTitle: String?,
    val grandparentTitle: String?,
    val fullTitle: String?,
    val parentMediaIndex: Int?,
    val mediaIndex: Int?,
    val year: Int?,
    val thumb: String?,
    val guid: String?,
    val live: Boolean = false,
    val player: String?,
    val product: String?,
    val platform: String?,
    val machineId: String?,
    val ipAddress: String?,
    val location: String?,
    val transcodeDecision: String?,
    val state: String?,
)

data class TautulliApiHistoryPage(
    val recordsFiltered: Int?,
    val recordsTotal: Int?,
    val rows: List<TautulliApiHistoryRow>,
)

data class HistoryStreamSummary(
    val historyRowsRead: Int,
    val malformedRows: Int,
)

fun MutableList<String>.addBoundedWarning(message: String) {
    if (size < MAX_TAUTULLI_IMPORT_WARNINGS) {
        add(message)
    }
}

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
