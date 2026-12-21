package app.hononeko.miru.importer.tracearr

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.ProblemDetails
import app.hononeko.miru.http.toProblemDetails
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.core.ImportOperationCoordinator
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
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
private const val DEFAULT_COMPLETED_JOB_TTL_MS = 60L * 60L * 1000L
private const val DEFAULT_MAX_RETAINED_FINISHED_JOBS = 50
private const val DEFAULT_MAX_CONCURRENT_JOBS = 1
private const val TRACEARR_IMPORT_SOURCE = "tracearr"

/**
 * Coordinates asynchronous background Tracearr import jobs with concurrency bounds, cooperative
 * cancellation, progress snapshots, TTL eviction, and webhook notifications.
 *
 * Ephemeral credentials (`apiToken`) are never persisted on job entries or returned in snapshots.
 */
class TracearrImportJobManager(
    private val tracearrImporterService: TracearrImporterService,
    private val watchedThresholdPercent: Int = DEFAULT_TRACEARR_WATCHED_THRESHOLD_PERCENT,
    private val maxConcurrentJobs: Int = DEFAULT_MAX_CONCURRENT_JOBS,
    private val completedJobTtlMs: Long = DEFAULT_COMPLETED_JOB_TTL_MS,
    private val maxRetainedFinishedJobs: Int = DEFAULT_MAX_RETAINED_FINISHED_JOBS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    scope: CoroutineScope? = null,
    private val webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    private val importCoordinator: ImportOperationCoordinator = ImportOperationCoordinator(),
) : ImportJobLifecycle, TracearrImportJobPort {
    override val shutdownTaskName: String = "tracearr-import-jobs"
    private val logger = LoggerFactory.getLogger(TracearrImportJobManager::class.java)
    private val stateLock = Any()
    private val parentScope: CoroutineScope? = scope
    private var activeScope: CoroutineScope = createActiveScope()
    private val jobs = ConcurrentHashMap<String, ImportJobEntry>()

    @Volatile
    private var stopped = false

    private fun createActiveScope(): CoroutineScope {
        val parent = parentScope
        return if (parent != null) {
            CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
        } else {
            CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("tracearr-import-jobs"))
        }
    }

    private class ImportJobEntry(
        val jobId: String,
        val dryRun: Boolean,
        val requestedSingleServerId: String?,
        val serversTotal: Int,
        val startedAtMs: Long,
    ) {
        @Volatile
        var lease: ImportOperationCoordinator.Lease? = null
        @Volatile
        var status: TracearrImportJobStatus = TracearrImportJobStatus.RUNNING

        @Volatile
        var progress: TracearrImportProgress =
            TracearrImportProgress(phase = TracearrImportPhase.CONNECTING, serversTotal = serversTotal)

        @Volatile
        var report: TracearrImportReport? = null

        @Volatile
        var error: ProblemDetails? = null

        @Volatile
        var finishedAtMs: Long? = null

        @Volatile
        var coroutineJob: Job? = null

        fun snapshot(): TracearrImportJobResponse =
            TracearrImportJobResponse(
                jobId = jobId,
                dryRun = dryRun,
                status = status,
                progress = progress,
                report = report,
                error = error,
                startedAtMs = startedAtMs,
                finishedAtMs = finishedAtMs,
            )
    }

    override suspend fun inspect(request: InspectTracearrRequest): Either<MiruError, InspectTracearrResponse> =
        tracearrImporterService.inspect(baseUrl = request.baseUrl, apiToken = request.apiToken)

    override fun startJob(request: StartTracearrImportRequest): Either<MiruError, TracearrImportJobResponse> =
        either {
            ensure(!stopped) {
                MiruError.Conflict("Tracearr import manager is shutting down")
            }
            ensure(request.serverMappings.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "At least one server mapping is required",
                    fieldErrors = mapOf("serverMappings" to "must contain at least one server mapping"),
                )
            }
            purgeExpiredJobs()

            val nowMs = clock()
            val jobId = idGenerator()
            val singleTargetServerId =
                request.serverMappings
                    .mapNotNull { it.miruServerId?.trim()?.takeIf { id -> id.isNotEmpty() } }
                    .distinct()
                    .singleOrNull()
                    ?.takeIf { request.serverMappings.size == 1 }

            val entry =
                ImportJobEntry(
                    jobId = jobId,
                    dryRun = request.dryRun,
                    requestedSingleServerId = singleTargetServerId,
                    serversTotal = request.serverMappings.size,
                    startedAtMs = nowMs,
                )

            val lazyJob =
                synchronized(stateLock) {
                    if (stopped || !activeScope.isActive) {
                        raise(MiruError.Conflict("Tracearr import manager is shutting down"))
                    }
                    val activeCount = jobs.values.count { it.status == TracearrImportJobStatus.RUNNING }
                    if (activeCount >= maxConcurrentJobs) {
                        raise(
                            MiruError.Conflict(
                                "A Tracearr import job is already running; wait for it to finish or cancel it first.",
                            ),
                        )
                    }
                    val lease =
                        if (!request.dryRun) {
                            importCoordinator.tryAcquire("Tracearr import", "tracearr:$jobId").bind()
                        } else {
                            null
                        }
                    entry.lease = lease
                    val created =
                        activeScope.launch(start = CoroutineStart.LAZY) {
                            try {
                                executeImportJob(entry = entry, request = request)
                            } finally {
                                entry.lease?.release()
                            }
                        }
                    created.invokeOnCompletion { entry.lease?.release() }
                    entry.coroutineJob = created
                    jobs[jobId] = entry
                    created
                }

            val initialSnapshot = entry.snapshot()
            lazyJob.start()
            initialSnapshot
        }

    override fun getJob(jobId: String): Either<MiruError, TracearrImportJobResponse> {
        purgeExpiredJobs()
        val entry = jobs[jobId] ?: return Either.Left(MiruError.NotFound("TracearrImportJob", jobId))
        return Either.Right(entry.snapshot())
    }

    override suspend fun cancelOrDeleteJob(jobId: String): Either<MiruError, Unit> =
        either {
            val entry =
                jobs[jobId]
                    ?: raise(MiruError.NotFound("TracearrImportJob", jobId))

            val coroutineJob = entry.coroutineJob
            if (coroutineJob != null && coroutineJob.isActive) {
                coroutineJob.cancel()
                withTimeoutOrNull(CANCEL_JOIN_TIMEOUT) {
                    coroutineJob.join()
                }
            }
            if (coroutineJob == null || coroutineJob.isCompleted) {
                entry.lease?.release()
                synchronized(stateLock) {
                    jobs.remove(jobId, entry)
                }
            } else {
                coroutineJob.invokeOnCompletion {
                    entry.lease?.release()
                    synchronized(stateLock) {
                        jobs.remove(jobId, entry)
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
                activeScope to jobs.values.mapNotNull { it.coroutineJob }
            }
        jobsToCancel.forEach { it.cancel() }
        withTimeoutOrNull(SHUTDOWN_JOIN_TIMEOUT) {
            jobsToCancel.forEach { it.join() }
        }
        scopeToCancel.cancel()
        synchronized(stateLock) {
            if (stopped) {
                jobs.values.forEach { entry ->
                    val job = entry.coroutineJob
                    if (job == null || job.isCompleted) {
                        entry.lease?.release()
                    }
                }
                jobs.clear()
            }
        }
    }

    private suspend fun executeImportJob(
        entry: ImportJobEntry,
        request: StartTracearrImportRequest,
    ) {
        val result: Either<MiruError, TracearrImportReport> =
            try {
                tracearrImporterService.import(
                    baseUrl = request.baseUrl,
                    apiToken = request.apiToken,
                    options =
                        TracearrImportOptions(
                            dryRun = request.dryRun,
                            sinceMs = request.sinceMs,
                            serverMappings = request.serverMappings,
                            watchedThresholdPercent = watchedThresholdPercent,
                            upgradeSparsePlays = request.upgradeSparsePlays,
                            deduplicateExistingPlays = request.deduplicateExistingPlays,
                        ),
                    onProgress = { progress ->
                        entry.progress = progress
                    },
                )
            } catch (ex: CancellationException) {
                withContext(NonCancellable) {
                    markJobFailed(
                        entry = entry,
                        problem = MiruError.Conflict("Tracearr import job was cancelled").toProblemDetails(),
                        emitWebhook = false,
                    )
                }
                throw ex
            } catch (ex: Throwable) {
                logger.error("Unexpected failure during async Tracearr import job '{}'", entry.jobId, ex)
                markJobFailed(
                    entry = entry,
                    problem =
                        MiruError
                            .InternalError(
                                message = ex.message ?: "Unexpected Tracearr import failure",
                                cause = ex,
                            ).toProblemDetails(),
                )
                return
            }

        result.fold(
            ifLeft = { error ->
                if (error is MiruError.PersistenceError || error is MiruError.InternalError) {
                    val cause = (error as? MiruError.InternalError)?.cause ?: (error as? MiruError.PersistenceError)?.cause
                    logger.error("Tracearr import job '{}' failed: {}", entry.jobId, error.message, cause)
                }
                markJobFailed(entry = entry, problem = error.toProblemDetails())
            },
            ifRight = { report ->
                withContext(NonCancellable) {
                    val finishedAtMs = clock()
                    val singleServerId =
                        report.servers
                            .map { it.miruServerId }
                            .distinct()
                            .singleOrNull()
                            ?.takeIf { !it.startsWith("dry-run-server:") }
                    webhookEmitter.emit(
                        WebhookEvent.ImportCompleted(
                            serverId = singleServerId,
                            jobId = entry.jobId,
                            dryRun = report.dryRun,
                            usersUpserted = report.usersUpserted,
                            historyImported = report.historyImported,
                            historySkippedDuplicate = report.historySkippedDuplicate,
                            malformedRows = report.malformedRows,
                            durationMs = (finishedAtMs - entry.startedAtMs).coerceAtLeast(0L),
                            timestampMs = finishedAtMs,
                            source = TRACEARR_IMPORT_SOURCE,
                        ),
                    )
                    entry.progress =
                        entry.progress.copy(
                            phase = TracearrImportPhase.DONE,
                            serversCompleted = report.servers.size,
                            serversTotal = report.servers.size,
                            currentServerName = null,
                            rowsRead = report.historyRowsRead,
                            historyImported = report.historyImported,
                            historyUpgraded = report.historyUpgraded,
                            historySkippedDuplicate = report.historySkippedDuplicate,
                            historySkippedSemanticDuplicate = report.historySkippedSemanticDuplicate,
                            historySkippedUnsupportedMedia = report.historySkippedUnsupportedMedia,
                            historySkippedActive = report.historySkippedActive,
                            malformedRows = report.malformedRows,
                        )
                    entry.report = report
                    entry.finishedAtMs = finishedAtMs
                    entry.lease?.release()
                    entry.status = TracearrImportJobStatus.COMPLETED
                    evictExcessFinishedJobs()
                }
            },
        )
    }

    private fun markJobFailed(
        entry: ImportJobEntry,
        problem: ProblemDetails,
        emitWebhook: Boolean = true,
    ) {
        val finishedAtMs = clock()
        if (emitWebhook) {
            webhookEmitter.emit(
                WebhookEvent.ImportFailed(
                    serverId = entry.requestedSingleServerId,
                    jobId = entry.jobId,
                    dryRun = entry.dryRun,
                    reason = problem.detail,
                    durationMs = (finishedAtMs - entry.startedAtMs).coerceAtLeast(0L),
                    timestampMs = finishedAtMs,
                    source = TRACEARR_IMPORT_SOURCE,
                ),
            )
        }
        synchronized(stateLock) {
            entry.error = problem
            entry.finishedAtMs = finishedAtMs
            entry.lease?.release()
            entry.status = TracearrImportJobStatus.FAILED
        }
        evictExcessFinishedJobs()
    }

    private fun purgeExpiredJobs() {
        val nowMs = clock()
        synchronized(stateLock) {
            val iterator = jobs.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                val finishedAt = entry.finishedAtMs
                if (finishedAt != null && nowMs - finishedAt >= completedJobTtlMs) {
                    iterator.remove()
                }
            }
        }
    }

    private fun evictExcessFinishedJobs() {
        synchronized(stateLock) {
            val finished =
                jobs.values
                    .filter { it.status != TracearrImportJobStatus.RUNNING }
                    .sortedBy { it.finishedAtMs ?: Long.MAX_VALUE }
            val overflow = finished.size - maxRetainedFinishedJobs
            if (overflow > 0) {
                finished.take(overflow).forEach { jobs.remove(it.jobId, it) }
            }
        }
    }
}
