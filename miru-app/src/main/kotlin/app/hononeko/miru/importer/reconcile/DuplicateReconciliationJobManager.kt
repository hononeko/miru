package app.hononeko.miru.importer.reconcile

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.ProblemDetails
import app.hononeko.miru.http.toProblemDetails
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.core.ImportOperationCoordinator
import arrow.core.Either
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
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

private val SHUTDOWN_JOIN_TIMEOUT = 3.seconds
private val CANCEL_JOIN_TIMEOUT = 2.seconds
private const val DEFAULT_PREVIEW_TTL_MS = 30L * 60L * 1000L
private const val DEFAULT_COMPLETED_JOB_TTL_MS = 60L * 60L * 1000L
private const val DEFAULT_MAX_RETAINED_PREVIEWS = 10
private const val DEFAULT_MAX_RETAINED_JOBS = 50

/**
 * Coordinates asynchronous post-hoc duplicate reconciliation previews (ID-only snapshots with 30m TTL)
 * and batched apply jobs, sharing [ImportOperationCoordinator] with Tautulli, Tracearr, and Native
 * Server mutating imports (ADR-005 §4–§5).
 */
@Suppress("LongParameterList", "TooManyFunctions")
class DuplicateReconciliationJobManager(
    private val service: DuplicateReconciliationService,
    private val previewTtlMs: Long = DEFAULT_PREVIEW_TTL_MS,
    private val completedJobTtlMs: Long = DEFAULT_COMPLETED_JOB_TTL_MS,
    private val maxRetainedPreviews: Int = DEFAULT_MAX_RETAINED_PREVIEWS,
    private val maxRetainedJobs: Int = DEFAULT_MAX_RETAINED_JOBS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    scope: CoroutineScope? = null,
    private val importCoordinator: ImportOperationCoordinator = ImportOperationCoordinator(),
) : ImportJobLifecycle, DuplicateReconciliationJobPort {
    override val shutdownTaskName: String = "duplicate-reconciliation-jobs"
    private val logger = LoggerFactory.getLogger(DuplicateReconciliationJobManager::class.java)
    private val stateLock = Any()
    private val parentScope: CoroutineScope? = scope
    private var activeScope: CoroutineScope = createActiveScope()
    private val previews = ConcurrentHashMap<String, PreviewEntry>()
    private val applyJobs = ConcurrentHashMap<String, ApplyJobEntry>()

    @Volatile
    private var stopped = false

    private fun createActiveScope(): CoroutineScope {
        val parent = parentScope
        return if (parent != null) {
            CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
        } else {
            CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("duplicate-reconciliation-jobs"))
        }
    }

    private class PreviewEntry(
        val previewId: String,
        val includeSameServer: Boolean,
        val preferredServerId: String?,
        val toleranceSeconds: Int,
        val startedAtMs: Long,
    ) {
        @Volatile
        var status: ReconcilePreviewStatus = ReconcilePreviewStatus.RUNNING

        @Volatile
        var progress: ReconcilePreviewProgressDto = ReconcilePreviewProgressDto()

        @Volatile
        var snapshot: ReconcilePreviewSnapshot? = null

        @Volatile
        var error: ProblemDetails? = null

        @Volatile
        var finishedAtMs: Long? = null

        @Volatile
        var expiresAtMs: Long? = null

        @Volatile
        var applied: Boolean = false

        @Volatile
        var coroutineJob: Job? = null

        fun response(): ReconcilePreviewResponse =
            ReconcilePreviewResponse(
                previewId = previewId,
                status = status,
                includeSameServer = includeSameServer,
                preferredServerId = snapshot?.preferredServerId ?: preferredServerId,
                toleranceSeconds = toleranceSeconds,
                progress = progress,
                summary = snapshot?.summary,
                error = error,
                startedAtMs = startedAtMs,
                finishedAtMs = finishedAtMs,
                expiresAtMs = expiresAtMs,
            )
    }

    private class ApplyJobEntry(
        val jobId: String,
        val previewId: String,
        val startedAtMs: Long,
    ) {
        @Volatile
        var status: ReconcileApplyJobStatus = ReconcileApplyJobStatus.RUNNING

        @Volatile
        var progress: ReconcileApplyProgressDto = ReconcileApplyProgressDto()

        @Volatile
        var report: ReconcileApplyReportDto? = null

        @Volatile
        var error: ProblemDetails? = null

        @Volatile
        var finishedAtMs: Long? = null

        @Volatile
        var lease: ImportOperationCoordinator.Lease? = null

        @Volatile
        var coroutineJob: Job? = null

        fun response(): ReconcileApplyJobResponse =
            ReconcileApplyJobResponse(
                jobId = jobId,
                previewId = previewId,
                status = status,
                progress = progress,
                report = report,
                error = error,
                startedAtMs = startedAtMs,
                finishedAtMs = finishedAtMs,
            )
    }

    override suspend fun startPreview(
        request: StartReconcilePreviewRequest,
    ): Either<MiruError, ReconcilePreviewResponse> =
        either {
            ensure(!stopped) {
                MiruError.Conflict("Duplicate reconciliation manager is shutting down")
            }
            purgeExpired()

            val nowMs = clock()
            val previewId = idGenerator()
            val entry =
                PreviewEntry(
                    previewId = previewId,
                    includeSameServer = request.includeSameServer,
                    preferredServerId = request.preferredServerId?.trim()?.takeIf { it.isNotEmpty() },
                    toleranceSeconds = request.toleranceSeconds,
                    startedAtMs = nowMs,
                )

            val lazyJob =
                synchronized(stateLock) {
                    if (stopped || !activeScope.isActive) {
                        raise(MiruError.Conflict("Duplicate reconciliation manager is shutting down"))
                    }
                    ensureNoRunningPreviewOrApply()
                    val created =
                        activeScope.launch(start = CoroutineStart.LAZY) {
                            executePreview(entry, request)
                        }
                    entry.coroutineJob = created
                    previews[previewId] = entry
                    created
                }

            val initial = entry.response()
            lazyJob.start()
            initial
        }

    override fun getPreview(previewId: String): Either<MiruError, ReconcilePreviewResponse> {
        purgeExpired()
        val entry = previews[previewId] ?: return Either.Left(MiruError.NotFound("ReconcilePreview", previewId))
        return Either.Right(entry.response())
    }

    override suspend fun listPreviewPairs(
        previewId: String,
        offset: Int,
        limit: Int,
    ): Either<MiruError, ReconcilePairsPageResponse> =
        either {
            purgeExpired()
            val entry =
                previews[previewId]
                    ?: raise(MiruError.NotFound("ReconcilePreview", previewId))
            ensure(entry.status == ReconcilePreviewStatus.COMPLETED) {
                MiruError.Conflict("Duplicate reconciliation preview '$previewId' is not completed yet")
            }
            val snapshot =
                entry.snapshot
                    ?: raise(MiruError.NotFound("ReconcilePreview", previewId))
            service.hydratePairsPage(snapshot, offset = offset, limit = limit).bind()
        }

    override suspend fun cancelOrDeletePreview(previewId: String): Either<MiruError, Unit> =
        either {
            val entry =
                previews[previewId]
                    ?: raise(MiruError.NotFound("ReconcilePreview", previewId))
            val coroutineJob = entry.coroutineJob
            if (coroutineJob != null && coroutineJob.isActive) {
                coroutineJob.cancel()
                withTimeoutOrNull(CANCEL_JOIN_TIMEOUT) { coroutineJob.join() }
            }
            if (coroutineJob == null || coroutineJob.isCompleted) {
                synchronized(stateLock) {
                    previews.remove(previewId, entry)
                }
            } else {
                coroutineJob.invokeOnCompletion {
                    synchronized(stateLock) {
                        previews.remove(previewId, entry)
                    }
                }
            }
        }

    override suspend fun startApply(
        request: StartReconcileApplyRequest,
        actorAccountId: String?,
        actorUsername: String?,
    ): Either<MiruError, ReconcileApplyJobResponse> =
        either {
            ensure(!stopped) {
                MiruError.Conflict("Duplicate reconciliation manager is shutting down")
            }
            val previewId = request.previewId.trim()
            ensure(previewId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "previewId must not be blank",
                    fieldErrors = mapOf("previewId" to "must not be blank"),
                )
            }
            purgeExpired()

            val nowMs = clock()
            val jobId = idGenerator()
            val jobEntry = ApplyJobEntry(jobId = jobId, previewId = previewId, startedAtMs = nowMs)

            val lazyJob =
                synchronized(stateLock) {
                    if (stopped || !activeScope.isActive) {
                        raise(MiruError.Conflict("Duplicate reconciliation manager is shutting down"))
                    }
                    val preview =
                        previews[previewId]
                            ?: raise(MiruError.NotFound("ReconcilePreview", previewId))
                    ensure(preview.status == ReconcilePreviewStatus.COMPLETED) {
                        MiruError.Conflict("Preview '$previewId' must complete before applying removals")
                    }
                    ensure(!preview.applied) {
                        MiruError.Conflict("Preview '$previewId' has already been applied; run a fresh preview scan first")
                    }
                    val snapshot =
                        preview.snapshot
                            ?: raise(MiruError.NotFound("ReconcilePreview", previewId))
                    ensureNoRunningPreviewOrApply()

                    val lease =
                        importCoordinator.tryAcquire("duplicate reconciliation", "reconcile:$jobId").bind()
                    preview.applied = true
                    jobEntry.lease = lease

                    val created =
                        activeScope.launch(start = CoroutineStart.LAZY) {
                            try {
                                executeApply(
                                    jobEntry = jobEntry,
                                    previewEntry = preview,
                                    snapshot = snapshot,
                                    excludedClusterIds = request.excludedClusterIds.toSet(),
                                    actorAccountId = actorAccountId,
                                    actorUsername = actorUsername,
                                )
                            } finally {
                                jobEntry.lease?.release()
                            }
                        }
                    created.invokeOnCompletion { jobEntry.lease?.release() }
                    jobEntry.coroutineJob = created
                    applyJobs[jobId] = jobEntry
                    created
                }

            val initial = jobEntry.response()
            lazyJob.start()
            initial
        }

    override fun getApplyJob(jobId: String): Either<MiruError, ReconcileApplyJobResponse> {
        purgeExpired()
        val entry = applyJobs[jobId] ?: return Either.Left(MiruError.NotFound("ReconcileApplyJob", jobId))
        return Either.Right(entry.response())
    }

    override suspend fun cancelOrDeleteApplyJob(jobId: String): Either<MiruError, Unit> =
        either {
            val entry =
                applyJobs[jobId]
                    ?: raise(MiruError.NotFound("ReconcileApplyJob", jobId))
            val coroutineJob = entry.coroutineJob
            if (coroutineJob != null && coroutineJob.isActive) {
                coroutineJob.cancel()
                withTimeoutOrNull(CANCEL_JOIN_TIMEOUT) { coroutineJob.join() }
            }
            if (coroutineJob == null || coroutineJob.isCompleted) {
                entry.lease?.release()
                synchronized(stateLock) {
                    applyJobs.remove(jobId, entry)
                }
            } else {
                coroutineJob.invokeOnCompletion {
                    entry.lease?.release()
                    synchronized(stateLock) {
                        applyJobs.remove(jobId, entry)
                    }
                }
            }
        }

    override fun start() {
        synchronized(stateLock) {
            stopped = false
            if (!activeScope.isActive) {
                activeScope = createActiveScope()
            }
        }
    }

    override suspend fun stop() {
        val (scopeToCancel, jobsToCancel) =
            synchronized(stateLock) {
                stopped = true
                val allJobs =
                    previews.values.mapNotNull { it.coroutineJob } +
                        applyJobs.values.mapNotNull { it.coroutineJob }
                activeScope to allJobs
            }
        jobsToCancel.forEach { it.cancel() }
        withTimeoutOrNull(SHUTDOWN_JOIN_TIMEOUT) {
            jobsToCancel.forEach { it.join() }
        }
        scopeToCancel.cancel()
        synchronized(stateLock) {
            if (stopped) {
                applyJobs.values.forEach { entry ->
                    val job = entry.coroutineJob
                    if (job == null || job.isCompleted) {
                        entry.lease?.release()
                    }
                }
                previews.clear()
                applyJobs.clear()
            }
        }
    }

    private fun arrow.core.raise.Raise<MiruError>.ensureNoRunningPreviewOrApply() {
        val runningPreview = previews.values.any { it.status == ReconcilePreviewStatus.RUNNING }
        if (runningPreview) {
            raise(
                MiruError.Conflict(
                    "A duplicate reconciliation preview scan is already running; wait for it to finish or cancel it first.",
                ),
            )
        }
        val runningApply = applyJobs.values.any { it.status == ReconcileApplyJobStatus.RUNNING }
        if (runningApply) {
            raise(
                MiruError.Conflict(
                    "A duplicate reconciliation apply job is already running; wait for it to finish or cancel it first.",
                ),
            )
        }
    }

    private suspend fun executePreview(
        entry: PreviewEntry,
        request: StartReconcilePreviewRequest,
    ) {
        val result =
            try {
                service.scanDuplicates(
                    previewId = entry.previewId,
                    request = request,
                    onProgress = { progress -> entry.progress = progress },
                )
            } catch (ex: CancellationException) {
                withContext(NonCancellable) {
                    markPreviewFailed(entry, MiruError.Conflict("Duplicate reconciliation preview was cancelled").toProblemDetails())
                }
                throw ex
            } catch (ex: Throwable) {
                logger.error("Unexpected failure during duplicate reconciliation preview '{}'", entry.previewId, ex)
                markPreviewFailed(
                    entry,
                    MiruError.InternalError(ex.message ?: "Unexpected preview failure", ex).toProblemDetails(),
                )
                return
            }

        result.fold(
            ifLeft = { err ->
                if (err is MiruError.PersistenceError || err is MiruError.InternalError) {
                    logger.error("Duplicate reconciliation preview '{}' failed: {}", entry.previewId, err.message)
                }
                markPreviewFailed(entry, err.toProblemDetails())
            },
            ifRight = { snapshot ->
                withContext(NonCancellable) {
                    val finishedAtMs = clock()
                    synchronized(stateLock) {
                        entry.snapshot = snapshot
                        entry.finishedAtMs = finishedAtMs
                        entry.expiresAtMs = finishedAtMs + previewTtlMs
                        entry.status = ReconcilePreviewStatus.COMPLETED
                    }
                    evictExcessPreviews()
                }
            },
        )
    }

    @Suppress("LongParameterList")
    private suspend fun executeApply(
        jobEntry: ApplyJobEntry,
        previewEntry: PreviewEntry,
        snapshot: ReconcilePreviewSnapshot,
        excludedClusterIds: Set<String>,
        actorAccountId: String?,
        actorUsername: String?,
    ) {
        val result =
            try {
                service.applyClusters(
                    snapshot = snapshot,
                    excludedClusterIds = excludedClusterIds,
                    actorAccountId = actorAccountId,
                    actorUsername = actorUsername,
                    onProgress = { progress -> jobEntry.progress = progress },
                )
            } catch (ex: CancellationException) {
                withContext(NonCancellable) {
                    markApplyFailed(jobEntry, MiruError.Conflict("Duplicate reconciliation apply job was cancelled").toProblemDetails())
                }
                throw ex
            } catch (ex: Throwable) {
                logger.error("Unexpected failure during duplicate reconciliation apply job '{}'", jobEntry.jobId, ex)
                markApplyFailed(
                    jobEntry,
                    MiruError.InternalError(ex.message ?: "Unexpected apply failure", ex).toProblemDetails(),
                )
                return
            }

        result.fold(
            ifLeft = { err ->
                if (err is MiruError.PersistenceError || err is MiruError.InternalError) {
                    logger.error("Duplicate reconciliation apply job '{}' failed: {}", jobEntry.jobId, err.message)
                }
                markApplyFailed(jobEntry, err.toProblemDetails())
            },
            ifRight = { report ->
                withContext(NonCancellable) {
                    val finishedAtMs = clock()
                    synchronized(stateLock) {
                        previews.remove(previewEntry.previewId, previewEntry)
                        jobEntry.report = report
                        jobEntry.finishedAtMs = finishedAtMs
                        jobEntry.lease?.release()
                        jobEntry.status = ReconcileApplyJobStatus.COMPLETED
                    }
                    evictExcessJobs()
                }
            },
        )
    }

    private fun markPreviewFailed(
        entry: PreviewEntry,
        problem: ProblemDetails,
    ) {
        val finishedAtMs = clock()
        synchronized(stateLock) {
            entry.error = problem
            entry.finishedAtMs = finishedAtMs
            entry.expiresAtMs = finishedAtMs + previewTtlMs
            entry.status = ReconcilePreviewStatus.FAILED
        }
        evictExcessPreviews()
    }

    private fun markApplyFailed(
        entry: ApplyJobEntry,
        problem: ProblemDetails,
    ) {
        val finishedAtMs = clock()
        synchronized(stateLock) {
            entry.error = problem
            entry.finishedAtMs = finishedAtMs
            entry.lease?.release()
            entry.status = ReconcileApplyJobStatus.FAILED
        }
        evictExcessJobs()
    }

    private fun purgeExpired() {
        val nowMs = clock()
        synchronized(stateLock) {
            val previewIt = previews.entries.iterator()
            while (previewIt.hasNext()) {
                val entry = previewIt.next().value
                val expiresAt = entry.expiresAtMs
                if (expiresAt != null && nowMs >= expiresAt) {
                    previewIt.remove()
                }
            }
            val jobIt = applyJobs.entries.iterator()
            while (jobIt.hasNext()) {
                val entry = jobIt.next().value
                val finishedAt = entry.finishedAtMs
                if (finishedAt != null && nowMs - finishedAt >= completedJobTtlMs) {
                    jobIt.remove()
                }
            }
        }
    }

    private fun evictExcessPreviews() {
        synchronized(stateLock) {
            val finished =
                previews.values
                    .filter { it.status != ReconcilePreviewStatus.RUNNING }
                    .sortedBy { it.finishedAtMs ?: Long.MAX_VALUE }
            val overflow = finished.size - maxRetainedPreviews
            if (overflow > 0) {
                finished.take(overflow).forEach { previews.remove(it.previewId, it) }
            }
        }
    }

    private fun evictExcessJobs() {
        synchronized(stateLock) {
            val finished =
                applyJobs.values
                    .filter { it.status != ReconcileApplyJobStatus.RUNNING }
                    .sortedBy { it.finishedAtMs ?: Long.MAX_VALUE }
            val overflow = finished.size - maxRetainedJobs
            if (overflow > 0) {
                finished.take(overflow).forEach { applyJobs.remove(it.jobId, it) }
            }
        }
    }
}
