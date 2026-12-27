package app.hononeko.miru.importer.core

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.domain.error.toProblemDetails
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

val DEFAULT_SHUTDOWN_JOIN_TIMEOUT: Duration = 3.seconds
val DEFAULT_CANCEL_JOIN_TIMEOUT: Duration = 2.seconds
const val DEFAULT_COMPLETED_JOB_TTL_MS: Long = 60L * 60L * 1000L
const val DEFAULT_MAX_RETAINED_FINISHED_JOBS: Int = 50

/** Lifecycle status of an asynchronous background job managed by [BackgroundJobRegistry]. */
enum class BackgroundJobStatus {
    QUEUED,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
    ;

    val isActive: Boolean
        get() = this == QUEUED || this == RUNNING

    val isTerminal: Boolean
        get() = !isActive
}

/** Immutable point-in-time snapshot of a job tracked by [BackgroundJobRegistry]. */
data class BackgroundJobSnapshot<TProgress, TReport>(
    val jobId: String,
    val status: BackgroundJobStatus,
    val progress: TProgress,
    val report: TReport? = null,
    val error: ProblemDetails? = null,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
)

/** Execution handle supplied to a background job's `execute` block. */
class BackgroundJobContext<TProgress>(
    val jobId: String,
    private val onProgress: (TProgress) -> Unit,
) {
    fun updateProgress(progress: TProgress) {
        onProgress(progress)
    }
}

/** Timing & result metadata passed to completion webhook factories. */
data class BackgroundJobCompletion<TReport>(
    val jobId: String,
    val report: TReport,
    val startedAtMs: Long,
    val finishedAtMs: Long,
) {
    val durationMs: Long
        get() = (finishedAtMs - startedAtMs).coerceAtLeast(0L)
}

/** Timing & error metadata passed to failure webhook factories. */
data class BackgroundJobFailure(
    val jobId: String,
    val problem: ProblemDetails,
    val startedAtMs: Long,
    val finishedAtMs: Long,
) {
    val durationMs: Long
        get() = (finishedAtMs - startedAtMs).coerceAtLeast(0L)
}

/** Single-flight exclusion lease descriptor for mutating background jobs. */
data class BackgroundJobLeaseSpec(
    val operationLabel: String,
    val ownerToken: String,
)

/** Submission descriptor configuring execution, locking, progress, and lifecycle hooks for one job. */
data class BackgroundJobSpec<TProgress, TReport>(
    val jobId: String? = null,
    val initialProgress: TProgress,
    val leaseSpec: BackgroundJobLeaseSpec? = null,
    val useBackgroundWritePriority: Boolean = true,
    val cancelledMessage: String,
    val unexpectedErrorMessage: String,
    val logLabel: String,
    val sanitizeUnexpectedError: ((Throwable) -> Pair<String, Throwable?>)? = null,
    val shouldBypassProgressThrottle: (previous: TProgress, next: TProgress) -> Boolean = { _, _ -> false },
    val finalizeProgress: (current: TProgress, report: TReport) -> TProgress = { current, _ -> current },
    val onBeforeStart: (Raise<MiruError>.() -> Unit)? = null,
    val onRegistered: ((jobId: String, coroutineJob: Job) -> Unit)? = null,
    val onBeforeCompleted: (suspend (jobId: String, report: TReport) -> Unit)? = null,
    val onCompletedWebhook: ((BackgroundJobCompletion<TReport>) -> WebhookEvent?)? = null,
    val onCompletedNotification: ((BackgroundJobCompletion<TReport>) -> UserNotification?)? = null,
    val onFailed: ((jobId: String, finishedAtMs: Long, cancelled: Boolean) -> Unit)? = null,
    val onFailedWebhook: ((BackgroundJobFailure) -> WebhookEvent?)? = null,
    val onFailedNotification: ((BackgroundJobFailure, Boolean) -> UserNotification?)? = null,
    val onRemoved: ((jobId: String) -> Unit)? = null,
    val execute: suspend (BackgroundJobContext<TProgress>) -> Either<MiruError, TReport>,
)

/**
 * Shared asynchronous background job registry backing Miru's importer and reconciliation job
 * managers. Centralizes re-creatable coroutine scope lifecycle, [ImportOperationCoordinator]
 * single-flight leases, [withBackgroundWritePriority] SQLite write admission, cooperative
 * cancellation, bounded shutdown drain, TTL + max-count eviction, [NonCancellable] failure
 * recording, [MiruError] -> [ProblemDetails] mapping, progress throttling, and webhook hooks.
 */
@Suppress("LongParameterList")
class BackgroundJobRegistry<TProgress, TReport>(
    private val scopeName: String,
    private val resourceName: String,
    private val shuttingDownMessage: String,
    private val maxConcurrentJobs: Int? = null,
    private val concurrencyConflictMessage: String = "Another background job is already running; wait for it to finish or cancel it first.",
    private val completedJobTtlMs: Long = DEFAULT_COMPLETED_JOB_TTL_MS,
    private val maxRetainedFinishedJobs: Int = DEFAULT_MAX_RETAINED_FINISHED_JOBS,
    private val progressThrottleMs: Long = 0L,
    private val cancelJoinTimeout: Duration = DEFAULT_CANCEL_JOIN_TIMEOUT,
    private val shutdownJoinTimeout: Duration = DEFAULT_SHUTDOWN_JOIN_TIMEOUT,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val parentScope: CoroutineScope? = null,
    private val webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    private val userNotificationEmitter: UserNotificationEmitter = UserNotificationEmitter.Noop,
    private val importCoordinator: ImportOperationCoordinator = ImportOperationCoordinator(),
    internal val stateLock: Any = Any(),
    private val onJobEvicted: (jobId: String) -> Unit = {},
    private val logger: Logger = LoggerFactory.getLogger(BackgroundJobRegistry::class.java),
) {
    private var activeScope: CoroutineScope = createActiveScope()
    private val jobs = ConcurrentHashMap<String, JobEntry<TProgress, TReport>>()

    @Volatile
    private var stopped: Boolean = false

    val isStopped: Boolean
        get() = stopped

    private class JobEntry<TProgress, TReport>(
        val jobId: String,
        val startedAtMs: Long,
        initialProgress: TProgress,
        val lease: ImportOperationCoordinator.Lease?,
        val cancelledMessage: String,
        val onFailed: ((jobId: String, finishedAtMs: Long, cancelled: Boolean) -> Unit)?,
        val onFailedWebhook: ((BackgroundJobFailure) -> WebhookEvent?)?,
        val onFailedNotification: ((BackgroundJobFailure, Boolean) -> UserNotification?)?,
        val onRemoved: ((jobId: String) -> Unit)?,
    ) {
        @Volatile
        var status: BackgroundJobStatus = BackgroundJobStatus.QUEUED

        @Volatile
        var progress: TProgress = initialProgress

        @Volatile
        var report: TReport? = null

        @Volatile
        var error: ProblemDetails? = null

        @Volatile
        var finishedAtMs: Long? = null

        @Volatile
        var coroutineJob: Job? = null

        var lastProgressUpdateMs: Long = Long.MIN_VALUE
        var finalizing: Boolean = false

        fun snapshot(): BackgroundJobSnapshot<TProgress, TReport> =
            BackgroundJobSnapshot(
                jobId = jobId,
                status = status,
                progress = progress,
                report = report,
                error = error,
                startedAtMs = startedAtMs,
                finishedAtMs = finishedAtMs,
            )
    }

    private fun createActiveScope(): CoroutineScope {
        val parent = parentScope
        return if (parent != null) {
            CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
        } else {
            CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName(scopeName))
        }
    }

    /** Submits a new background job, acquiring any configured coordinator lease before launching. */
    fun submit(spec: BackgroundJobSpec<TProgress, TReport>): Either<MiruError, BackgroundJobSnapshot<TProgress, TReport>> =
        either {
            ensure(!stopped) { MiruError.Conflict(shuttingDownMessage) }
            purgeExpired()

            val nowMs = clock()
            val jobId = spec.jobId ?: idGenerator()

            val (entry, lazyJob) =
                synchronized(stateLock) {
                    ensure(!stopped && activeScope.isActive) { MiruError.Conflict(shuttingDownMessage) }
                    if (maxConcurrentJobs != null) {
                        val activeCount = jobs.values.count { it.status.isActive }
                        ensure(activeCount < maxConcurrentJobs) { MiruError.Conflict(concurrencyConflictMessage) }
                    }
                    spec.onBeforeStart?.invoke(this)
                    val lease =
                        spec.leaseSpec?.let { leaseSpec ->
                            importCoordinator.tryAcquire(leaseSpec.operationLabel, leaseSpec.ownerToken).bind()
                        }
                    val createdEntry =
                        JobEntry<TProgress, TReport>(
                            jobId = jobId,
                            startedAtMs = nowMs,
                            initialProgress = spec.initialProgress,
                            lease = lease,
                            cancelledMessage = spec.cancelledMessage,
                            onFailed = spec.onFailed,
                            onFailedWebhook = spec.onFailedWebhook,
                            onFailedNotification = spec.onFailedNotification,
                            onRemoved = spec.onRemoved,
                        )
                    val createdJob =
                        activeScope.launch(start = CoroutineStart.LAZY) {
                            try {
                                executeJob(createdEntry, spec)
                            } finally {
                                createdEntry.lease?.release()
                            }
                        }
                    createdJob.invokeOnCompletion { createdEntry.lease?.release() }
                    createdEntry.coroutineJob = createdJob
                    jobs[jobId] = createdEntry
                    spec.onRegistered?.invoke(jobId, createdJob)
                    createdEntry to createdJob
                }

            val initialSnapshot = entry.snapshot()
            lazyJob.start()
            initialSnapshot
        }

    /** Returns the current job snapshot for [jobId] if present and matching [predicate]. */
    fun get(
        jobId: String,
        predicate: (String) -> Boolean = { true },
    ): Either<MiruError, BackgroundJobSnapshot<TProgress, TReport>> {
        purgeExpired()
        val entry =
            jobs[jobId]?.takeIf { predicate(it.jobId) }
                ?: return Either.Left(MiruError.NotFound(resourceName, jobId))
        return Either.Right(entry.snapshot())
    }

    /** Returns the current snapshot without raising if missing (caller should purge if needed). */
    fun getOrNull(jobId: String): BackgroundJobSnapshot<TProgress, TReport>? = jobs[jobId]?.snapshot()

    /** Returns true if any active (`QUEUED` or `RUNNING`) job matches [predicate]. */
    fun hasActiveJob(predicate: (String) -> Boolean = { true }): Boolean =
        synchronized(stateLock) {
            jobs.values.any { it.status.isActive && predicate(it.jobId) }
        }

    /** Removes a specific job entry from the registry and notifies [onJobEvicted]. */
    fun evict(jobId: String) {
        val removed =
            synchronized(stateLock) {
                jobs.remove(jobId)
            }
        if (removed != null) {
            onJobEvicted(jobId)
        }
    }

    /**
     * Cooperatively cancels [jobId] and awaits termination up to [cancelJoinTimeout], leaving the
     * terminal snapshot in the registry so callers can inspect the `CANCELLED` status.
     */
    suspend fun cancel(
        jobId: String,
        predicate: (String) -> Boolean = { true },
    ): Either<MiruError, BackgroundJobSnapshot<TProgress, TReport>> =
        either {
            val entry =
                jobs[jobId]?.takeIf { predicate(it.jobId) }
                    ?: raise(MiruError.NotFound(resourceName, jobId))
            cancelEntry(entry)
            entry.snapshot()
        }

    /**
     * Cancels [jobId] (if present) and returns the underlying [Job] only if it did not finish
     * within [cancelJoinTimeout], allowing callers to defer resource cleanup until completion.
     */
    suspend fun cancelAndAwaitIncomplete(jobId: String): Job? {
        val entry = jobs[jobId] ?: return null
        val coroutineJob = cancelEntry(entry)
        return if (coroutineJob != null && !coroutineJob.isCompleted) coroutineJob else null
    }

    /** Cooperatively cancels [jobId] if active and removes its snapshot from the registry. */
    suspend fun cancelOrDelete(
        jobId: String,
        predicate: (String) -> Boolean = { true },
    ): Either<MiruError, Unit> =
        either {
            val entry =
                jobs[jobId]?.takeIf { predicate(it.jobId) }
                    ?: raise(MiruError.NotFound(resourceName, jobId))

            val coroutineJob = cancelEntry(entry)
            fun finishRemoval() {
                entry.lease?.release()
                val removed =
                    synchronized(stateLock) {
                        val didRemove = jobs.remove(jobId, entry)
                        entry.onRemoved?.invoke(jobId)
                        didRemove
                    }
                if (removed) {
                    onJobEvicted(jobId)
                }
            }
            if (coroutineJob == null || coroutineJob.isCompleted) {
                finishRemoval()
            } else {
                coroutineJob.invokeOnCompletion { finishRemoval() }
            }
        }

    /** Re-enables job submissions and recreates the child scope if previously stopped. */
    fun start() {
        synchronized(stateLock) {
            stopped = false
            if (!activeScope.isActive) {
                activeScope = createActiveScope()
            }
        }
    }

    /**
     * Cancels all running jobs, drains up to [shutdownJoinTimeout], cancels the child scope,
     * releases completed leases, and clears retained snapshots. Returns any jobs still incomplete
     * after the join timeout so callers can defer cleanup of associated external resources.
     */
    suspend fun stop(): Map<String, Job> {
        val stopState = beginStop()
        stopState.jobsToCancel.forEach { it.cancel() }
        withTimeoutOrNull(shutdownJoinTimeout) {
            stopState.jobsToCancel.forEach { it.join() }
        }
        stopState.scopeToCancel.cancel()
        return finishStop()
    }

    /** Removes all finished jobs whose retention TTL has elapsed. */
    fun purgeExpired() {
        val nowMs = clock()
        val removedIds = mutableListOf<String>()
        synchronized(stateLock) {
            val iterator = jobs.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                val finishedAt = entry.finishedAtMs
                if (finishedAt != null && nowMs - finishedAt >= completedJobTtlMs) {
                    iterator.remove()
                    removedIds += entry.jobId
                }
            }
        }
        removedIds.forEach(onJobEvicted)
    }

    private suspend fun cancelEntry(entry: JobEntry<TProgress, TReport>): Job? {
        val coroutineJob = entry.coroutineJob
        if (coroutineJob != null && coroutineJob.isActive) {
            coroutineJob.cancel()
            withTimeoutOrNull(cancelJoinTimeout) {
                coroutineJob.join()
            }
        }
        if (coroutineJob == null || coroutineJob.isCompleted) {
            markPreStartCancelledIfActive(entry)
        }
        return coroutineJob
    }

    private fun markPreStartCancelledIfActive(entry: JobEntry<TProgress, TReport>) {
        val shouldEvict =
            synchronized(stateLock) {
                if (entry.finalizing || entry.status.isTerminal) {
                    false
                } else {
                    entry.finalizing = true
                    val finishedAtMs = clock()
                    entry.error = MiruError.Conflict(entry.cancelledMessage).toProblemDetails()
                    entry.finishedAtMs = finishedAtMs
                    entry.lease?.release()
                    entry.onFailed?.invoke(entry.jobId, finishedAtMs, true)
                    entry.status = BackgroundJobStatus.CANCELLED
                    true
                }
            }
        if (shouldEvict) {
            evictExcessFinishedJobs()
        }
    }

    private suspend fun executeJob(
        entry: JobEntry<TProgress, TReport>,
        spec: BackgroundJobSpec<TProgress, TReport>,
    ) {
        synchronized(stateLock) {
            if (entry.status == BackgroundJobStatus.QUEUED) {
                entry.status = BackgroundJobStatus.RUNNING
            }
        }
        val context =
            BackgroundJobContext<TProgress>(
                jobId = entry.jobId,
                onProgress = { nextProgress -> updateProgress(entry, nextProgress, spec.shouldBypassProgressThrottle) },
            )
        val outcome =
            try {
                Either.catch {
                    if (spec.useBackgroundWritePriority) {
                        withBackgroundWritePriority { spec.execute(context) }
                    } else {
                        spec.execute(context)
                    }
                }
            } catch (ex: CancellationException) {
                withContext(NonCancellable) {
                    markJobFailed(
                        entry = entry,
                        problem = MiruError.Conflict(spec.cancelledMessage).toProblemDetails(),
                        terminalStatus = BackgroundJobStatus.CANCELLED,
                        emitWebhook = false,
                    )
                }
                throw ex
            }

        outcome.fold(
            ifLeft = { throwable ->
                val (message, loggedCause) =
                    spec.sanitizeUnexpectedError?.invoke(throwable)
                        ?: ((throwable.message ?: spec.unexpectedErrorMessage) to throwable)
                if (loggedCause != null) {
                    logger.error("Unexpected failure during async {} job '{}'", spec.logLabel, entry.jobId, loggedCause)
                } else {
                    logger.error(
                        "Unexpected failure during async {} job '{}' ({}: {})",
                        spec.logLabel,
                        entry.jobId,
                        throwable::class.simpleName,
                        message,
                    )
                }
                val problem = MiruError.InternalError(message = message, cause = loggedCause).toProblemDetails()
                withContext(NonCancellable) {
                    markJobFailed(
                        entry = entry,
                        problem = problem,
                        terminalStatus = BackgroundJobStatus.FAILED,
                        emitWebhook = true,
                    )
                }
            },
            ifRight = { result ->
                handleJobResult(entry, spec, result)
            },
        )
    }

    private suspend fun handleJobResult(
        entry: JobEntry<TProgress, TReport>,
        spec: BackgroundJobSpec<TProgress, TReport>,
        result: Either<MiruError, TReport>,
    ) {
        result.fold(
            ifLeft = { error ->
                if (error is MiruError.PersistenceError || error is MiruError.InternalError) {
                    val cause = (error as? MiruError.InternalError)?.cause ?: (error as? MiruError.PersistenceError)?.cause
                    logger.error("{} job '{}' failed: {}", spec.logLabel, entry.jobId, error.message, cause)
                }
                withContext(NonCancellable) {
                    markJobFailed(
                        entry = entry,
                        problem = error.toProblemDetails(),
                        terminalStatus = BackgroundJobStatus.FAILED,
                        emitWebhook = true,
                    )
                }
            },
            ifRight = { report ->
                withContext(NonCancellable) {
                    val claimed =
                        synchronized(stateLock) {
                            if (entry.finalizing || entry.status.isTerminal) {
                                false
                            } else {
                                entry.finalizing = true
                                true
                            }
                        }
                    if (!claimed) return@withContext
                    spec.onBeforeCompleted?.invoke(entry.jobId, report)
                    val finishedAtMs = clock()
                    val completion =
                        BackgroundJobCompletion(
                            jobId = entry.jobId,
                            report = report,
                            startedAtMs = entry.startedAtMs,
                            finishedAtMs = finishedAtMs,
                        )
                    spec.onCompletedWebhook?.invoke(completion)?.let { webhookEmitter.emit(it) }
                    synchronized(stateLock) {
                        entry.progress = spec.finalizeProgress(entry.progress, report)
                        entry.report = report
                        entry.finishedAtMs = finishedAtMs
                        entry.lease?.release()
                        entry.status = BackgroundJobStatus.COMPLETED
                    }
                    spec.onCompletedNotification?.invoke(completion)?.let { userNotificationEmitter.emit(it) }
                    evictExcessFinishedJobs()
                }
            },
        )
    }

    private fun markJobFailed(
        entry: JobEntry<TProgress, TReport>,
        problem: ProblemDetails,
        terminalStatus: BackgroundJobStatus,
        emitWebhook: Boolean,
    ) {
        val claimed =
            synchronized(stateLock) {
                if (entry.finalizing || entry.status.isTerminal) {
                    false
                } else {
                    entry.finalizing = true
                    true
                }
            }
        if (!claimed) return

        val finishedAtMs = clock()
        val failure =
            BackgroundJobFailure(
                jobId = entry.jobId,
                problem = problem,
                startedAtMs = entry.startedAtMs,
                finishedAtMs = finishedAtMs,
            )
        if (emitWebhook) {
            entry.onFailedWebhook?.invoke(failure)?.let { webhookEmitter.emit(it) }
        }
        val cancelled = terminalStatus == BackgroundJobStatus.CANCELLED
        synchronized(stateLock) {
            entry.error = problem
            entry.finishedAtMs = finishedAtMs
            entry.lease?.release()
            entry.onFailed?.invoke(entry.jobId, finishedAtMs, cancelled)
            entry.status = terminalStatus
        }
        entry.onFailedNotification?.invoke(failure, cancelled)?.let { userNotificationEmitter.emit(it) }
        evictExcessFinishedJobs()
    }

    private fun updateProgress(
        entry: JobEntry<TProgress, TReport>,
        nextProgress: TProgress,
        shouldBypassThrottle: (TProgress, TProgress) -> Boolean,
    ) {
        if (progressThrottleMs <= 0L) {
            entry.progress = nextProgress
            return
        }
        val nowMs = clock()
        synchronized(stateLock) {
            val previous = entry.progress
            val elapsed = nowMs - entry.lastProgressUpdateMs
            val shouldApply =
                entry.lastProgressUpdateMs == Long.MIN_VALUE ||
                    elapsed >= progressThrottleMs ||
                    shouldBypassThrottle(previous, nextProgress)
            if (shouldApply) {
                entry.progress = nextProgress
                entry.lastProgressUpdateMs = nowMs
            }
        }
    }

    private fun evictExcessFinishedJobs() {
        val removedIds = mutableListOf<String>()
        synchronized(stateLock) {
            val finished =
                jobs.values
                    .filter { it.status.isTerminal }
                    .sortedBy { it.finishedAtMs ?: Long.MAX_VALUE }
            val overflow = finished.size - maxRetainedFinishedJobs
            if (overflow > 0) {
                finished.take(overflow).forEach { entry ->
                    if (jobs.remove(entry.jobId, entry)) {
                        removedIds += entry.jobId
                    }
                }
            }
        }
        removedIds.forEach(onJobEvicted)
    }

    private data class StopHandle(
        val scopeToCancel: CoroutineScope,
        val jobsToCancel: List<Job>,
    )

    private fun beginStop(): StopHandle =
        synchronized(stateLock) {
            stopped = true
            StopHandle(
                scopeToCancel = activeScope,
                jobsToCancel = jobs.values.mapNotNull { it.coroutineJob },
            )
        }

    private fun finishStop(): Map<String, Job> {
        val removedIds = mutableListOf<String>()
        val incomplete = LinkedHashMap<String, Job>()
        synchronized(stateLock) {
            if (!stopped) return emptyMap()
            jobs.values.forEach { entry ->
                val job = entry.coroutineJob
                if (job == null || job.isCompleted) {
                    entry.lease?.release()
                } else {
                    incomplete[entry.jobId] = job
                }
                removedIds += entry.jobId
            }
            jobs.clear()
        }
        removedIds.forEach(onJobEvicted)
        return incomplete
    }

    companion object {
        /**
         * Stops multiple registries concurrently within a single bounded [joinTimeout], ensuring
         * all registries reject new submissions before draining and cancelling scopes together.
         */
        suspend fun stopAll(
            vararg registries: BackgroundJobRegistry<*, *>,
            joinTimeout: Duration = DEFAULT_SHUTDOWN_JOIN_TIMEOUT,
        ) {
            val handles = registries.map { it.beginStop() }
            val allJobs = handles.flatMap { it.jobsToCancel }
            allJobs.forEach { it.cancel() }
            withTimeoutOrNull(joinTimeout) {
                allJobs.forEach { it.join() }
            }
            handles.forEach { it.scopeToCancel.cancel() }
            registries.forEach { it.finishStop() }
        }
    }
}
