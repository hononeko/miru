package app.hononeko.miru.importer.tracearr

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.BackgroundJobCompletion
import app.hononeko.miru.importer.core.BackgroundJobLeaseSpec
import app.hononeko.miru.importer.core.BackgroundJobRegistry
import app.hononeko.miru.importer.core.BackgroundJobSnapshot
import app.hononeko.miru.importer.core.BackgroundJobSpec
import app.hononeko.miru.importer.core.BackgroundJobStatus
import app.hononeko.miru.importer.core.DEFAULT_COMPLETED_JOB_TTL_MS
import app.hononeko.miru.importer.core.DEFAULT_MAX_RETAINED_FINISHED_JOBS
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.core.buildImportFailureNotification
import app.hononeko.miru.importer.core.buildPlayImportDetail
import app.hononeko.miru.importer.port.DEFAULT_TRACEARR_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.InspectTracearrRequest
import app.hononeko.miru.importer.port.InspectTracearrResponse
import app.hononeko.miru.importer.port.StartTracearrImportRequest
import app.hononeko.miru.importer.port.TracearrImportJobPort
import app.hononeko.miru.importer.port.TracearrImportJobResponse
import app.hononeko.miru.importer.port.TracearrImportJobStatus
import app.hononeko.miru.importer.port.TracearrImportPhase
import app.hononeko.miru.importer.port.TracearrImportProgress
import app.hononeko.miru.importer.port.TracearrImportReport
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CoroutineScope
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val DEFAULT_MAX_CONCURRENT_JOBS = 1
private const val TRACEARR_IMPORT_SOURCE = "tracearr"

/**
 * Coordinates asynchronous background Tracearr import jobs with concurrency bounds, background
 * SQLite write priority, cooperative cancellation, progress snapshots, TTL eviction, and webhook
 * notifications via [BackgroundJobRegistry].
 *
 * Ephemeral credentials (`apiToken`) are never persisted on job entries or returned in snapshots.
 */
class TracearrImportJobManager(
    private val tracearrImporterService: TracearrImporterService,
    private val watchedThresholdPercent: Int = DEFAULT_TRACEARR_WATCHED_THRESHOLD_PERCENT,
    maxConcurrentJobs: Int = DEFAULT_MAX_CONCURRENT_JOBS,
    completedJobTtlMs: Long = DEFAULT_COMPLETED_JOB_TTL_MS,
    maxRetainedFinishedJobs: Int = DEFAULT_MAX_RETAINED_FINISHED_JOBS,
    clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    scope: CoroutineScope? = null,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    userNotificationEmitter: UserNotificationEmitter = UserNotificationEmitter.Noop,
    importCoordinator: ImportOperationCoordinator = ImportOperationCoordinator(),
) : ImportJobLifecycle,
    TracearrImportJobPort {
    override val shutdownTaskName: String = "tracearr-import-jobs"
    private val jobMeta = ConcurrentHashMap<String, TracearrJobMetadata>()

    private val registry =
        BackgroundJobRegistry<TracearrImportProgress, TracearrImportReport>(
            scopeName = shutdownTaskName,
            resourceName = "TracearrImportJob",
            shuttingDownMessage = "Tracearr import manager is shutting down",
            maxConcurrentJobs = maxConcurrentJobs,
            concurrencyConflictMessage = "A Tracearr import job is already running; wait for it to finish or cancel it first.",
            completedJobTtlMs = completedJobTtlMs,
            maxRetainedFinishedJobs = maxRetainedFinishedJobs,
            clock = clock,
            idGenerator = idGenerator,
            parentScope = scope,
            webhookEmitter = webhookEmitter,
            userNotificationEmitter = userNotificationEmitter,
            importCoordinator = importCoordinator,
            onJobEvicted = { jobMeta.remove(it) },
            logger = LoggerFactory.getLogger(TracearrImportJobManager::class.java),
        )

    private data class TracearrJobMetadata(
        val dryRun: Boolean,
        val requestedSingleServerId: String?,
    )

    override suspend fun inspect(request: InspectTracearrRequest): Either<MiruError, InspectTracearrResponse> =
        tracearrImporterService.inspect(baseUrl = request.baseUrl, apiToken = request.apiToken)

    override fun startJob(
        request: StartTracearrImportRequest,
        actorAccountId: String?,
    ): Either<MiruError, TracearrImportJobResponse> =
        either {
            ensure(!registry.isStopped) { MiruError.Conflict("Tracearr import manager is shutting down") }
            ensure(request.serverMappings.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "At least one server mapping is required",
                    fieldErrors = mapOf("serverMappings" to "must contain at least one server mapping"),
                )
            }

            val jobId = idGenerator()
            val singleTargetServerId =
                request.serverMappings
                    .mapNotNull { it.miruServerId?.trim()?.takeIf { id -> id.isNotEmpty() } }
                    .distinct()
                    .singleOrNull()
                    ?.takeIf { request.serverMappings.size == 1 }
            val meta = TracearrJobMetadata(dryRun = request.dryRun, requestedSingleServerId = singleTargetServerId)

            registry
                .submit(
                    BackgroundJobSpec(
                        jobId = jobId,
                        initialProgress =
                            TracearrImportProgress(
                                phase = TracearrImportPhase.CONNECTING,
                                serversTotal = request.serverMappings.size,
                            ),
                        leaseSpec = if (!request.dryRun) BackgroundJobLeaseSpec("Tracearr import", "tracearr:$jobId") else null,
                        cancelledMessage = "Tracearr import job was cancelled",
                        unexpectedErrorMessage = "Unexpected Tracearr import failure",
                        logLabel = "Tracearr import",
                        finalizeProgress = { current, report ->
                            current.copy(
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
                        },
                        onRegistered = { id, _ -> jobMeta[id] = meta },
                        onCompletedWebhook = { completion ->
                            val singleServerId =
                                completion.report.servers
                                    .map { it.miruServerId }
                                    .distinct()
                                    .singleOrNull()
                                    ?.takeIf { !it.startsWith("dry-run-server:") }
                            WebhookEvent.ImportCompleted(
                                serverId = singleServerId,
                                jobId = completion.jobId,
                                dryRun = completion.report.dryRun,
                                usersUpserted = completion.report.usersUpserted,
                                historyImported = completion.report.historyImported,
                                historySkippedDuplicate = completion.report.historySkippedDuplicate,
                                malformedRows = completion.report.malformedRows,
                                durationMs = completion.durationMs,
                                timestampMs = completion.finishedAtMs,
                                source = TRACEARR_IMPORT_SOURCE,
                            )
                        },
                        onCompletedNotification = { completion ->
                            buildTracearrCompletedNotification(actorAccountId, completion)
                        },
                        onFailedWebhook = { failure ->
                            WebhookEvent.ImportFailed(
                                serverId = singleTargetServerId,
                                jobId = failure.jobId,
                                dryRun = request.dryRun,
                                reason = failure.problem.detail,
                                durationMs = failure.durationMs,
                                timestampMs = failure.finishedAtMs,
                                source = TRACEARR_IMPORT_SOURCE,
                            )
                        },
                        onFailedNotification = { failure, cancelled ->
                            buildImportFailureNotification(
                                actorAccountId = actorAccountId,
                                sourceLabel = "Tracearr import",
                                sourceParam = "tracearr",
                                jobId = failure.jobId,
                                failure = failure,
                                cancelled = cancelled,
                            )
                        },
                        execute = { ctx ->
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
                                onProgress = ctx::updateProgress,
                            )
                        },
                    ),
                ).bind()
                .toResponse(meta)
        }

    override fun getJob(jobId: String): Either<MiruError, TracearrImportJobResponse> =
        registry.get(jobId).fold(
            ifLeft = { Either.Left(it) },
            ifRight = { snapshot ->
                val meta =
                    jobMeta[jobId]
                        ?: return Either.Left(MiruError.NotFound("TracearrImportJob", jobId))
                Either.Right(snapshot.toResponse(meta))
            },
        )

    override suspend fun cancelOrDeleteJob(jobId: String): Either<MiruError, Unit> = registry.cancelOrDelete(jobId)

    override fun start() {
        registry.start()
    }

    override suspend fun stop() {
        registry.stop()
    }

    private fun BackgroundJobSnapshot<TracearrImportProgress, TracearrImportReport>.toResponse(
        meta: TracearrJobMetadata,
    ): TracearrImportJobResponse =
        TracearrImportJobResponse(
            jobId = jobId,
            dryRun = meta.dryRun,
            status = status.toTracearrStatus(),
            progress = progress,
            report = report,
            error = error,
            startedAtMs = startedAtMs,
            finishedAtMs = finishedAtMs,
        )
}

private fun buildTracearrCompletedNotification(
    actorAccountId: String?,
    completion: BackgroundJobCompletion<TracearrImportReport>,
): UserNotification? {
    val accountId = actorAccountId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return UserNotification(
        targetAccountId = accountId,
        kind = UserNotificationKind.IMPORT_COMPLETED,
        severity = UserNotificationSeverity.SUCCESS,
        title = if (completion.report.dryRun) "Tracearr dry-run complete" else "Tracearr import complete",
        detail =
            buildPlayImportDetail(
                imported = completion.report.historyImported,
                upgraded = completion.report.historyUpgraded,
                dryRun = completion.report.dryRun,
            ),
        dedupeKey = "import:tracearr:${completion.jobId}",
        inlineScope = "import:tracearr",
        actionHref = "/admin?section=import&source=tracearr",
        actionLabel = "View import",
        createdAtMs = completion.finishedAtMs,
    )
}

private fun BackgroundJobStatus.toTracearrStatus(): TracearrImportJobStatus =
    when (this) {
        BackgroundJobStatus.QUEUED, BackgroundJobStatus.RUNNING -> TracearrImportJobStatus.RUNNING
        BackgroundJobStatus.COMPLETED -> TracearrImportJobStatus.COMPLETED
        BackgroundJobStatus.FAILED, BackgroundJobStatus.CANCELLED -> TracearrImportJobStatus.FAILED
    }
