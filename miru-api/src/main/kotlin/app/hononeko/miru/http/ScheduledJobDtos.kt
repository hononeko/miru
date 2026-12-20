package app.hononeko.miru.http

import app.hononeko.miru.persistence.model.ScheduledJobRunRecord
import app.hononeko.miru.scheduler.ScheduledJobView
import kotlinx.serialization.Serializable

@Serializable
data class ScheduledJobDto(
    val id: String,
    val name: String,
    val description: String,
    val category: String,
    val enabled: Boolean,
    val cronExpression: String,
    val defaultCronExpression: String,
    val runOnStartup: Boolean = false,
    val defaultRunOnStartup: Boolean = false,
    val isRunning: Boolean,
    val supportsManualRun: Boolean,
    val lastRunAtMs: Long? = null,
    val lastStatus: String? = null,
    val lastDurationMs: Long? = null,
    val lastSummary: String? = null,
    val lastError: String? = null,
    val nextRunAtMs: Long? = null,
)

@Serializable
data class ScheduledJobsResponse(
    val jobs: List<ScheduledJobDto>,
)

@Serializable
data class ScheduledJobRunDto(
    val id: String,
    val jobId: String,
    val triggerType: String,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
    val durationMs: Long? = null,
    val status: String,
    val summary: String? = null,
    val errorDetail: String? = null,
)

@Serializable
data class ScheduledJobRunsResponse(
    val runs: List<ScheduledJobRunDto>,
    val nextCursor: String? = null,
    val hasMore: Boolean = false,
)

@Serializable
data class UpdateScheduledJobRequest(
    val enabled: Boolean? = null,
    val cronExpression: String? = null,
    val runOnStartup: Boolean? = null,
)

fun ScheduledJobView.toDto(): ScheduledJobDto =
    ScheduledJobDto(
        id = id,
        name = name,
        description = description,
        category = category,
        enabled = enabled,
        cronExpression = cronExpression,
        defaultCronExpression = defaultCronExpression,
        runOnStartup = runOnStartup,
        defaultRunOnStartup = defaultRunOnStartup,
        isRunning = isRunning,
        supportsManualRun = supportsManualRun,
        lastRunAtMs = lastRunAtMs,
        lastStatus = lastStatus?.name,
        lastDurationMs = lastDurationMs,
        lastSummary = lastSummary,
        lastError = lastError,
        nextRunAtMs = nextRunAtMs,
    )

fun ScheduledJobRunRecord.toDto(): ScheduledJobRunDto =
    ScheduledJobRunDto(
        id = id,
        jobId = jobId,
        triggerType = triggerType.name,
        startedAtMs = startedAtMs,
        finishedAtMs = finishedAtMs,
        durationMs = durationMs,
        status = status.name,
        summary = summary,
        errorDetail = errorDetail,
    )
