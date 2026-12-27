package app.hononeko.miru.importer.server

import app.hononeko.miru.domain.error.MiruError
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
import app.hononeko.miru.importer.port.DEFAULT_SERVER_HISTORY_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.ServerHistoryImportJobPort
import app.hononeko.miru.importer.port.ServerHistoryImportJobResponse
import app.hononeko.miru.importer.port.ServerHistoryImportJobStatus
import app.hononeko.miru.importer.port.ServerHistoryImportPhase
import app.hononeko.miru.importer.port.ServerHistoryImportProgress
import app.hononeko.miru.importer.port.ServerHistoryImportReport
import app.hononeko.miru.importer.port.ServerHistoryPreflightResponse
import app.hononeko.miru.importer.port.SparseNativePlayCountResponse
import app.hononeko.miru.importer.port.StartServerHistoryImportRequest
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
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val DEFAULT_MAX_CONCURRENT_JOBS = 1

/**
 * Coordinates asynchronous background native media server history import jobs with single-flight
 * concurrency bounds, cooperative cancellation, progress snapshots, TTL eviction, background
 * SQLite write priority, and webhook notifications via [BackgroundJobRegistry] (ADR-004).
 */
@Suppress("LongParameterList")
class MediaServerHistoryImportJobManager(
    private val importerService: MediaServerHistoryImporterService,
    private val watchedThresholdPercent: Int = DEFAULT_SERVER_HISTORY_WATCHED_THRESHOLD_PERCENT,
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
    ServerHistoryImportJobPort {
    override val shutdownTaskName: String = "server-history-import-jobs"
    private val jobMeta = ConcurrentHashMap<String, ServerHistoryJobMetadata>()

    private val registry =
        BackgroundJobRegistry<ServerHistoryImportProgress, ServerHistoryImportReport>(
            scopeName = shutdownTaskName,
            resourceName = "ServerHistoryImportJob",
            shuttingDownMessage = "Media server history import manager is shutting down",
            maxConcurrentJobs = maxConcurrentJobs,
            concurrencyConflictMessage = "Another history import job is already running; wait for it to finish or cancel it first.",
            completedJobTtlMs = completedJobTtlMs,
            maxRetainedFinishedJobs = maxRetainedFinishedJobs,
            clock = clock,
            idGenerator = idGenerator,
            parentScope = scope,
            webhookEmitter = webhookEmitter,
            userNotificationEmitter = userNotificationEmitter,
            importCoordinator = importCoordinator,
            onJobEvicted = { jobMeta.remove(it) },
            logger = LoggerFactory.getLogger(MediaServerHistoryImportJobManager::class.java),
        )

    private data class ServerHistoryJobMetadata(
        val serverId: String,
        val serverSlug: String?,
        val serverName: String,
        val serverType: String,
        val dryRun: Boolean,
    ) {
        val webhookSource: String = "${serverType.trim().lowercase(Locale.ROOT)}-native"

        fun matchesServerRef(serverRef: String): Boolean {
            val trimmed = serverRef.trim()
            return trimmed == serverId || (serverSlug != null && trimmed.equals(serverSlug, ignoreCase = true))
        }
    }

    override suspend fun inspectPreflight(serverRef: String): Either<MiruError, ServerHistoryPreflightResponse> =
        importerService.inspectPreflight(serverRef)

    override suspend fun countSparseNativePlays(serverRef: String): Either<MiruError, SparseNativePlayCountResponse> =
        importerService.countSparseNativePlays(serverRef)

    override suspend fun startJob(
        serverRef: String,
        request: StartServerHistoryImportRequest,
        actorAccountId: String?,
    ): Either<MiruError, ServerHistoryImportJobResponse> =
        either {
            ensure(!registry.isStopped) { MiruError.Conflict("Media server history import manager is shutting down") }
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
            val server = importerService.resolveImportableServer(serverRef).bind().record
            val jobId = idGenerator()
            val meta =
                ServerHistoryJobMetadata(
                    serverId = server.id,
                    serverSlug = server.slug,
                    serverName = server.name,
                    serverType = server.serverType,
                    dryRun = request.dryRun,
                )

            registry
                .submit(
                    BackgroundJobSpec(
                        jobId = jobId,
                        initialProgress = ServerHistoryImportProgress(phase = ServerHistoryImportPhase.PREFLIGHT),
                        leaseSpec = if (!request.dryRun) BackgroundJobLeaseSpec("server history import", "server:$jobId") else null,
                        cancelledMessage = "Media server history import job was cancelled",
                        unexpectedErrorMessage = "Unexpected media server history import failure",
                        logLabel = "server history import",
                        onRegistered = { id, _ -> jobMeta[id] = meta },
                        onCompletedWebhook = { completion ->
                            WebhookEvent.ImportCompleted(
                                serverId = meta.serverId,
                                jobId = completion.jobId,
                                dryRun = completion.report.dryRun,
                                usersUpserted = completion.report.usersUpserted,
                                historyImported = completion.report.playsImported,
                                historySkippedDuplicate = completion.report.playsSkippedDuplicate,
                                malformedRows = completion.report.malformedPlays,
                                durationMs = completion.durationMs,
                                timestampMs = completion.finishedAtMs,
                                source = meta.webhookSource,
                            )
                        },
                        onCompletedNotification = { completion ->
                            actorAccountId?.trim()?.takeIf { it.isNotEmpty() }?.let { accountId ->
                                val title =
                                    if (completion.report.dryRun) {
                                        "${meta.serverName} history dry-run complete"
                                    } else {
                                        "${meta.serverName} history import complete"
                                    }
                                UserNotification(
                                    targetAccountId = accountId,
                                    kind = UserNotificationKind.IMPORT_COMPLETED,
                                    severity = UserNotificationSeverity.SUCCESS,
                                    title = title,
                                    detail =
                                        buildPlayImportDetail(
                                            imported = completion.report.playsImported,
                                            dryRun = completion.report.dryRun,
                                        ),
                                    dedupeKey = "import:server:${completion.jobId}",
                                    inlineScope = "import:server",
                                    actionHref = "/admin?section=import&source=server",
                                    actionLabel = "View import",
                                    createdAtMs = completion.finishedAtMs,
                                )
                            }
                        },
                        onFailedWebhook = { failure ->
                            WebhookEvent.ImportFailed(
                                serverId = meta.serverId,
                                jobId = failure.jobId,
                                dryRun = meta.dryRun,
                                reason = failure.problem.detail,
                                durationMs = failure.durationMs,
                                timestampMs = failure.finishedAtMs,
                                source = meta.webhookSource,
                            )
                        },
                        onFailedNotification = { failure, cancelled ->
                            buildImportFailureNotification(
                                actorAccountId = actorAccountId,
                                sourceLabel = "${meta.serverName} history import",
                                sourceParam = "server",
                                jobId = failure.jobId,
                                failure = failure,
                                cancelled = cancelled,
                            )
                        },
                        execute = { ctx ->
                            importerService.importServerHistory(
                                serverRef = meta.serverId,
                                options =
                                    ServerHistoryImportOptions(
                                        dryRun = request.dryRun,
                                        sinceMs = request.sinceMs,
                                        userIds = request.userIds?.toSet(),
                                        deduplicateCrossServer = request.deduplicateCrossServer,
                                        watchedThresholdPercent = watchedThresholdPercent,
                                        minPlayDurationSeconds = request.minPlayDurationSeconds,
                                    ),
                                onProgress = ctx::updateProgress,
                            )
                        },
                    ),
                ).bind()
                .toResponse(meta)
        }

    override suspend fun getJob(
        serverRef: String,
        jobId: String,
    ): Either<MiruError, ServerHistoryImportJobResponse> =
        registry
            .get(jobId) { id -> jobMeta[id]?.matchesServerRef(serverRef) == true }
            .fold(
                ifLeft = { Either.Left(it) },
                ifRight = { snapshot ->
                    val meta =
                        jobMeta[jobId]?.takeIf { it.matchesServerRef(serverRef) }
                            ?: return Either.Left(MiruError.NotFound("ServerHistoryImportJob", jobId))
                    Either.Right(snapshot.toResponse(meta))
                },
            )

    override suspend fun cancelOrDeleteJob(
        serverRef: String,
        jobId: String,
    ): Either<MiruError, Unit> = registry.cancelOrDelete(jobId) { id -> jobMeta[id]?.matchesServerRef(serverRef) == true }

    override fun start() {
        registry.start()
    }

    override suspend fun stop() {
        registry.stop()
    }

    private fun BackgroundJobSnapshot<ServerHistoryImportProgress, ServerHistoryImportReport>.toResponse(
        meta: ServerHistoryJobMetadata,
    ): ServerHistoryImportJobResponse =
        ServerHistoryImportJobResponse(
            jobId = jobId,
            serverId = meta.serverId,
            serverName = meta.serverName,
            serverType = meta.serverType,
            dryRun = meta.dryRun,
            status = status.toServerHistoryStatus(),
            progress = progress,
            report = report,
            error = error,
            startedAtMs = startedAtMs,
            finishedAtMs = finishedAtMs,
        )
}

private fun BackgroundJobStatus.toServerHistoryStatus(): ServerHistoryImportJobStatus =
    when (this) {
        BackgroundJobStatus.QUEUED, BackgroundJobStatus.RUNNING -> ServerHistoryImportJobStatus.RUNNING
        BackgroundJobStatus.COMPLETED -> ServerHistoryImportJobStatus.COMPLETED
        BackgroundJobStatus.FAILED, BackgroundJobStatus.CANCELLED -> ServerHistoryImportJobStatus.FAILED
    }
