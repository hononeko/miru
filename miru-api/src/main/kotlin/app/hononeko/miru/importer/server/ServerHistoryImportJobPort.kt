package app.hononeko.miru.importer.server

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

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
