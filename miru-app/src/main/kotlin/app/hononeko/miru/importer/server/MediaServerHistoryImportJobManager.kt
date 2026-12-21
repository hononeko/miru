package app.hononeko.miru.importer.server

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.ProblemDetails
import app.hononeko.miru.http.toProblemDetails
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.core.ImportOperationCoordinator
import app.hononeko.miru.persistence.withBackgroundWritePriority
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
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

private val SHUTDOWN_JOIN_TIMEOUT = 3.seconds
private val CANCEL_JOIN_TIMEOUT = 2.seconds
private const val DEFAULT_COMPLETED_JOB_TTL_MS = 60L * 60L * 1000L
private const val DEFAULT_MAX_RETAINED_FINISHED_JOBS = 50
private const val DEFAULT_MAX_CONCURRENT_JOBS = 1

/**
 * Coordinates asynchronous background native media server history import jobs with single-flight
 * concurrency bounds, cooperative cancellation, progress snapshots, TTL eviction, background
 * SQLite write priority, and webhook notifications (ADR-004).
 */
@Suppress("LongParameterList")
class MediaServerHistoryImportJobManager(
    private val importerService: MediaServerHistoryImporterService,
    private val watchedThresholdPercent: Int = DEFAULT_SERVER_HISTORY_WATCHED_THRESHOLD_PERCENT,
    private val maxConcurrentJobs: Int = DEFAULT_MAX_CONCURRENT_JOBS,
    private val completedJobTtlMs: Long = DEFAULT_COMPLETED_JOB_TTL_MS,
    private val maxRetainedFinishedJobs: Int = DEFAULT_MAX_RETAINED_FINISHED_JOBS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    scope: CoroutineScope? = null,
    private val webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    private val importCoordinator: ImportOperationCoordinator = ImportOperationCoordinator(),
) : ImportJobLifecycle, ServerHistoryImportJobPort {
    override val shutdownTaskName: String = "server-history-import-jobs"
    private val logger = LoggerFactory.getLogger(MediaServerHistoryImportJobManager::class.java)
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
            CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("server-history-import-jobs"))
        }
    }

    private class ImportJobEntry(
        val jobId: String,
        val serverId: String,
        val serverSlug: String?,
        val serverName: String,
        val serverType: String,
        val dryRun: Boolean,
        val startedAtMs: Long,
    ) {
        val webhookSource: String = "${serverType.trim().lowercase(Locale.ROOT)}-native"

        @Volatile
        var lease: ImportOperationCoordinator.Lease? = null

        @Volatile
        var status: ServerHistoryImportJobStatus = ServerHistoryImportJobStatus.RUNNING

        @Volatile
        var progress: ServerHistoryImportProgress =
            ServerHistoryImportProgress(phase = ServerHistoryImportPhase.PREFLIGHT)

        @Volatile
        var report: ServerHistoryImportReport? = null

        @Volatile
        var error: ProblemDetails? = null

        @Volatile
        var finishedAtMs: Long? = null

        @Volatile
        var coroutineJob: Job? = null

        fun matchesServerRef(serverRef: String): Boolean {
            val trimmed = serverRef.trim()
            return trimmed == serverId || (serverSlug != null && trimmed.equals(serverSlug, ignoreCase = true))
        }

        fun snapshot(): ServerHistoryImportJobResponse =
            ServerHistoryImportJobResponse(
                jobId = jobId,
                serverId = serverId,
                serverName = serverName,
                serverType = serverType,
                dryRun = dryRun,
                status = status,
                progress = progress,
                report = report,
                error = error,
                startedAtMs = startedAtMs,
                finishedAtMs = finishedAtMs,
            )
    }

    override suspend fun inspectPreflight(serverRef: String): Either<MiruError, ServerHistoryPreflightResponse> =
        importerService.inspectPreflight(serverRef)

    override suspend fun countSparseNativePlays(serverRef: String): Either<MiruError, SparseNativePlayCountResponse> =
        importerService.countSparseNativePlays(serverRef)

    override suspend fun startJob(
        serverRef: String,
        request: StartServerHistoryImportRequest,
    ): Either<MiruError, ServerHistoryImportJobResponse> =
        either {
            ensure(!stopped) {
                MiruError.Conflict("Media server history import manager is shutting down")
            }
            request.minPlayDurationSeconds?.let { requestedMin ->
                ensure(requestedMin >= 0) {
                    MiruError.ValidationError(
                        message = "minPlayDurationSeconds must be greater than or equal to 0",
                        fieldErrors = mapOf("minPlayDurationSeconds" to "must be greater than or equal to 0"),
                    )
                }
            }
            request.sinceMs?.let { sinceMs ->
                ensure(sinceMs in 1L..MAX_VALID_HISTORY_EPOCH_MS) {
                    MiruError.ValidationError(
                        message = "sinceMs must be a valid positive epoch millisecond timestamp",
                        fieldErrors = mapOf("sinceMs" to "must be a valid positive epoch millisecond timestamp"),
                    )
                }
            }
            val resolved = importerService.resolveImportableServer(serverRef).bind()
            val server = resolved.record
            purgeExpiredJobs()

            val nowMs = clock()
            val jobId = idGenerator()
            val entry =
                ImportJobEntry(
                    jobId = jobId,
                    serverId = server.id,
                    serverSlug = server.slug,
                    serverName = server.name,
                    serverType = server.serverType,
                    dryRun = request.dryRun,
                    startedAtMs = nowMs,
                )

            val lazyJob =
                synchronized(stateLock) {
                    if (stopped || !activeScope.isActive) {
                        raise(MiruError.Conflict("Media server history import manager is shutting down"))
                    }
                    val activeCount = jobs.values.count { it.status == ServerHistoryImportJobStatus.RUNNING }
                    if (activeCount >= maxConcurrentJobs) {
                        raise(
                            MiruError.Conflict(
                                "Another history import job is already running; wait for it to finish or cancel it first.",
                            ),
                        )
                    }
                    val lease =
                        if (!request.dryRun) {
                            importCoordinator.tryAcquire("server history import", "server:$jobId").bind()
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

    override suspend fun getJob(
        serverRef: String,
        jobId: String,
    ): Either<MiruError, ServerHistoryImportJobResponse> {
        purgeExpiredJobs()
        val entry =
            jobs[jobId]?.takeIf { it.matchesServerRef(serverRef) }
                ?: return Either.Left(MiruError.NotFound("ServerHistoryImportJob", jobId))
        return Either.Right(entry.snapshot())
    }

    override suspend fun cancelOrDeleteJob(
        serverRef: String,
        jobId: String,
    ): Either<MiruError, Unit> =
        either {
            val entry =
                jobs[jobId]?.takeIf { it.matchesServerRef(serverRef) }
                    ?: raise(MiruError.NotFound("ServerHistoryImportJob", jobId))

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
        request: StartServerHistoryImportRequest,
    ) {
        val result: Either<MiruError, ServerHistoryImportReport> =
            try {
                withBackgroundWritePriority {
                    importerService.importServerHistory(
                        serverRef = entry.serverId,
                        options =
                            ServerHistoryImportOptions(
                                dryRun = request.dryRun,
                                sinceMs = request.sinceMs,
                                userIds = request.userIds?.toSet(),
                                deduplicateCrossServer = request.deduplicateCrossServer,
                                watchedThresholdPercent = watchedThresholdPercent,
                                minPlayDurationSeconds = request.minPlayDurationSeconds,
                            ),
                        onProgress = { progress ->
                            entry.progress = progress
                        },
                    )
                }
            } catch (ex: CancellationException) {
                withContext(NonCancellable) {
                    markJobFailed(
                        entry = entry,
                        problem = MiruError.Conflict("Media server history import job was cancelled").toProblemDetails(),
                        emitWebhook = false,
                    )
                }
                throw ex
            } catch (ex: Throwable) {
                logger.error("Unexpected failure during async server history import job '{}'", entry.jobId, ex)
                markJobFailed(
                    entry = entry,
                    problem =
                        MiruError
                            .InternalError(
                                message = ex.message ?: "Unexpected media server history import failure",
                                cause = ex,
                            ).toProblemDetails(),
                )
                return
            }

        result.fold(
            ifLeft = { error ->
                if (error is MiruError.PersistenceError || error is MiruError.InternalError) {
                    val cause = (error as? MiruError.InternalError)?.cause ?: (error as? MiruError.PersistenceError)?.cause
                    logger.error("Server history import job '{}' failed: {}", entry.jobId, error.message, cause)
                }
                markJobFailed(entry = entry, problem = error.toProblemDetails())
            },
            ifRight = { report ->
                withContext(NonCancellable) {
                    val finishedAtMs = clock()
                    webhookEmitter.emit(
                        WebhookEvent.ImportCompleted(
                            serverId = entry.serverId,
                            jobId = entry.jobId,
                            dryRun = report.dryRun,
                            usersUpserted = report.usersUpserted,
                            historyImported = report.playsImported,
                            historySkippedDuplicate = report.playsSkippedDuplicate,
                            malformedRows = report.malformedPlays,
                            durationMs = (finishedAtMs - entry.startedAtMs).coerceAtLeast(0L),
                            timestampMs = finishedAtMs,
                            source = entry.webhookSource,
                        ),
                    )
                    entry.report = report
                    entry.finishedAtMs = finishedAtMs
                    entry.lease?.release()
                    entry.status = ServerHistoryImportJobStatus.COMPLETED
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
                    serverId = entry.serverId,
                    jobId = entry.jobId,
                    dryRun = entry.dryRun,
                    reason = problem.detail,
                    durationMs = (finishedAtMs - entry.startedAtMs).coerceAtLeast(0L),
                    timestampMs = finishedAtMs,
                    source = entry.webhookSource,
                ),
            )
        }
        synchronized(stateLock) {
            entry.error = problem
            entry.finishedAtMs = finishedAtMs
            entry.lease?.release()
            entry.status = ServerHistoryImportJobStatus.FAILED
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
                    .filter { it.status != ServerHistoryImportJobStatus.RUNNING }
                    .sortedBy { it.finishedAtMs ?: Long.MAX_VALUE }
            val overflow = finished.size - maxRetainedFinishedJobs
            if (overflow > 0) {
                finished.take(overflow).forEach { jobs.remove(it.jobId, it) }
            }
        }
    }
}
