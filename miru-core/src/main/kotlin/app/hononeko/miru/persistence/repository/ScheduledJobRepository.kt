package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ScheduledJobRecord
import app.hononeko.miru.persistence.model.ScheduledJobRunCursor
import app.hononeko.miru.persistence.model.ScheduledJobRunPage
import app.hononeko.miru.persistence.model.ScheduledJobRunRecord
import arrow.core.Either

interface ScheduledJobRepository {
    suspend fun findAllJobs(): Either<MiruError.PersistenceError, List<ScheduledJobRecord>>

    suspend fun findJobById(jobId: String): Either<MiruError.PersistenceError, ScheduledJobRecord?>

    suspend fun upsertJob(record: ScheduledJobRecord): Either<MiruError.PersistenceError, ScheduledJobRecord>

    suspend fun insertRun(record: ScheduledJobRunRecord): Either<MiruError.PersistenceError, ScheduledJobRunRecord>

    suspend fun updateRun(record: ScheduledJobRunRecord): Either<MiruError.PersistenceError, Boolean>

    suspend fun listRunsPageForJob(
        jobId: String,
        limit: Int = DEFAULT_RUNS_LIMIT,
        cursor: ScheduledJobRunCursor? = null,
    ): Either<MiruError.PersistenceError, ScheduledJobRunPage>

    suspend fun listRunsForJob(
        jobId: String,
        limit: Int = DEFAULT_RUNS_LIMIT,
    ): Either<MiruError.PersistenceError, List<ScheduledJobRunRecord>> =
        listRunsPageForJob(jobId = jobId, limit = limit, cursor = null).map { it.runs }

    suspend fun pruneRunsForJob(
        jobId: String,
        keepLatest: Int = DEFAULT_RUN_RETENTION,
    ): Either<MiruError.PersistenceError, Int>

    companion object {
        const val DEFAULT_RUNS_LIMIT = 25
        const val MAX_RUNS_LIMIT = 100
        const val DEFAULT_RUN_RETENTION = 50
    }
}
