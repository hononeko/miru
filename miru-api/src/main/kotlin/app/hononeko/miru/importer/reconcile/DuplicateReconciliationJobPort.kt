package app.hononeko.miru.importer.reconcile

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

/**
 * Port for asynchronous post-hoc duplicate reconciliation preview scans, on-demand pair hydration,
 * and batched apply jobs (ADR-005).
 */
interface DuplicateReconciliationJobPort {
    suspend fun startPreview(
        request: StartReconcilePreviewRequest,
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
    ): Either<MiruError, ReconcileApplyJobResponse>

    fun getApplyJob(jobId: String): Either<MiruError, ReconcileApplyJobResponse>

    suspend fun cancelOrDeleteApplyJob(jobId: String): Either<MiruError, Unit>
}
