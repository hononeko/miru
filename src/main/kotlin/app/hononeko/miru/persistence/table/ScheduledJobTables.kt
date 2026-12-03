package app.hononeko.miru.persistence.table

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table

object ScheduledJobsTable : Table("scheduled_jobs") {
    val jobId = text("job_id")
    val enabled = bool("enabled").default(true)
    val cronExpression = text("cron_expression").nullable()
    val runOnStartup = bool("run_on_startup").nullable()
    val lastRunAtMs = long("last_run_at_ms").nullable()
    val lastStatus = text("last_status").nullable()
    val lastDurationMs = long("last_duration_ms").nullable()
    val lastSummary = text("last_summary").nullable()
    val lastError = text("last_error").nullable()
    val nextRunAtMs = long("next_run_at_ms").nullable()
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(jobId)
}

object ScheduledJobRunsTable : Table("scheduled_job_runs") {
    val id = text("id")
    val jobId = text("job_id").references(ScheduledJobsTable.jobId, onDelete = ReferenceOption.CASCADE)
    val triggerType = text("trigger_type")
    val startedAtMs = long("started_at_ms")
    val finishedAtMs = long("finished_at_ms").nullable()
    val durationMs = long("duration_ms").nullable()
    val status = text("status")
    val summary = text("summary").nullable()
    val errorDetail = text("error_detail").nullable()

    override val primaryKey = PrimaryKey(id)
}
