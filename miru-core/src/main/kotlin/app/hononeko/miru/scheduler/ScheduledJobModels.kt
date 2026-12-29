package app.hononeko.miru.scheduler

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ScheduledJobRunStatus
import app.hononeko.miru.persistence.model.ScheduledJobTriggerType
import arrow.core.Either

data class ScheduledJobDefinition(
    val id: String,
    val name: String,
    val description: String,
    val category: String,
    val defaultCron: String,
    val defaultEnabled: Boolean = true,
    val supportsManualRun: Boolean = true,
    val defaultRunOnStartup: Boolean = false,
    val notifyAdminsOnAutomatedFailure: Boolean = true,
    val action: suspend () -> Either<MiruError, String> = { Either.Right("") },
    val triggeredAction: (suspend (ScheduledJobTriggerType) -> Either<MiruError, String>)? = null,
) {
    suspend fun execute(triggerType: ScheduledJobTriggerType): Either<MiruError, String> =
        triggeredAction?.invoke(triggerType) ?: action()
}

data class ScheduledJobView(
    val id: String,
    val name: String,
    val description: String,
    val category: String,
    val enabled: Boolean,
    val cronExpression: String,
    val defaultCronExpression: String,
    val runOnStartup: Boolean,
    val defaultRunOnStartup: Boolean,
    val isRunning: Boolean,
    val supportsManualRun: Boolean,
    val lastRunAtMs: Long?,
    val lastStatus: ScheduledJobRunStatus?,
    val lastDurationMs: Long?,
    val lastSummary: String?,
    val lastError: String?,
    val nextRunAtMs: Long?,
)
