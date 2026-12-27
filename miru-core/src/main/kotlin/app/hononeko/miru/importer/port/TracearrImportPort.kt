package app.hononeko.miru.importer.port

import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.ProblemDetails
import arrow.core.Either
import kotlinx.serialization.Serializable

const val DEFAULT_TRACEARR_WATCHED_THRESHOLD_PERCENT = 85
const val DEFAULT_TRACEARR_BATCH_SIZE = 2_500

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
    override fun toString(): String = "InspectTracearrRequest(baseUrl=${UrlRedactor.redactUrl(baseUrl)}, apiToken=***)"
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
    val sparseNativePlayCount: Long = 0L,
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
    val upgradeSparsePlays: Boolean = true,
    val deduplicateExistingPlays: Boolean = true,
) {
    override fun toString(): String =
        "StartTracearrImportRequest(baseUrl=${UrlRedactor.redactUrl(baseUrl)}, apiToken=***, dryRun=$dryRun, " +
            "sinceMs=$sinceMs, upgradeSparsePlays=$upgradeSparsePlays, " +
            "deduplicateExistingPlays=$deduplicateExistingPlays, serverMappings=$serverMappings)"
}

@Serializable
data class TracearrImportProgress(
    val phase: TracearrImportPhase,
    val serversCompleted: Int = 0,
    val serversTotal: Int = 0,
    val currentServerName: String? = null,
    val rowsRead: Int = 0,
    val historyImported: Int = 0,
    val historyUpgraded: Int = 0,
    val historySkippedDuplicate: Int = 0,
    val historySkippedSemanticDuplicate: Int = 0,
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
    val historyUpgraded: Int = 0,
    val historySkippedSemanticDuplicate: Int = 0,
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
    val historyUpgraded: Int = 0,
    val historySkippedSemanticDuplicate: Int = 0,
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

/**
 * Port for inspecting a remote Tracearr instance and coordinating asynchronous Tracearr import jobs.
 */
interface TracearrImportJobPort {
    suspend fun inspect(request: InspectTracearrRequest): Either<MiruError, InspectTracearrResponse>

    fun startJob(
        request: StartTracearrImportRequest,
        actorAccountId: String? = null,
    ): Either<MiruError, TracearrImportJobResponse>

    fun getJob(jobId: String): Either<MiruError, TracearrImportJobResponse>

    suspend fun cancelOrDeleteJob(jobId: String): Either<MiruError, Unit>
}
