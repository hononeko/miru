package app.hononeko.miru.importer

import app.hononeko.miru.config.TautulliImportConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.BackgroundJobContext
import app.hononeko.miru.importer.core.BackgroundJobLeaseSpec
import app.hononeko.miru.importer.core.BackgroundJobRegistry
import app.hononeko.miru.importer.core.BackgroundJobSnapshot
import app.hononeko.miru.importer.core.BackgroundJobSpec
import app.hononeko.miru.importer.core.BackgroundJobStatus
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.core.buildImportFailureNotification
import app.hononeko.miru.importer.core.buildPlayImportDetail
import app.hononeko.miru.importer.port.CreateTautulliUploadResponse
import app.hononeko.miru.importer.port.DEFAULT_TAUTULLI_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.importer.port.FinalizeTautulliUploadResponse
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.StartTautulliApiImportRequest
import app.hononeko.miru.importer.port.TAUTULLI_MAX_CHUNK_BYTES
import app.hononeko.miru.importer.port.TautulliImportJobPort
import app.hononeko.miru.importer.port.TautulliImportJobResponse
import app.hononeko.miru.importer.port.TautulliImportJobStatus
import app.hononeko.miru.importer.port.TautulliImportOptions
import app.hononeko.miru.importer.port.TautulliImportPhase
import app.hononeko.miru.importer.port.TautulliImportProgress
import app.hononeko.miru.importer.port.TautulliImportReport
import app.hononeko.miru.importer.port.TautulliUploadChunkResponse
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CoroutineScope
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val SHUTTING_DOWN_MESSAGE = "Tautulli import manager is shutting down"

/**
 * Coordinates staged chunked (optionally gzip-compressed) Tautulli SQLite uploads and executes
 * background upload or live HTTP API import jobs via [TautulliUploadStager] and [BackgroundJobRegistry].
 */
class TautulliImportJobManager(
    private val tautulliImporterService: TautulliImporterService,
    stagingDir: Path,
    maxUncompressedBytes: Long = TautulliImportConfig.DEFAULT_MAX_UPLOAD_BYTES,
    private val watchedThresholdPercent: Int = DEFAULT_TAUTULLI_WATCHED_THRESHOLD_PERCENT,
    maxChunkBytes: Long = MAX_CHUNK_BYTES,
    maxActiveStagedUploads: Int = MAX_ACTIVE_STAGED_UPLOADS,
    uploadIdleTtlMs: Long = UPLOAD_IDLE_TTL_MS,
    completedJobTtlMs: Long = COMPLETED_JOB_TTL_MS,
    clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    scope: CoroutineScope? = null,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    userNotificationEmitter: UserNotificationEmitter = UserNotificationEmitter.Noop,
    importCoordinator: ImportOperationCoordinator = ImportOperationCoordinator(),
) : ImportJobLifecycle,
    TautulliImportJobPort {
    override val shutdownTaskName: String = "tautulli-import-jobs"
    private val stateLock = Any()
    private val jobMeta = ConcurrentHashMap<String, TautulliJobMetadata>()

    private val registry =
        BackgroundJobRegistry<TautulliImportProgress, TautulliImportReport>(
            scopeName = shutdownTaskName,
            resourceName = "TautulliImportJob",
            shuttingDownMessage = SHUTTING_DOWN_MESSAGE,
            completedJobTtlMs = completedJobTtlMs,
            maxRetainedFinishedJobs = MAX_JOB_SNAPSHOTS,
            clock = clock,
            idGenerator = idGenerator,
            parentScope = scope,
            webhookEmitter = webhookEmitter,
            userNotificationEmitter = userNotificationEmitter,
            importCoordinator = importCoordinator,
            stateLock = stateLock,
            onJobEvicted = { jobMeta.remove(it) },
            logger = LoggerFactory.getLogger(TautulliImportJobManager::class.java),
        )

    private val uploadStager =
        TautulliUploadStager(
            stagingDir = stagingDir,
            maxUncompressedBytes = maxUncompressedBytes,
            maxChunkBytes = maxChunkBytes,
            maxActiveStagedUploads = maxActiveStagedUploads,
            uploadIdleTtlMs = uploadIdleTtlMs,
            clock = clock,
            idGenerator = idGenerator,
            stateLock = stateLock,
            isStopped = { registry.isStopped },
        )

    private data class TautulliJobMetadata(
        val uploadId: String?,
        val dryRun: Boolean,
        val requestedServerId: String?,
    )

    /** Creates a new staged upload session after purging expired sessions. */
    override suspend fun createUpload(
        fileName: String,
        contentEncoding: String,
        totalSizeBytes: Long?,
    ): Either<MiruError, CreateTautulliUploadResponse> =
        uploadStager.createUpload(
            fileName = fileName,
            contentEncoding = contentEncoding,
            totalSizeBytes = totalSizeBytes,
        )

    /** Appends an ordered binary chunk to the staged upload [uploadId]. */
    override suspend fun appendChunk(
        uploadId: String,
        chunkIndex: Int,
        reader: ImportChunkReader,
        declaredLength: Long?,
    ): Either<MiruError, TautulliUploadChunkResponse> =
        uploadStager.appendChunk(
            uploadId = uploadId,
            chunkIndex = chunkIndex,
            reader = reader,
            declaredLength = declaredLength,
        )

    /** Finalizes a staged upload: gunzips if gzip-encoded (enforcing zip-bomb limit) and checks SQLite header. */
    override suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizeTautulliUploadResponse> =
        uploadStager.finalizeUpload(uploadId)

    /** Cancels any active job for [uploadId], deletes staged temp files, and removes the upload. */
    override suspend fun deleteUpload(uploadId: String): Either<MiruError, Unit> =
        uploadStager.deleteUpload(uploadId) { activeJobId ->
            registry.cancelAndAwaitIncomplete(activeJobId)
        }

    /** Starts an asynchronous background import job against a finalized staged upload. */
    override suspend fun startJob(
        uploadId: String,
        dryRun: Boolean,
        serverId: String?,
        upgradeSparsePlays: Boolean,
        deduplicateExistingPlays: Boolean,
        actorAccountId: String?,
    ): Either<MiruError, TautulliImportJobResponse> =
        either {
            ensure(!registry.isStopped) { MiruError.Conflict(SHUTTING_DOWN_MESSAGE) }
            uploadStager
                .withReadyUpload(uploadId) { stagedDbPath ->
                    submitTautulliJob(
                        uploadId = uploadId,
                        dryRun = dryRun,
                        serverId = serverId,
                        actorAccountId = actorAccountId,
                        initialPhase = TautulliImportPhase.OPENING,
                        operationLabel = "Tautulli import",
                        ownerPrefix = "tautulli",
                        logLabel = "Tautulli import",
                        unexpectedErrorMessage = "Unexpected Tautulli import failure",
                    ) { ctx ->
                        tautulliImporterService.import(
                            file = stagedDbPath,
                            options = buildImportOptions(dryRun, serverId, upgradeSparsePlays, deduplicateExistingPlays),
                            onProgress = ctx::updateProgress,
                        )
                    }
                }.bind()
        }

    /** Starts an asynchronous background import job directly against a live Tautulli HTTP API v2 instance. */
    override suspend fun startApiJob(
        request: StartTautulliApiImportRequest,
        actorAccountId: String?,
    ): Either<MiruError, TautulliImportJobResponse> =
        either {
            ensure(!registry.isStopped) { MiruError.Conflict(SHUTTING_DOWN_MESSAGE) }
            val normalizedBaseUrl = TautulliApiClient.validateBaseUrlSyntax(request.baseUrl).bind()
            val validatedApiKey = TautulliApiClient.validateApiKey(request.apiKey).bind()
            uploadStager.purgeExpiredUploads()

            submitTautulliJob(
                uploadId = null,
                dryRun = request.dryRun,
                serverId = request.serverId,
                actorAccountId = actorAccountId,
                initialPhase = TautulliImportPhase.CONNECTING,
                operationLabel = "Tautulli API import",
                ownerPrefix = "tautulli-api",
                logLabel = "Tautulli API import",
                unexpectedErrorMessage = "Unexpected Tautulli API import failure",
                sanitizeUnexpectedError = { ex ->
                    TautulliApiClient.sanitizeApiKeyInText(
                        raw = ex.message ?: "Unexpected Tautulli API import failure",
                        apiKey = validatedApiKey,
                    ) to null
                },
                onBeforeStart = {
                    val activeApiJob = registry.hasActiveJob { jobMeta[it]?.uploadId == null }
                    ensure(!activeApiJob) {
                        MiruError.Conflict(
                            "A live Tautulli API import job is already running; wait for it to finish or cancel it first.",
                        )
                    }
                },
            ) { ctx ->
                tautulliImporterService.importFromApi(
                    baseUrl = normalizedBaseUrl,
                    apiKey = validatedApiKey,
                    options =
                        buildImportOptions(
                            dryRun = request.dryRun,
                            serverId = request.serverId,
                            upgradeSparsePlays = request.upgradeSparsePlays,
                            deduplicateExistingPlays = request.deduplicateExistingPlays,
                        ),
                    onProgress = ctx::updateProgress,
                )
            }.bind()
        }

    /** Returns the current status snapshot for [jobId]. */
    override fun getJob(jobId: String): Either<MiruError, TautulliImportJobResponse> {
        uploadStager.purgeExpiredUploads()
        return registry.get(jobId).fold(
            ifLeft = { Either.Left(it) },
            ifRight = { snapshot ->
                val meta =
                    jobMeta[jobId]
                        ?: return Either.Left(MiruError.NotFound("TautulliImportJob", jobId))
                Either.Right(snapshot.toResponse(meta))
            },
        )
    }

    /** Cancels a running Tautulli import job (upload or live API) and removes its snapshot. */
    override suspend fun cancelOrDeleteJob(jobId: String): Either<MiruError, Unit> = registry.cancelOrDelete(jobId)

    /** Re-enables staged uploads, sweeps crash-orphaned staging files, and ensures an active scope. */
    override fun start() {
        registry.start()
        sweepOrphanedStagedFiles()
    }

    /** Deletes any `miru-tautulli-staged-*` files in staging directory not owned by an active staged upload. */
    internal fun sweepOrphanedStagedFiles(): Int = uploadStager.sweepOrphanedStagedFiles()

    /** Cancels all running import jobs, shuts down the active child scope, and deletes all staged files. */
    override suspend fun stop() {
        val incompleteJobs = registry.stop()
        uploadStager.cleanupAllOnStop(incompleteJobs)
    }

    @Suppress("LongParameterList")
    private fun submitTautulliJob(
        uploadId: String?,
        dryRun: Boolean,
        serverId: String?,
        actorAccountId: String?,
        initialPhase: TautulliImportPhase,
        operationLabel: String,
        ownerPrefix: String,
        logLabel: String,
        unexpectedErrorMessage: String,
        sanitizeUnexpectedError: ((Throwable) -> Pair<String, Throwable?>)? = null,
        onBeforeStart: (Raise<MiruError>.() -> Unit)? = null,
        execute: suspend (BackgroundJobContext<TautulliImportProgress>) -> Either<MiruError, TautulliImportReport>,
    ): Either<MiruError, TautulliImportJobResponse> {
        val jobId = idGenerator()
        val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
        val meta = TautulliJobMetadata(uploadId = uploadId, dryRun = dryRun, requestedServerId = normalizedServerId)

        return registry
            .submit(
                BackgroundJobSpec(
                    jobId = jobId,
                    initialProgress = TautulliImportProgress(phase = initialPhase),
                    leaseSpec = if (!dryRun) BackgroundJobLeaseSpec(operationLabel, "$ownerPrefix:$jobId") else null,
                    cancelledMessage = "Tautulli import job was cancelled",
                    unexpectedErrorMessage = unexpectedErrorMessage,
                    logLabel = logLabel,
                    sanitizeUnexpectedError = sanitizeUnexpectedError,
                    finalizeProgress = { _, report ->
                        TautulliImportProgress(
                            phase = TautulliImportPhase.DONE,
                            rowsRead = report.historyRowsRead,
                            totalRows = if (uploadId == null) report.historyRowsRead else null,
                            historyImported = report.historyImported,
                            historyUpgraded = report.historyUpgraded,
                            historySkippedDuplicate = report.historySkippedDuplicate,
                            historySkippedSemanticDuplicate = report.historySkippedSemanticDuplicate,
                            malformedRows = report.malformedRows,
                        )
                    },
                    onBeforeStart = onBeforeStart,
                    onRegistered = { id, _ ->
                        jobMeta[id] = meta
                        if (uploadId != null) {
                            uploadStager.bindActiveJob(uploadId, id)
                        }
                    },
                    onBeforeCompleted =
                        uploadId?.let { stagedId ->
                            { id, _ -> uploadStager.completeUploadJob(stagedId, id, deleteAfterCommit = !dryRun) }
                        },
                    onCompletedWebhook = { completion ->
                        WebhookEvent.ImportCompleted(
                            serverId = completion.report.serverId.takeIf { it.isNotBlank() },
                            jobId = completion.jobId,
                            dryRun = completion.report.dryRun,
                            usersUpserted = completion.report.usersUpserted,
                            historyImported = completion.report.historyImported,
                            historySkippedDuplicate = completion.report.historySkippedDuplicate,
                            malformedRows = completion.report.malformedRows,
                            durationMs = completion.durationMs,
                            timestampMs = completion.finishedAtMs,
                            source = "tautulli",
                        )
                    },
                    onCompletedNotification = { completion ->
                        actorAccountId?.trim()?.takeIf { it.isNotEmpty() }?.let { accountId ->
                            UserNotification(
                                targetAccountId = accountId,
                                kind = UserNotificationKind.IMPORT_COMPLETED,
                                severity = UserNotificationSeverity.SUCCESS,
                                title = if (completion.report.dryRun) "Tautulli dry-run complete" else "Tautulli import complete",
                                detail =
                                    buildPlayImportDetail(
                                        imported = completion.report.historyImported,
                                        upgraded = completion.report.historyUpgraded,
                                        dryRun = completion.report.dryRun,
                                    ),
                                dedupeKey = "import:tautulli:${completion.jobId}",
                                inlineScope = "import:tautulli",
                                actionHref = "/admin?section=import&source=tautulli",
                                actionLabel = "View import",
                                createdAtMs = completion.finishedAtMs,
                            )
                        }
                    },
                    onFailed =
                        uploadId?.let { stagedId ->
                            { id, finishedAtMs, _ -> uploadStager.releaseActiveJob(stagedId, id, finishedAtMs) }
                        },
                    onFailedWebhook = { failure ->
                        WebhookEvent.ImportFailed(
                            serverId = normalizedServerId,
                            jobId = failure.jobId,
                            dryRun = dryRun,
                            reason = failure.problem.detail,
                            durationMs = failure.durationMs,
                            timestampMs = failure.finishedAtMs,
                            source = "tautulli",
                        )
                    },
                    onFailedNotification = { failure, cancelled ->
                        buildImportFailureNotification(
                            actorAccountId = actorAccountId,
                            sourceLabel = "Tautulli import",
                            sourceParam = "tautulli",
                            jobId = failure.jobId,
                            failure = failure,
                            cancelled = cancelled,
                        )
                    },
                    onRemoved =
                        uploadId?.let { stagedId ->
                            { id -> uploadStager.releaseActiveJob(stagedId, id) }
                        },
                    execute = execute,
                ),
            ).map { it.toResponse(meta) }
    }

    private fun buildImportOptions(
        dryRun: Boolean,
        serverId: String?,
        upgradeSparsePlays: Boolean,
        deduplicateExistingPlays: Boolean,
    ): TautulliImportOptions =
        TautulliImportOptions(
            dryRun = dryRun,
            serverId = serverId?.trim()?.takeIf { it.isNotEmpty() },
            watchedThresholdPercent = watchedThresholdPercent,
            upgradeSparsePlays = upgradeSparsePlays,
            deduplicateExistingPlays = deduplicateExistingPlays,
        )

    private fun BackgroundJobSnapshot<TautulliImportProgress, TautulliImportReport>.toResponse(
        meta: TautulliJobMetadata,
    ): TautulliImportJobResponse =
        TautulliImportJobResponse(
            jobId = jobId,
            uploadId = meta.uploadId,
            dryRun = meta.dryRun,
            status = status.toTautulliStatus(),
            progress = progress,
            report = report,
            error = error,
            startedAtMs = startedAtMs,
            finishedAtMs = finishedAtMs,
        )

    companion object {
        const val MAX_CHUNK_BYTES: Long = TAUTULLI_MAX_CHUNK_BYTES
        const val MAX_ACTIVE_STAGED_UPLOADS: Int = 2
        const val UPLOAD_IDLE_TTL_MS: Long = 30L * 60L * 1000L
        const val COMPLETED_JOB_TTL_MS: Long = 30L * 60L * 1000L
        const val MAX_JOB_SNAPSHOTS: Int = 32
    }
}

private fun BackgroundJobStatus.toTautulliStatus(): TautulliImportJobStatus =
    when (this) {
        BackgroundJobStatus.QUEUED, BackgroundJobStatus.RUNNING -> TautulliImportJobStatus.RUNNING
        BackgroundJobStatus.COMPLETED -> TautulliImportJobStatus.COMPLETED
        BackgroundJobStatus.FAILED, BackgroundJobStatus.CANCELLED -> TautulliImportJobStatus.FAILED
    }
