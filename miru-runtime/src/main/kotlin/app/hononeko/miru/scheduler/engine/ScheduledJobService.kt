package app.hononeko.miru.scheduler.engine

import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.persistence.model.ScheduledJobRecord
import app.hononeko.miru.persistence.model.ScheduledJobRunCursor
import app.hononeko.miru.persistence.model.ScheduledJobRunPage
import app.hononeko.miru.persistence.model.ScheduledJobRunRecord
import app.hononeko.miru.persistence.model.ScheduledJobRunStatus
import app.hononeko.miru.persistence.model.ScheduledJobTriggerType
import app.hononeko.miru.persistence.repository.ScheduledJobRepository
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import app.hononeko.miru.scheduler.CronExpression
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.scheduler.ScheduledJobView
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Leader-gated coroutine scheduler that runs code-registered [ScheduledJobDefinition]s on cron
 * schedules, tracks persistent run history, prevents overlapping executions per job, and supports
 * runtime enable/disable, schedule overrides, and manual triggers.
 */
class ScheduledJobService(
    private val repository: ScheduledJobRepository,
    definitions: List<ScheduledJobDefinition>,
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("scheduled-jobs")),
    private val zone: ZoneId = ZoneOffset.UTC,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val runRetentionCount: Int = ScheduledJobRepository.DEFAULT_RUN_RETENTION,
    private val onAutomatedJobFailed: (suspend (ScheduledJobDefinition, ScheduledJobRunRecord) -> Unit)? = null,
) : RealtimeLifecycle {
    private val logger = LoggerFactory.getLogger(ScheduledJobService::class.java)
    private val definitionsById: LinkedHashMap<String, ScheduledJobDefinition> = LinkedHashMap()
    private val jobMutexes: Map<String, Mutex>
    private val runningJobs: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val alertedFailedJobIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val rescheduleSignal = Channel<Unit>(Channel.CONFLATED)
    private val lifecycleLock = Any()
    private var loopJob: Job? = null

    init {
        for (definition in definitions) {
            require(definition.id.isNotBlank()) { "Scheduled job id cannot be blank" }
            require(definition.id !in definitionsById) { "Duplicate scheduled job id '${definition.id}'" }
            require(CronExpression.parse(definition.defaultCron).isRight()) {
                "Invalid defaultCron '${definition.defaultCron}' for job '${definition.id}'"
            }
            definitionsById[definition.id] = definition
        }
        jobMutexes = definitionsById.keys.associateWith { Mutex() }
    }

    override fun start() {
        synchronized(lifecycleLock) {
            if (loopJob?.isActive == true) return
            loopJob =
                scope.launch(CoroutineName("scheduled-jobs-loop")) {
                    withBackgroundWritePriority {
                        runSchedulerLoop()
                    }
                }
        }
    }

    override suspend fun stop() {
        val current = synchronized(lifecycleLock) { loopJob.also { loopJob = null } }
        current?.cancelAndJoin()
        alertedFailedJobIds.clear()
    }

    fun jobDisplayName(jobId: String): String = definitionsById[jobId]?.name ?: jobId

    suspend fun listJobs(): Either<MiruError, List<ScheduledJobView>> =
        either {
            val storedById = repository.findAllJobs().bind().associateBy { it.jobId }
            definitionsById.values.map { def ->
                toView(def, storedById[def.id])
            }
        }

    suspend fun listRunsPage(
        jobId: String,
        limit: Int = ScheduledJobRepository.DEFAULT_RUNS_LIMIT,
        cursor: ScheduledJobRunCursor? = null,
    ): Either<MiruError, ScheduledJobRunPage> =
        either {
            ensure(jobId in definitionsById) {
                MiruError.NotFound(resource = "Scheduled job", id = jobId)
            }
            repository.listRunsPageForJob(jobId = jobId, limit = limit, cursor = cursor).bind()
        }

    suspend fun listRuns(
        jobId: String,
        limit: Int = ScheduledJobRepository.DEFAULT_RUNS_LIMIT,
    ): Either<MiruError, List<ScheduledJobRunRecord>> =
        listRunsPage(jobId = jobId, limit = limit, cursor = null).map { it.runs }

    suspend fun updateJob(
        jobId: String,
        enabled: Boolean? = null,
        cronExpression: String? = null,
        runOnStartup: Boolean? = null,
        actor: String? = null,
    ): Either<MiruError, ScheduledJobView> =
        either {
            val definition =
                definitionsById[jobId]
                    ?: raise(MiruError.NotFound(resource = "Scheduled job", id = jobId))

            val existing = repository.findJobById(jobId).bind()
            val nowMs = clock()
            val nextEnabled = enabled ?: existing?.enabled ?: definition.defaultEnabled
            val nextCronOverride =
                when {
                    cronExpression == null -> existing?.cronExpression
                    cronExpression.isBlank() -> null
                    else -> CronExpression.parse(cronExpression).bind().expression
                }
            val nextRunOnStartup = runOnStartup ?: existing?.runOnStartup
            val effectiveCron = nextCronOverride ?: definition.defaultCron
            val parsedCron = CronExpression.parse(effectiveCron).bind()
            val nextRunAtMs =
                if (nextEnabled) {
                    parsedCron.nextRunAfter(Instant.ofEpochMilli(nowMs), zone).toEpochMilli()
                } else {
                    null
                }

            val updated =
                ScheduledJobRecord(
                    jobId = jobId,
                    enabled = nextEnabled,
                    cronExpression = nextCronOverride,
                    runOnStartup = nextRunOnStartup,
                    lastRunAtMs = existing?.lastRunAtMs,
                    lastStatus = existing?.lastStatus,
                    lastDurationMs = existing?.lastDurationMs,
                    lastSummary = existing?.lastSummary,
                    lastError = existing?.lastError,
                    nextRunAtMs = nextRunAtMs,
                    updatedAtMs = nowMs,
                )
            repository.upsertJob(updated).map {}.bind()
            rescheduleSignal.trySend(Unit)
            logger.info(
                "Scheduled job '{}' updated by '{}' (enabled={}, cron={}, runOnStartup={})",
                jobId,
                actor ?: "system",
                updated.enabled,
                updated.cronExpression ?: definition.defaultCron,
                updated.runOnStartup ?: definition.defaultRunOnStartup,
            )
            toView(definition, updated)
        }

    suspend fun triggerManualRun(
        jobId: String,
        actor: String? = null,
    ): Either<MiruError, ScheduledJobRunRecord> =
        either {
            val definition =
                definitionsById[jobId]
                    ?: raise(MiruError.NotFound(resource = "Scheduled job", id = jobId))
            ensure(definition.supportsManualRun) {
                MiruError.ValidationError("Scheduled job '$jobId' does not support manual execution")
            }
            logger.info("Scheduled job '{}' manually triggered by '{}'", jobId, actor ?: "system")
            withBackgroundWritePriority {
                either {
                    ensureSeeded(definition).map {}.bind()
                    executeJob(definition, ScheduledJobTriggerType.MANUAL, failOnConflict = true).bind()
                }
            }.bind()
        }

    private suspend fun runSchedulerLoop() {
        val startupJobs = reconcileAllJobs()
        supervisorScope {
            for (definition in startupJobs) {
                launch(CoroutineName("scheduled-job-startup-${definition.id}")) {
                    executeJob(definition, ScheduledJobTriggerType.STARTUP, failOnConflict = false)
                        .onLeft { error ->
                            logger.warn("Startup run for scheduled job '{}' failed: {}", definition.id, error.message)
                        }
                }
            }
            while (true) {
                val nowMs = clock()
                val storedById =
                    repository.findAllJobs().fold(
                        ifLeft = { error ->
                            logger.warn("Failed to read scheduled jobs state: {}", error.message)
                            withTimeoutOrNull(ERROR_BACKOFF_MS) { rescheduleSignal.receive() }
                            continue
                        },
                        ifRight = { rows -> rows.associateBy { it.jobId } },
                    )

                var soonestNextRunMs: Long? = null
                for (definition in definitionsById.values) {
                    val record = storedById[definition.id] ?: continue
                    if (!record.enabled) continue

                    val effectiveCron = record.cronExpression?.takeIf { it.isNotBlank() } ?: definition.defaultCron
                    val parsedCron =
                        CronExpression.parse(effectiveCron).getOrNull()
                            ?: CronExpression.parse(definition.defaultCron).getOrNull()
                            ?: continue

                    val scheduledAtMs = record.nextRunAtMs
                    if (scheduledAtMs == null || scheduledAtMs <= nowMs) {
                        val nextAfterNow = parsedCron.nextRunAfter(Instant.ofEpochMilli(nowMs), zone).toEpochMilli()
                        repository
                            .upsertJob(record.copy(nextRunAtMs = nextAfterNow, updatedAtMs = nowMs))
                            .onLeft { error ->
                                logger.warn("Failed to advance nextRunAtMs for job {}: {}", definition.id, error.message)
                            }
                        if (scheduledAtMs != null) {
                            launch(CoroutineName("scheduled-job-${definition.id}")) {
                                executeJob(definition, ScheduledJobTriggerType.CRON, failOnConflict = false)
                                    .onLeft { error ->
                                        logger.warn("Scheduled job '{}' failed to execute: {}", definition.id, error.message)
                                    }
                            }
                        }
                        soonestNextRunMs = minOfNullable(soonestNextRunMs, nextAfterNow)
                    } else {
                        soonestNextRunMs = minOfNullable(soonestNextRunMs, scheduledAtMs)
                    }
                }

                if (soonestNextRunMs == null) {
                    rescheduleSignal.receive()
                } else {
                    val waitMs = (soonestNextRunMs - clock()).coerceIn(MIN_SLEEP_MS, MAX_SLEEP_MS)
                    withTimeoutOrNull(waitMs) {
                        rescheduleSignal.receive()
                    }
                }
            }
        }
    }

    private suspend fun reconcileAllJobs(): List<ScheduledJobDefinition> {
        val nowMs = clock()
        val startupJobs = mutableListOf<ScheduledJobDefinition>()
        for (definition in definitionsById.values) {
            ensureSeeded(definition, nowMs).fold(
                ifLeft = { error ->
                    logger.warn("Failed to reconcile scheduled job '{}': {}", definition.id, error.message)
                },
                ifRight = { record ->
                    val effectiveRunOnStartup = record.runOnStartup ?: definition.defaultRunOnStartup
                    if (record.enabled && effectiveRunOnStartup) {
                        startupJobs += definition
                    }
                },
            )
        }
        return startupJobs
    }

    private suspend fun ensureSeeded(
        definition: ScheduledJobDefinition,
        nowMs: Long = clock(),
    ): Either<MiruError, ScheduledJobRecord> =
        either {
            val existing = repository.findJobById(definition.id).bind()
            val enabled = existing?.enabled ?: definition.defaultEnabled
            val effectiveCron = existing?.cronExpression?.takeIf { it.isNotBlank() } ?: definition.defaultCron
            val parsedCron =
                CronExpression.parse(effectiveCron).getOrNull()
                    ?: CronExpression.parse(definition.defaultCron).bind()

            val existingNext = existing?.nextRunAtMs
            val keepExistingNext =
                existingNext != null &&
                    existingNext > nowMs &&
                    parsedCron.matches(Instant.ofEpochMilli(existingNext), zone)
            val nextRunAtMs =
                when {
                    !enabled -> null
                    keepExistingNext -> existingNext
                    else -> parsedCron.nextRunAfter(Instant.ofEpochMilli(nowMs), zone).toEpochMilli()
                }

            val record =
                ScheduledJobRecord(
                    jobId = definition.id,
                    enabled = enabled,
                    cronExpression = existing?.cronExpression,
                    runOnStartup = existing?.runOnStartup,
                    lastRunAtMs = existing?.lastRunAtMs,
                    lastStatus = existing?.lastStatus,
                    lastDurationMs = existing?.lastDurationMs,
                    lastSummary = existing?.lastSummary,
                    lastError = existing?.lastError,
                    nextRunAtMs = nextRunAtMs,
                    updatedAtMs = if (existing == null || existing.nextRunAtMs != nextRunAtMs) nowMs else existing.updatedAtMs,
                )
            if (existing == null || existing.nextRunAtMs != nextRunAtMs) {
                repository.upsertJob(record).bind()
            } else {
                existing
            }
        }

    private suspend fun executeJob(
        definition: ScheduledJobDefinition,
        triggerType: ScheduledJobTriggerType,
        failOnConflict: Boolean,
    ): Either<MiruError, ScheduledJobRunRecord> {
        val mutex = jobMutexes.getValue(definition.id)
        if (!mutex.tryLock()) {
            return if (failOnConflict) {
                Either.Left(MiruError.Conflict("Scheduled job '${definition.id}' is already running"))
            } else {
                logger.debug("Skipping overlapping {} run for job '{}'", triggerType, definition.id)
                Either.Left(MiruError.Conflict("Scheduled job '${definition.id}' is already running"))
            }
        }

        runningJobs.add(definition.id)
        val startedAtMs = clock()
        val runId = idGenerator()
        val initialRun =
            ScheduledJobRunRecord(
                id = runId,
                jobId = definition.id,
                triggerType = triggerType,
                startedAtMs = startedAtMs,
                status = ScheduledJobRunStatus.RUNNING,
            )
        repository.insertRun(initialRun).onLeft { error ->
            logger.warn("Failed to record start of job '{}': {}", definition.id, error.message)
        }

        var notifyRun: ScheduledJobRunRecord? = null
        val completedRun =
            try {
                val outcome =
                    try {
                        definition.execute(triggerType)
                    } catch (e: CancellationException) {
                        val cancelledAtMs = clock()
                        val cancelledRun =
                            initialRun.copy(
                                finishedAtMs = cancelledAtMs,
                                durationMs = (cancelledAtMs - startedAtMs).coerceAtLeast(0L),
                                status = ScheduledJobRunStatus.CANCELLED,
                                errorDetail = "Cancelled",
                            )
                        withContext(NonCancellable) {
                            persistCompletion(definition, cancelledRun)
                        }
                        throw e
                    } catch (e: Exception) {
                        logger.warn("Unhandled exception while running scheduled job '{}'", definition.id, e)
                        Either.Left(
                            MiruError.InternalError(
                                message = sanitizeJobErrorDetail(e.message, fallback = e::class.simpleName ?: "Unexpected error"),
                                cause = e,
                            ),
                        )
                    }

                val finishedAtMs = clock()
                val durationMs = (finishedAtMs - startedAtMs).coerceAtLeast(0L)
                val finishedRun =
                    outcome.fold(
                        ifLeft = { error ->
                            val sanitizedError = sanitizeJobErrorDetail(error.message)
                            logger.warn(
                                "Scheduled job '{}' failed ({}) {}",
                                definition.id,
                                sanitizedError,
                                kv("durationMs", durationMs),
                            )
                            initialRun.copy(
                                finishedAtMs = finishedAtMs,
                                durationMs = durationMs,
                                status = ScheduledJobRunStatus.FAILED,
                                summary = null,
                                errorDetail = sanitizedError,
                            )
                        },
                        ifRight = { summary ->
                            logger.info(
                                "Scheduled job '{}' succeeded: {} {}",
                                definition.id,
                                summary,
                                kv("durationMs", durationMs),
                            )
                            initialRun.copy(
                                finishedAtMs = finishedAtMs,
                                durationMs = durationMs,
                                status = ScheduledJobRunStatus.SUCCEEDED,
                                summary = summary,
                                errorDetail = null,
                            )
                        },
                    )
                if (persistCompletion(definition, finishedRun)) {
                    notifyRun = finishedRun
                }
                finishedRun
            } finally {
                runningJobs.remove(definition.id)
                mutex.unlock()
            }
        notifyAutomatedFailureIfNeeded(definition, notifyRun)
        return Either.Right(completedRun)
    }

    private suspend fun notifyAutomatedFailureIfNeeded(
        definition: ScheduledJobDefinition,
        failedRun: ScheduledJobRunRecord?,
    ) {
        val callback = onAutomatedJobFailed ?: return
        if (failedRun == null) return
        Either
            .catch { callback(definition, failedRun) }
            .onLeft { err ->
                logger.warn(
                    "Failed to dispatch automated failure notification for job '{}': {}",
                    definition.id,
                    err.message,
                )
            }
    }

    private suspend fun persistCompletion(
        definition: ScheduledJobDefinition,
        completedRun: ScheduledJobRunRecord,
    ): Boolean {
        repository.updateRun(completedRun).onLeft { error ->
            logger.warn("Failed to update run '{}' for job '{}': {}", completedRun.id, definition.id, error.message)
        }
        val existingResult = repository.findJobById(definition.id)
        val existing = existingResult.getOrNull()
        val previousStatus = existing?.lastStatus
        val shouldNotifyAutomatedFailure =
            when {
                completedRun.status == ScheduledJobRunStatus.SUCCEEDED -> {
                    alertedFailedJobIds.remove(definition.id)
                    false
                }
                completedRun.status == ScheduledJobRunStatus.FAILED &&
                    completedRun.triggerType != ScheduledJobTriggerType.MANUAL &&
                    definition.notifyAdminsOnAutomatedFailure -> {
                    previousStatus != ScheduledJobRunStatus.FAILED && alertedFailedJobIds.add(definition.id)
                }
                else -> false
            }
        val nowMs = completedRun.finishedAtMs ?: clock()
        val enabled = existing?.enabled ?: definition.defaultEnabled
        val effectiveCron = existing?.cronExpression?.takeIf { it.isNotBlank() } ?: definition.defaultCron
        val nextRunAtMs =
            if (enabled) {
                existing?.nextRunAtMs?.takeIf { it > nowMs }
                    ?: CronExpression.parse(effectiveCron).getOrNull()?.nextRunAfter(Instant.ofEpochMilli(nowMs), zone)?.toEpochMilli()
            } else {
                null
            }
        val updatedJob =
            ScheduledJobRecord(
                jobId = definition.id,
                enabled = enabled,
                cronExpression = existing?.cronExpression,
                runOnStartup = existing?.runOnStartup,
                lastRunAtMs = completedRun.startedAtMs,
                lastStatus = completedRun.status,
                lastDurationMs = completedRun.durationMs,
                lastSummary = completedRun.summary,
                lastError = completedRun.errorDetail,
                nextRunAtMs = nextRunAtMs,
                updatedAtMs = nowMs,
            )
        repository.upsertJob(updatedJob).onLeft { error ->
            logger.warn("Failed to update job state for '{}': {}", definition.id, error.message)
        }
        repository.pruneRunsForJob(definition.id, keepLatest = runRetentionCount).onLeft { error ->
            logger.warn("Failed to prune runs for job '{}': {}", definition.id, error.message)
        }
        return shouldNotifyAutomatedFailure
    }

    private fun toView(
        definition: ScheduledJobDefinition,
        record: ScheduledJobRecord?,
    ): ScheduledJobView {
        val enabled = record?.enabled ?: definition.defaultEnabled
        val effectiveCron = record?.cronExpression?.takeIf { it.isNotBlank() } ?: definition.defaultCron
        val parsedCron =
            CronExpression.parse(effectiveCron).getOrNull()
                ?: CronExpression.parse(definition.defaultCron).getOrNull()
        val storedNext = record?.nextRunAtMs
        val nextRunAtMs =
            when {
                !enabled -> null
                storedNext != null && (parsedCron == null || parsedCron.matches(Instant.ofEpochMilli(storedNext), zone)) ->
                    storedNext
                else ->
                    parsedCron
                        ?.nextRunAfter(Instant.ofEpochMilli(clock()), zone)
                        ?.toEpochMilli()
            }
        return ScheduledJobView(
            id = definition.id,
            name = definition.name,
            description = definition.description,
            category = definition.category,
            enabled = enabled,
            cronExpression = effectiveCron,
            defaultCronExpression = definition.defaultCron,
            runOnStartup = record?.runOnStartup ?: definition.defaultRunOnStartup,
            defaultRunOnStartup = definition.defaultRunOnStartup,
            isRunning = definition.id in runningJobs,
            supportsManualRun = definition.supportsManualRun,
            lastRunAtMs = record?.lastRunAtMs,
            lastStatus = record?.lastStatus,
            lastDurationMs = record?.lastDurationMs,
            lastSummary = record?.lastSummary,
            lastError = record?.lastError,
            nextRunAtMs = nextRunAtMs,
        )
    }

    companion object {
        private const val MIN_SLEEP_MS = 10L
        private const val MAX_SLEEP_MS = 60_000L
        private const val ERROR_BACKOFF_MS = 5_000L
        internal const val MAX_ERROR_DETAIL_CHARS = 256
    }
}

fun sanitizeJobErrorDetail(
    raw: String?,
    fallback: String = "Unexpected error",
): String {
    val cleaned =
        raw
            ?.replace(Regex("""[\r\n\t]+"""), " ")
            ?.filter { ch -> ch.code >= 0x20 && ch.code != 0x7F }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: fallback
    val maxChars = ScheduledJobService.MAX_ERROR_DETAIL_CHARS
    return if (cleaned.length > maxChars) cleaned.take(maxChars - 3) + "..." else cleaned
}

private fun minOfNullable(
    a: Long?,
    b: Long,
): Long = if (a == null || b < a) b else a
