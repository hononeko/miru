package app.hononeko.miru.importer.port

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.ProblemDetails
import arrow.core.Either
import kotlinx.serialization.Serializable

const val DEFAULT_SERVER_HISTORY_WATCHED_THRESHOLD_PERCENT = 85
const val DEFAULT_SERVER_HISTORY_MIN_PLAY_DURATION_SECONDS = 120
const val DEFAULT_SERVER_HISTORY_BATCH_SIZE = 2_500

@Serializable
enum class ServerHistoryImportPhase {
    PREFLIGHT,
    HYDRATING_MEDIA,
    BUILDING_DEDUP_INDEX,
    IMPORTING_HISTORY,
    DONE,
}

@Serializable
enum class ServerHistoryImportJobStatus {
    RUNNING,
    COMPLETED,
    FAILED,
}

@Serializable
data class ServerHistoryPreflightUnlinkedUserDto(
    val userId: String,
    val externalUserId: String,
    val username: String,
    val displayName: String,
    val serverType: String,
)

@Serializable
data class ServerHistoryPreflightUserDto(
    val userId: String,
    val externalUserId: String,
    val username: String,
    val displayName: String,
    val linkedAccountId: String? = null,
)

@Serializable
data class SparseNativePlayCountResponse(
    val serverId: String,
    val sparseNativePlayCount: Long,
)

@Serializable
data class ServerHistoryPreflightResponse(
    val serverId: String,
    val serverSlug: String? = null,
    val serverName: String,
    val serverType: String,
    val historyExportMode: String,
    val fidelityNotice: String,
    val deepSynced: Boolean,
    val cachedItemCount: Long,
    val excludedSectionCount: Int,
    val multiServerContext: Boolean,
    val configuredServerCount: Int,
    val unlinkedUsers: List<ServerHistoryPreflightUnlinkedUserDto>,
    val users: List<ServerHistoryPreflightUserDto>,
    val orderingHints: List<String>,
    val defaultMinPlayDurationSeconds: Int = DEFAULT_SERVER_HISTORY_MIN_PLAY_DURATION_SECONDS,
)

@Serializable
data class StartServerHistoryImportRequest(
    val dryRun: Boolean = false,
    val sinceMs: Long? = null,
    val userIds: List<String>? = null,
    val deduplicateCrossServer: Boolean = true,
    val minPlayDurationSeconds: Int? = null,
)

@Serializable
data class ServerHistoryImportProgress(
    val phase: ServerHistoryImportPhase,
    val pagesFetched: Int = 0,
    val totalEstimated: Int? = null,
    val playsRead: Int = 0,
    val playsImported: Int = 0,
    val playsSkippedExactDuplicate: Int = 0,
    val playsSkippedSemanticDuplicate: Int = 0,
    val playsSkippedMissingTimestamp: Int = 0,
    val playsSkippedExcludedLibrary: Int = 0,
    val playsSkippedActiveSession: Int = 0,
    val playsSkippedUnsupportedMedia: Int = 0,
    val playsSkippedShort: Int = 0,
    val malformedPlays: Int = 0,
    val rateLimitWaitMs: Long = 0L,
)

@Serializable
data class ServerHistoryImportUserReport(
    val userId: String,
    val externalUserId: String,
    val username: String,
    val linkedAccountId: String? = null,
    val playsRead: Int,
    val playsImported: Int,
    val playsSkippedExactDuplicate: Int,
    val playsSkippedSemanticDuplicate: Int,
    val playsSkippedMissingTimestamp: Int,
    val playsSkippedExcludedLibrary: Int,
    val playsSkippedShort: Int = 0,
    val malformedPlays: Int,
)

@Serializable
data class ServerHistoryImportReport(
    val serverId: String,
    val serverSlug: String? = null,
    val serverName: String,
    val serverType: String,
    val historyExportMode: String,
    val dryRun: Boolean,
    val deduplicateCrossServer: Boolean,
    val usersDiscovered: Int,
    val usersUpserted: Int,
    val playsRead: Int,
    val playsImported: Int,
    val playsSkippedDuplicate: Int,
    val playsSkippedExactDuplicate: Int,
    val playsSkippedSemanticDuplicate: Int,
    val playsSkippedMissingTimestamp: Int,
    val playsSkippedExcludedLibrary: Int,
    val playsSkippedActiveSession: Int,
    val playsSkippedUnsupportedMedia: Int,
    val playsSkippedShort: Int = 0,
    val malformedPlays: Int,
    val users: List<ServerHistoryImportUserReport>,
    val warnings: List<String>,
)

@Serializable
data class ServerHistoryImportJobResponse(
    val jobId: String,
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val dryRun: Boolean,
    val status: ServerHistoryImportJobStatus,
    val progress: ServerHistoryImportProgress,
    val report: ServerHistoryImportReport? = null,
    val error: ProblemDetails? = null,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
)

/**
 * Port for inspecting pre-flight readiness and coordinating asynchronous native media server
 * watch-history import jobs (ADR-004).
 */
interface ServerHistoryImportJobPort {
    suspend fun inspectPreflight(serverRef: String): Either<MiruError, ServerHistoryPreflightResponse>

    suspend fun countSparseNativePlays(serverRef: String): Either<MiruError, SparseNativePlayCountResponse> =
        Either.Right(SparseNativePlayCountResponse(serverId = serverRef, sparseNativePlayCount = 0L))

    suspend fun startJob(
        serverRef: String,
        request: StartServerHistoryImportRequest,
        actorAccountId: String? = null,
    ): Either<MiruError, ServerHistoryImportJobResponse>

    suspend fun getJob(
        serverRef: String,
        jobId: String,
    ): Either<MiruError, ServerHistoryImportJobResponse>

    suspend fun cancelOrDeleteJob(
        serverRef: String,
        jobId: String,
    ): Either<MiruError, Unit>
}
