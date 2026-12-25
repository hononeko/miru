package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.ScheduledJobRecord
import app.hononeko.miru.persistence.model.ScheduledJobRunCursor
import app.hononeko.miru.persistence.model.ScheduledJobRunPage
import app.hononeko.miru.persistence.model.ScheduledJobRunRecord
import app.hononeko.miru.persistence.model.ScheduledJobRunStatus
import app.hononeko.miru.persistence.model.ScheduledJobTriggerType
import app.hononeko.miru.persistence.table.ScheduledJobRunsTable
import app.hononeko.miru.persistence.table.ScheduledJobsTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import app.hononeko.miru.persistence.repository.ScheduledJobRepository

private const val RUN_PRUNE_BATCH_SIZE = 500

class ExposedScheduledJobRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : ScheduledJobRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun findAllJobs(): Either<MiruError.PersistenceError, List<ScheduledJobRecord>> =
        readDatabase.exposedReadQuery("scheduled_job_find_all") {
            ScheduledJobsTable
                .selectAll()
                .orderBy(ScheduledJobsTable.jobId to SortOrder.ASC)
                .map { it.toScheduledJobRecord() }
        }

    override suspend fun findJobById(jobId: String): Either<MiruError.PersistenceError, ScheduledJobRecord?> =
        readDatabase.exposedReadQuery("scheduled_job_find_by_id") {
            ScheduledJobsTable
                .selectAll()
                .where { ScheduledJobsTable.jobId eq jobId }
                .singleOrNull()
                ?.toScheduledJobRecord()
        }

    override suspend fun upsertJob(record: ScheduledJobRecord): Either<MiruError.PersistenceError, ScheduledJobRecord> =
        database.exposedQuery("scheduled_job_upsert") {
            val updated =
                ScheduledJobsTable.update({ ScheduledJobsTable.jobId eq record.jobId }) {
                    it[enabled] = record.enabled
                    it[cronExpression] = record.cronExpression
                    it[runOnStartup] = record.runOnStartup
                    it[lastRunAtMs] = record.lastRunAtMs
                    it[lastStatus] = record.lastStatus?.name
                    it[lastDurationMs] = record.lastDurationMs
                    it[lastSummary] = record.lastSummary
                    it[lastError] = record.lastError
                    it[nextRunAtMs] = record.nextRunAtMs
                    it[updatedAtMs] = record.updatedAtMs
                }
            if (updated == 0) {
                ScheduledJobsTable.insert {
                    it[jobId] = record.jobId
                    it[enabled] = record.enabled
                    it[cronExpression] = record.cronExpression
                    it[runOnStartup] = record.runOnStartup
                    it[lastRunAtMs] = record.lastRunAtMs
                    it[lastStatus] = record.lastStatus?.name
                    it[lastDurationMs] = record.lastDurationMs
                    it[lastSummary] = record.lastSummary
                    it[lastError] = record.lastError
                    it[nextRunAtMs] = record.nextRunAtMs
                    it[updatedAtMs] = record.updatedAtMs
                }
            }
            record
        }

    override suspend fun insertRun(record: ScheduledJobRunRecord): Either<MiruError.PersistenceError, ScheduledJobRunRecord> =
        database.exposedQuery("scheduled_job_run_insert") {
            ScheduledJobRunsTable.insert {
                it[id] = record.id
                it[jobId] = record.jobId
                it[triggerType] = record.triggerType.name
                it[startedAtMs] = record.startedAtMs
                it[finishedAtMs] = record.finishedAtMs
                it[durationMs] = record.durationMs
                it[status] = record.status.name
                it[summary] = record.summary
                it[errorDetail] = record.errorDetail
            }
            record
        }

    override suspend fun updateRun(record: ScheduledJobRunRecord): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("scheduled_job_run_update") {
            ScheduledJobRunsTable.update({ ScheduledJobRunsTable.id eq record.id }) {
                it[finishedAtMs] = record.finishedAtMs
                it[durationMs] = record.durationMs
                it[status] = record.status.name
                it[summary] = record.summary
                it[errorDetail] = record.errorDetail
            } > 0
        }

    override suspend fun listRunsPageForJob(
        jobId: String,
        limit: Int,
        cursor: ScheduledJobRunCursor?,
    ): Either<MiruError.PersistenceError, ScheduledJobRunPage> =
        readDatabase.exposedReadQuery("scheduled_job_run_list") {
            val boundedLimit = limit.coerceIn(1, ScheduledJobRepository.MAX_RUNS_LIMIT)
            val rows =
                ScheduledJobRunsTable
                    .selectAll()
                    .where {
                        val base = ScheduledJobRunsTable.jobId eq jobId
                        if (cursor == null) {
                            base
                        } else {
                            base and
                                (
                                    (ScheduledJobRunsTable.startedAtMs less cursor.startedAtMs) or
                                        (
                                            (ScheduledJobRunsTable.startedAtMs eq cursor.startedAtMs) and
                                                (ScheduledJobRunsTable.id less cursor.id)
                                        )
                                )
                        }
                    }.orderBy(
                        ScheduledJobRunsTable.startedAtMs to SortOrder.DESC,
                        ScheduledJobRunsTable.id to SortOrder.DESC,
                    ).limit(boundedLimit + 1)
                    .map { it.toScheduledJobRunRecord() }
            val hasMore = rows.size > boundedLimit
            val pageRuns = if (hasMore) rows.take(boundedLimit) else rows
            val nextCursor =
                if (hasMore) {
                    pageRuns.lastOrNull()?.let { ScheduledJobRunCursor(startedAtMs = it.startedAtMs, id = it.id) }
                } else {
                    null
                }
            ScheduledJobRunPage(
                runs = pageRuns,
                nextCursor = nextCursor,
                hasMore = hasMore,
            )
        }

    override suspend fun pruneRunsForJob(
        jobId: String,
        keepLatest: Int,
    ): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("scheduled_job_run_prune") {
            val safeKeep = keepLatest.coerceAtLeast(0)
            val staleIds =
                ScheduledJobRunsTable
                    .select(ScheduledJobRunsTable.id)
                    .where { ScheduledJobRunsTable.jobId eq jobId }
                    .orderBy(
                        ScheduledJobRunsTable.startedAtMs to SortOrder.DESC,
                        ScheduledJobRunsTable.id to SortOrder.DESC,
                    ).map { it[ScheduledJobRunsTable.id] }
                    .drop(safeKeep)
            if (staleIds.isEmpty()) {
                0
            } else {
                var deleted = 0
                staleIds.chunked(RUN_PRUNE_BATCH_SIZE).forEach { batch ->
                    deleted +=
                        ScheduledJobRunsTable.deleteWhere {
                            (ScheduledJobRunsTable.jobId eq jobId) and (ScheduledJobRunsTable.id inList batch)
                        }
                }
                deleted
            }
        }
}

private fun ResultRow.toScheduledJobRecord(): ScheduledJobRecord =
    ScheduledJobRecord(
        jobId = this[ScheduledJobsTable.jobId],
        enabled = this[ScheduledJobsTable.enabled],
        cronExpression = this[ScheduledJobsTable.cronExpression],
        runOnStartup = this[ScheduledJobsTable.runOnStartup],
        lastRunAtMs = this[ScheduledJobsTable.lastRunAtMs],
        lastStatus = this[ScheduledJobsTable.lastStatus]?.let { parseRunStatus(it) },
        lastDurationMs = this[ScheduledJobsTable.lastDurationMs],
        lastSummary = this[ScheduledJobsTable.lastSummary],
        lastError = this[ScheduledJobsTable.lastError],
        nextRunAtMs = this[ScheduledJobsTable.nextRunAtMs],
        updatedAtMs = this[ScheduledJobsTable.updatedAtMs],
    )

private fun ResultRow.toScheduledJobRunRecord(): ScheduledJobRunRecord =
    ScheduledJobRunRecord(
        id = this[ScheduledJobRunsTable.id],
        jobId = this[ScheduledJobRunsTable.jobId],
        triggerType = parseTriggerType(this[ScheduledJobRunsTable.triggerType]),
        startedAtMs = this[ScheduledJobRunsTable.startedAtMs],
        finishedAtMs = this[ScheduledJobRunsTable.finishedAtMs],
        durationMs = this[ScheduledJobRunsTable.durationMs],
        status = parseRunStatus(this[ScheduledJobRunsTable.status]),
        summary = this[ScheduledJobRunsTable.summary],
        errorDetail = this[ScheduledJobRunsTable.errorDetail],
    )

private fun parseTriggerType(raw: String): ScheduledJobTriggerType =
    ScheduledJobTriggerType.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
        ?: ScheduledJobTriggerType.CRON

private fun parseRunStatus(raw: String): ScheduledJobRunStatus =
    ScheduledJobRunStatus.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
        ?: ScheduledJobRunStatus.FAILED
