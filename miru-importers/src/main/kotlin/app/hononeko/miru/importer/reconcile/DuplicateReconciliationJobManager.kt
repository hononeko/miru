package app.hononeko.miru.importer.reconcile

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.BackgroundJobLeaseSpec
import app.hononeko.miru.importer.core.BackgroundJobRegistry
import app.hononeko.miru.importer.core.BackgroundJobSnapshot
import app.hononeko.miru.importer.core.BackgroundJobSpec
import app.hononeko.miru.importer.core.BackgroundJobStatus
import app.hononeko.miru.importer.core.DEFAULT_COMPLETED_JOB_TTL_MS
import app.hononeko.miru.importer.core.DEFAULT_MAX_RETAINED_FINISHED_JOBS
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.core.formatNotificationCount
import app.hononeko.miru.importer.port.DuplicateReconciliationJobPort
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.ReconcileApplyJobResponse
import app.hononeko.miru.importer.port.ReconcileApplyJobStatus
import app.hononeko.miru.importer.port.ReconcileApplyProgressDto
import app.hononeko.miru.importer.port.ReconcileApplyReportDto
import app.hononeko.miru.importer.port.ReconcilePairsPageResponse
import app.hononeko.miru.importer.port.ReconcilePreviewProgressDto
import app.hononeko.miru.importer.port.ReconcilePreviewResponse
import app.hononeko.miru.importer.port.ReconcilePreviewStatus
import app.hononeko.miru.importer.port.StartReconcileApplyRequest
import app.hononeko.miru.importer.port.StartReconcilePreviewRequest
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CoroutineScope
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val DEFAULT_PREVIEW_TTL_MS = 30L * 60L * 1000L
private const val DEFAULT_MAX_RETAINED_PREVIEWS = 10
private const val SHUTTING_DOWN_MESSAGE = "Duplicate reconciliation manager is shutting down"

/**
 * Coordinates asynchronous post-hoc duplicate reconciliation previews (ID-only snapshots with 30m TTL)
 * and batched apply jobs via [BackgroundJobRegistry], sharing [ImportOperationCoordinator] with
 * Tautulli, Tracearr, and Native Server mutating imports (ADR-005 §4–§5).
 */
@Suppress("LongParameterList")
class DuplicateReconciliationJobManager(
    private val service: DuplicateReconciliationService,
    private val previewTtlMs: Long = DEFAULT_PREVIEW_TTL_MS,
    completedJobTtlMs: Long = DEFAULT_COMPLETED_JOB_TTL_MS,
    maxRetainedPreviews: Int = DEFAULT_MAX_RETAINED_PREVIEWS,
    maxRetainedJobs: Int = DEFAULT_MAX_RETAINED_FINISHED_JOBS,
    clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    scope: CoroutineScope? = null,
    userNotificationEmitter: UserNotificationEmitter = UserNotificationEmitter.Noop,
    importCoordinator: ImportOperationCoordinator = ImportOperationCoordinator(),
) : ImportJobLifecycle,
    DuplicateReconciliationJobPort {
    override val shutdownTaskName: String = "duplicate-reconciliation-jobs"
    private val logger = LoggerFactory.getLogger(DuplicateReconciliationJobManager::class.java)
    private val stateLock = Any()
    private val previewMeta = ConcurrentHashMap<String, PreviewMetadata>()
    private val applyMeta = ConcurrentHashMap<String, String>()

    private val previewRegistry =
        BackgroundJobRegistry<ReconcilePreviewProgressDto, ReconcilePreviewSnapshot>(
            scopeName = shutdownTaskName,
            resourceName = "ReconcilePreview",
            shuttingDownMessage = SHUTTING_DOWN_MESSAGE,
            completedJobTtlMs = previewTtlMs,
            maxRetainedFinishedJobs = maxRetainedPreviews,
            clock = clock,
            idGenerator = idGenerator,
            parentScope = scope,
            userNotificationEmitter = userNotificationEmitter,
            importCoordinator = importCoordinator,
            stateLock = stateLock,
            onJobEvicted = { previewMeta.remove(it) },
            logger = logger,
        )

    private val applyRegistry =
        BackgroundJobRegistry<ReconcileApplyProgressDto, ReconcileApplyReportDto>(
            scopeName = shutdownTaskName,
            resourceName = "ReconcileApplyJob",
            shuttingDownMessage = SHUTTING_DOWN_MESSAGE,
            completedJobTtlMs = completedJobTtlMs,
            maxRetainedFinishedJobs = maxRetainedJobs,
            clock = clock,
            idGenerator = idGenerator,
            parentScope = scope,
            userNotificationEmitter = userNotificationEmitter,
            importCoordinator = importCoordinator,
            stateLock = stateLock,
            onJobEvicted = { applyMeta.remove(it) },
            logger = logger,
        )

    private class PreviewMetadata(
        val includeSameServer: Boolean,
        val preferredServerId: String?,
        val toleranceSeconds: Int,
    ) {
        @Volatile
        var applied: Boolean = false
    }

    override suspend fun startPreview(
        request: StartReconcilePreviewRequest,
        actorAccountId: String?,
    ): Either<MiruError, ReconcilePreviewResponse> =
        either {
            ensure(!previewRegistry.isStopped) { MiruError.Conflict(SHUTTING_DOWN_MESSAGE) }
            applyRegistry.purgeExpired()
            val previewId = idGenerator()
            val meta =
                PreviewMetadata(
                    includeSameServer = request.includeSameServer,
                    preferredServerId = request.preferredServerId?.trim()?.takeIf { it.isNotEmpty() },
                    toleranceSeconds = request.toleranceSeconds,
                )

            previewRegistry
                .submit(
                    BackgroundJobSpec(
                        jobId = previewId,
                        initialProgress = ReconcilePreviewProgressDto(),
                        cancelledMessage = "Duplicate reconciliation preview was cancelled",
                        unexpectedErrorMessage = "Unexpected preview failure",
                        logLabel = "duplicate reconciliation preview",
                        onBeforeStart = { ensureNoRunningPreviewOrApply() },
                        onRegistered = { id, _ -> previewMeta[id] = meta },
                        onCompletedNotification = { completion ->
                            actorAccountId?.trim()?.takeIf { it.isNotEmpty() }?.let { accountId ->
                                val summary = completion.report.summary
                                val detail =
                                    if (summary.playsToRemoveCount > 0) {
                                        "Found ${formatNotificationCount(summary.duplicateClusterCount, "duplicate group")} " +
                                            "(${formatNotificationCount(summary.playsToRemoveCount, "play")})"
                                    } else {
                                        "No duplicate plays found"
                                    }
                                UserNotification(
                                    targetAccountId = accountId,
                                    kind = UserNotificationKind.RECONCILE_PREVIEW_COMPLETED,
                                    severity = UserNotificationSeverity.INFO,
                                    title = "Duplicate scan complete",
                                    detail = detail,
                                    dedupeKey = "import:reconcile:preview:${completion.jobId}",
                                    inlineScope = "import:reconcile",
                                    actionHref = "/admin?section=import&source=reconcile",
                                    actionLabel = "View results",
                                    createdAtMs = completion.finishedAtMs,
                                )
                            }
                        },
                        onFailedNotification = { failure, cancelled ->
                            if (cancelled) {
                                null
                            } else {
                                actorAccountId?.trim()?.takeIf { it.isNotEmpty() }?.let { accountId ->
                                    UserNotification(
                                        targetAccountId = accountId,
                                        kind = UserNotificationKind.RECONCILE_PREVIEW_FAILED,
                                        severity = UserNotificationSeverity.ERROR,
                                        title = "Duplicate scan failed",
                                        detail = failure.problem.detail,
                                        dedupeKey = "import:reconcile:preview:${failure.jobId}",
                                        inlineScope = "import:reconcile",
                                        actionHref = "/admin?section=import&source=reconcile",
                                        actionLabel = "View results",
                                        createdAtMs = failure.finishedAtMs,
                                    )
                                }
                            }
                        },
                        execute = { ctx ->
                            service.scanDuplicates(
                                previewId = ctx.jobId,
                                request = request,
                                onProgress = ctx::updateProgress,
                            )
                        },
                    ),
                ).bind()
                .toPreviewResponse(meta)
        }

    override fun getPreview(previewId: String): Either<MiruError, ReconcilePreviewResponse> =
        previewRegistry.get(previewId).fold(
            ifLeft = { Either.Left(it) },
            ifRight = { snapshot ->
                val meta =
                    previewMeta[previewId]
                        ?: return Either.Left(MiruError.NotFound("ReconcilePreview", previewId))
                Either.Right(snapshot.toPreviewResponse(meta))
            },
        )

    override suspend fun listPreviewPairs(
        previewId: String,
        offset: Int,
        limit: Int,
    ): Either<MiruError, ReconcilePairsPageResponse> =
        either {
            val preview = previewRegistry.get(previewId).bind()
            ensure(preview.status == BackgroundJobStatus.COMPLETED) {
                MiruError.Conflict("Duplicate reconciliation preview '$previewId' is not completed yet")
            }
            val snapshot =
                preview.report
                    ?: raise(MiruError.NotFound("ReconcilePreview", previewId))
            service.hydratePairsPage(snapshot, offset = offset, limit = limit).bind()
        }

    override suspend fun cancelOrDeletePreview(previewId: String): Either<MiruError, Unit> = previewRegistry.cancelOrDelete(previewId)

    override suspend fun startApply(
        request: StartReconcileApplyRequest,
        actorAccountId: String?,
        actorUsername: String?,
        notifyAccountId: String?,
    ): Either<MiruError, ReconcileApplyJobResponse> =
        either {
            ensure(!applyRegistry.isStopped) { MiruError.Conflict(SHUTTING_DOWN_MESSAGE) }
            val previewId = request.previewId.trim()
            ensure(previewId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "previewId must not be blank",
                    fieldErrors = mapOf("previewId" to "must not be blank"),
                )
            }
            previewRegistry.purgeExpired()

            val jobId = idGenerator()
            var resolvedSnapshot: ReconcilePreviewSnapshot? = null
            var resolvedMeta: PreviewMetadata? = null

            applyRegistry
                .submit(
                    BackgroundJobSpec(
                        jobId = jobId,
                        initialProgress = ReconcileApplyProgressDto(),
                        leaseSpec = BackgroundJobLeaseSpec("duplicate reconciliation", "reconcile:$jobId"),
                        cancelledMessage = "Duplicate reconciliation apply job was cancelled",
                        unexpectedErrorMessage = "Unexpected apply failure",
                        logLabel = "duplicate reconciliation apply",
                        onBeforeStart = {
                            val preview =
                                previewRegistry.getOrNull(previewId)
                                    ?: raise(MiruError.NotFound("ReconcilePreview", previewId))
                            val meta =
                                previewMeta[previewId]
                                    ?: raise(MiruError.NotFound("ReconcilePreview", previewId))
                            ensure(preview.status == BackgroundJobStatus.COMPLETED) {
                                MiruError.Conflict("Preview '$previewId' must complete before applying removals")
                            }
                            ensure(!meta.applied) {
                                MiruError.Conflict("Preview '$previewId' has already been applied; run a fresh preview scan first")
                            }
                            val snapshot =
                                preview.report
                                    ?: raise(MiruError.NotFound("ReconcilePreview", previewId))
                            ensureNoRunningPreviewOrApply()
                            resolvedSnapshot = snapshot
                            resolvedMeta = meta
                        },
                        onRegistered = { id, _ ->
                            resolvedMeta?.applied = true
                            applyMeta[id] = previewId
                        },
                        onBeforeCompleted = { _, _ -> previewRegistry.evict(previewId) },
                        onCompletedNotification = { completion ->
                            notifyAccountId?.trim()?.takeIf { it.isNotEmpty() }?.let { accountId ->
                                UserNotification(
                                    targetAccountId = accountId,
                                    kind = UserNotificationKind.RECONCILE_APPLY_COMPLETED,
                                    severity = UserNotificationSeverity.SUCCESS,
                                    title = "Duplicate cleanup complete",
                                    detail = "Removed ${formatNotificationCount(completion.report.playsRemoved, "duplicate play")}",
                                    dedupeKey = "import:reconcile:apply:${completion.jobId}",
                                    inlineScope = "import:reconcile",
                                    actionHref = "/admin?section=import&source=reconcile",
                                    actionLabel = "View results",
                                    createdAtMs = completion.finishedAtMs,
                                )
                            }
                        },
                        onFailedNotification = { failure, cancelled ->
                            if (cancelled) {
                                null
                            } else {
                                notifyAccountId?.trim()?.takeIf { it.isNotEmpty() }?.let { accountId ->
                                    UserNotification(
                                        targetAccountId = accountId,
                                        kind = UserNotificationKind.RECONCILE_APPLY_FAILED,
                                        severity = UserNotificationSeverity.ERROR,
                                        title = "Duplicate cleanup failed",
                                        detail = failure.problem.detail,
                                        dedupeKey = "import:reconcile:apply:${failure.jobId}",
                                        inlineScope = "import:reconcile",
                                        actionHref = "/admin?section=import&source=reconcile",
                                        actionLabel = "View results",
                                        createdAtMs = failure.finishedAtMs,
                                    )
                                }
                            }
                        },
                        execute = { ctx ->
                            val snapshot =
                                checkNotNull(resolvedSnapshot) {
                                    "Duplicate reconciliation snapshot was not resolved before job launch"
                                }
                            service.applyClusters(
                                snapshot = snapshot,
                                excludedClusterIds = request.excludedClusterIds.toSet(),
                                actorAccountId = actorAccountId,
                                actorUsername = actorUsername,
                                onProgress = ctx::updateProgress,
                            )
                        },
                    ),
                ).bind()
                .toApplyResponse(previewId)
        }

    override fun getApplyJob(jobId: String): Either<MiruError, ReconcileApplyJobResponse> =
        applyRegistry.get(jobId).fold(
            ifLeft = { Either.Left(it) },
            ifRight = { snapshot ->
                val previewId =
                    applyMeta[jobId]
                        ?: return Either.Left(MiruError.NotFound("ReconcileApplyJob", jobId))
                Either.Right(snapshot.toApplyResponse(previewId))
            },
        )

    override suspend fun cancelOrDeleteApplyJob(jobId: String): Either<MiruError, Unit> = applyRegistry.cancelOrDelete(jobId)

    override fun start() {
        previewRegistry.start()
        applyRegistry.start()
    }

    override suspend fun stop() {
        BackgroundJobRegistry.stopAll(previewRegistry, applyRegistry)
    }

    private fun Raise<MiruError>.ensureNoRunningPreviewOrApply() {
        ensure(!previewRegistry.hasActiveJob()) {
            MiruError.Conflict(
                "A duplicate reconciliation preview scan is already running; wait for it to finish or cancel it first.",
            )
        }
        ensure(!applyRegistry.hasActiveJob()) {
            MiruError.Conflict(
                "A duplicate reconciliation apply job is already running; wait for it to finish or cancel it first.",
            )
        }
    }

    private fun BackgroundJobSnapshot<ReconcilePreviewProgressDto, ReconcilePreviewSnapshot>.toPreviewResponse(
        meta: PreviewMetadata,
    ): ReconcilePreviewResponse =
        ReconcilePreviewResponse(
            previewId = jobId,
            status = status.toPreviewStatus(),
            includeSameServer = meta.includeSameServer,
            preferredServerId = report?.preferredServerId ?: meta.preferredServerId,
            toleranceSeconds = meta.toleranceSeconds,
            progress = progress,
            summary = report?.summary,
            error = error,
            startedAtMs = startedAtMs,
            finishedAtMs = finishedAtMs,
            expiresAtMs = finishedAtMs?.plus(previewTtlMs),
        )

    private fun BackgroundJobSnapshot<ReconcileApplyProgressDto, ReconcileApplyReportDto>.toApplyResponse(
        previewId: String,
    ): ReconcileApplyJobResponse =
        ReconcileApplyJobResponse(
            jobId = jobId,
            previewId = previewId,
            status = status.toApplyStatus(),
            progress = progress,
            report = report,
            error = error,
            startedAtMs = startedAtMs,
            finishedAtMs = finishedAtMs,
        )
}

private fun BackgroundJobStatus.toPreviewStatus(): ReconcilePreviewStatus =
    when (this) {
        BackgroundJobStatus.QUEUED, BackgroundJobStatus.RUNNING -> ReconcilePreviewStatus.RUNNING
        BackgroundJobStatus.COMPLETED -> ReconcilePreviewStatus.COMPLETED
        BackgroundJobStatus.FAILED, BackgroundJobStatus.CANCELLED -> ReconcilePreviewStatus.FAILED
    }

private fun BackgroundJobStatus.toApplyStatus(): ReconcileApplyJobStatus =
    when (this) {
        BackgroundJobStatus.QUEUED, BackgroundJobStatus.RUNNING -> ReconcileApplyJobStatus.RUNNING
        BackgroundJobStatus.COMPLETED -> ReconcileApplyJobStatus.COMPLETED
        BackgroundJobStatus.FAILED, BackgroundJobStatus.CANCELLED -> ReconcileApplyJobStatus.FAILED
    }
