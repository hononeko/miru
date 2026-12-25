package app.hononeko.miru.importer.tracearr

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

/**
 * Port for inspecting a remote Tracearr instance and coordinating asynchronous Tracearr import jobs.
 */
interface TracearrImportJobPort {
    suspend fun inspect(request: InspectTracearrRequest): Either<MiruError, InspectTracearrResponse>

    fun startJob(request: StartTracearrImportRequest): Either<MiruError, TracearrImportJobResponse>

    fun getJob(jobId: String): Either<MiruError, TracearrImportJobResponse>

    suspend fun cancelOrDeleteJob(jobId: String): Either<MiruError, Unit>
}
