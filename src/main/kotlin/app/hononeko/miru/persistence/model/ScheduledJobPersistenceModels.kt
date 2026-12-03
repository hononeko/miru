package app.hononeko.miru.persistence.model

enum class ScheduledJobTriggerType {
    CRON,
    MANUAL,
    STARTUP,
}

enum class ScheduledJobRunStatus {
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
}

data class ScheduledJobRecord(
    val jobId: String,
    val enabled: Boolean = true,
    val cronExpression: String? = null,
    val runOnStartup: Boolean? = null,
    val lastRunAtMs: Long? = null,
    val lastStatus: ScheduledJobRunStatus? = null,
    val lastDurationMs: Long? = null,
    val lastSummary: String? = null,
    val lastError: String? = null,
    val nextRunAtMs: Long? = null,
    val updatedAtMs: Long,
)

data class ScheduledJobRunRecord(
    val id: String,
    val jobId: String,
    val triggerType: ScheduledJobTriggerType,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
    val durationMs: Long? = null,
    val status: ScheduledJobRunStatus,
    val summary: String? = null,
    val errorDetail: String? = null,
)
