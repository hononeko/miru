package app.hononeko.miru.importer.port

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.ProblemDetails
import arrow.core.Either
import kotlinx.serialization.Serializable

const val DEFAULT_RECONCILE_TOLERANCE_SECONDS = 300
const val MIN_RECONCILE_TOLERANCE_SECONDS = 1
const val MAX_RECONCILE_TOLERANCE_SECONDS = 3_600
const val DEFAULT_RECONCILE_PAIRS_LIMIT = 50
const val MAX_RECONCILE_PAIRS_LIMIT = 200
const val MAX_RECONCILE_AMBIGUOUS_SAMPLES = 20

@Serializable
enum class ReconcilePreviewStatus {
    RUNNING,
    COMPLETED,
    FAILED,
}

@Serializable
enum class ReconcileApplyJobStatus {
    RUNNING,
    COMPLETED,
    FAILED,
}

@Serializable
data class StartReconcilePreviewRequest(
    val includeSameServer: Boolean = false,
    val preferredServerId: String? = null,
    val serverIds: List<String>? = null,
    val userIds: List<String>? = null,
    val sinceMs: Long? = null,
    val untilMs: Long? = null,
    val toleranceSeconds: Int = DEFAULT_RECONCILE_TOLERANCE_SECONDS,
)

@Serializable
data class ReconcileServerBreakdownDto(
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val keepCount: Int,
    val removeCount: Int,
)

@Serializable
data class ReconcilePlayDetailDto(
    val historyId: String,
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val userId: String,
    val username: String,
    val mediaType: String,
    val title: String,
    val grandparentTitle: String? = null,
    val parentIndex: Int? = null,
    val mediaIndex: Int? = null,
    val year: Int? = null,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
    val watchedDurationSec: Int,
    val completionPercent: Double,
    val provenanceTier: String,
    val hasStreamTelemetry: Boolean,
    val richnessScore: Int,
    val streamDecision: String? = null,
    val videoCodec: String? = null,
    val videoResolution: String? = null,
    val playerName: String? = null,
    val playerPlatform: String? = null,
    val externalImportKey: String? = null,
)

@Serializable
data class ReconcilePairDto(
    val clusterId: String,
    val keeper: ReconcilePlayDetailDto,
    val losers: List<ReconcilePlayDetailDto>,
    val watchDurationSecToRemove: Long,
)

@Serializable
data class ReconcileAmbiguousClusterDto(
    val plays: List<ReconcilePlayDetailDto>,
)

@Serializable
data class ReconcilePreviewSummaryDto(
    val scannedPlays: Long,
    val duplicateClusterCount: Int,
    val playsToRemoveCount: Int,
    val watchDurationSecToRemove: Long,
    val ambiguousClusterCount: Int,
    val linkedMultiServerAccountCount: Int,
    val unlinkedMultiServerUserCount: Int,
    val serverBreakdown: List<ReconcileServerBreakdownDto>,
    val ambiguousSamples: List<ReconcileAmbiguousClusterDto> = emptyList(),
)

@Serializable
data class ReconcilePreviewProgressDto(
    val viewersScanned: Int = 0,
    val viewersTotal: Int = 0,
    val playsScanned: Long = 0L,
    val clustersFound: Int = 0,
)

@Serializable
data class ReconcilePreviewResponse(
    val previewId: String,
    val status: ReconcilePreviewStatus,
    val includeSameServer: Boolean,
    val preferredServerId: String? = null,
    val toleranceSeconds: Int,
    val progress: ReconcilePreviewProgressDto,
    val summary: ReconcilePreviewSummaryDto? = null,
    val error: ProblemDetails? = null,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
    val expiresAtMs: Long? = null,
)

@Serializable
data class ReconcilePairsPageResponse(
    val previewId: String,
    val offset: Int,
    val limit: Int,
    val total: Int,
    val items: List<ReconcilePairDto>,
)

@Serializable
data class StartReconcileApplyRequest(
    val previewId: String,
    val excludedClusterIds: List<String> = emptyList(),
)

@Serializable
data class ReconcileApplyProgressDto(
    val clustersProcessed: Int = 0,
    val clustersTotal: Int = 0,
    val playsRemoved: Int = 0,
    val playsSkipped: Int = 0,
)

@Serializable
data class ReconcileApplyReportDto(
    val previewId: String,
    val clustersApplied: Int,
    val clustersExcluded: Int,
    val playsRemoved: Int,
    val playsSkipped: Int,
    val watchDurationSecRemoved: Long,
)

@Serializable
data class ReconcileApplyJobResponse(
    val jobId: String,
    val previewId: String,
    val status: ReconcileApplyJobStatus,
    val progress: ReconcileApplyProgressDto,
    val report: ReconcileApplyReportDto? = null,
    val error: ProblemDetails? = null,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
)

/**
 * Port for asynchronous post-hoc duplicate reconciliation preview scans, on-demand pair hydration,
 * and batched apply jobs (ADR-005).
 */
interface DuplicateReconciliationJobPort {
    suspend fun startPreview(
        request: StartReconcilePreviewRequest,
        actorAccountId: String? = null,
    ): Either<MiruError, ReconcilePreviewResponse>

    fun getPreview(previewId: String): Either<MiruError, ReconcilePreviewResponse>

    suspend fun listPreviewPairs(
        previewId: String,
        offset: Int = 0,
        limit: Int = DEFAULT_RECONCILE_PAIRS_LIMIT,
    ): Either<MiruError, ReconcilePairsPageResponse>

    suspend fun cancelOrDeletePreview(previewId: String): Either<MiruError, Unit>

    suspend fun startApply(
        request: StartReconcileApplyRequest,
        actorAccountId: String? = null,
        actorUsername: String? = null,
        notifyAccountId: String? = null,
    ): Either<MiruError, ReconcileApplyJobResponse>

    fun getApplyJob(jobId: String): Either<MiruError, ReconcileApplyJobResponse>

    suspend fun cancelOrDeleteApplyJob(jobId: String): Either<MiruError, Unit>
}
