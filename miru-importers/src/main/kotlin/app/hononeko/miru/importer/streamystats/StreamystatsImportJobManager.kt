package app.hononeko.miru.importer.streamystats

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.BackgroundJobLeaseSpec
import app.hononeko.miru.importer.core.BackgroundJobRegistry
import app.hononeko.miru.importer.core.BackgroundJobSnapshot
import app.hononeko.miru.importer.core.BackgroundJobSpec
import app.hononeko.miru.importer.core.BackgroundJobStatus
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.core.buildImportFailureNotification
import app.hononeko.miru.importer.core.buildPlayImportDetail
import app.hononeko.miru.importer.port.CreateStreamystatsUploadResponse
import app.hononeko.miru.importer.port.DEFAULT_STREAMYSTATS_MAX_UPLOAD_BYTES
import app.hononeko.miru.importer.port.DEFAULT_STREAMYSTATS_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.importer.port.FinalizeStreamystatsUploadResponse
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.RunStreamystatsImportRequest
import app.hononeko.miru.importer.port.STREAMYSTATS_MAX_CHUNK_BYTES
import app.hononeko.miru.importer.port.StreamystatsImportJobPort
import app.hononeko.miru.importer.port.StreamystatsImportJobResponse
import app.hononeko.miru.importer.port.StreamystatsImportJobStatus
import app.hononeko.miru.importer.port.StreamystatsImportOptions
import app.hononeko.miru.importer.port.StreamystatsImportPhase
import app.hononeko.miru.importer.port.StreamystatsImportProgress
import app.hononeko.miru.importer.port.StreamystatsImportReport
import app.hononeko.miru.importer.port.StreamystatsInspectResponse
import app.hononeko.miru.importer.port.StreamystatsUploadChunkResponse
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
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val SHUTTING_DOWN_MESSAGE = "Streamystats import manager is shutting down"

/**
 * Coordinates staged chunked (optionally gzip-compressed) Streamystats JSON backup uploads,
 * metadata inspection, and background import jobs via [StreamystatsUploadStager] and
 * [BackgroundJobRegistry].
 */
class StreamystatsImportJobManager(
    private val streamystatsImporterService: StreamystatsImporterService,
    stagingDir: Path,
    maxUncompressedBytes: Long = DEFAULT_STREAMYSTATS_MAX_UPLOAD_BYTES,
    private val watchedThresholdPercent: Int = DEFAULT_STREAMYSTATS_WATCHED_THRESHOLD_PERCENT,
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
    StreamystatsImportJobPort {
    override val shutdownTaskName: String = "streamystats-import-jobs"
    private val stateLock = Any()
    private val jobMeta = ConcurrentHashMap<String, StreamystatsJobMetadata>()

    private val registry =
        BackgroundJobRegistry<StreamystatsImportProgress, StreamystatsImportReport>(
            scopeName = shutdownTaskName,
            resourceName = "StreamystatsImportJob",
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
            logger = LoggerFactory.getLogger(StreamystatsImportJobManager::class.java),
        )

    private val uploadStager =
        StreamystatsUploadStager(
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

    private data class StreamystatsJobMetadata(
        val uploadId: String,
        val dryRun: Boolean,
        val requestedServerId: String?,
    )

    override suspend fun createUpload(
        fileName: String,
        contentEncoding: String,
        totalSizeBytes: Long?,
    ): Either<MiruError, CreateStreamystatsUploadResponse> =
        uploadStager.createUpload(fileName, contentEncoding, totalSizeBytes)

    override suspend fun appendChunk(
        uploadId: String,
        chunkIndex: Int,
        reader: ImportChunkReader,
        declaredLength: Long?,
    ): Either<MiruError, StreamystatsUploadChunkResponse> =
        uploadStager.appendChunk(uploadId, chunkIndex, reader, declaredLength)

    override suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizeStreamystatsUploadResponse> =
        uploadStager.finalizeUpload(uploadId)

    override suspend fun deleteUpload(uploadId: String): Either<MiruError, Unit> =
        uploadStager.deleteUpload(uploadId) { activeJobId ->
            registry.cancelAndAwaitIncomplete(activeJobId)
        }

    override suspend fun inspectUpload(uploadId: String): Either<MiruError, StreamystatsInspectResponse> =
        either {
            ensure(!registry.isStopped) { MiruError.Conflict(SHUTTING_DOWN_MESSAGE) }
            uploadStager
                .withReadyUpload(uploadId) { stagedPath ->
                    streamystatsImporterService.inspect(stagedPath)
                }.bind()
        }

    private data class StreamystatsJobLaunchContext(
        val jobId: String,
        val uploadId: String,
        val stagedPath: Path,
        val request: RunStreamystatsImportRequest,
        val normalizedServerId: String?,
        val actorAccountId: String?,
    )

    override suspend fun startJob(
        uploadId: String,
        request: RunStreamystatsImportRequest,
        actorAccountId: String?,
    ): Either<MiruError, StreamystatsImportJobResponse> =
        either {
            ensure(!registry.isStopped) { MiruError.Conflict(SHUTTING_DOWN_MESSAGE) }
            uploadStager
                .withReadyUpload(uploadId) { stagedPath ->
                    val jobId = idGenerator()
                    val normalizedServerId = request.serverId?.trim()?.takeIf { it.isNotEmpty() }
                    val meta = StreamystatsJobMetadata(uploadId, request.dryRun, normalizedServerId)
                    val ctx =
                        StreamystatsJobLaunchContext(
                            jobId = jobId,
                            uploadId = uploadId,
                            stagedPath = stagedPath,
                            request = request,
                            normalizedServerId = normalizedServerId,
                            actorAccountId = actorAccountId,
                        )
                    registry.submit(buildJobSpec(ctx)).map { it.toResponse(meta) }
                }.bind()
        }

    private fun buildJobSpec(
        launch: StreamystatsJobLaunchContext,
    ): BackgroundJobSpec<StreamystatsImportProgress, StreamystatsImportReport> =
        BackgroundJobSpec(
            jobId = launch.jobId,
            initialProgress = StreamystatsImportProgress(phase = StreamystatsImportPhase.OPENING),
            leaseSpec =
                if (!launch.request.dryRun) {
                    BackgroundJobLeaseSpec("Streamystats import", "streamystats:${launch.jobId}")
                } else {
                    null
                },
            cancelledMessage = "Streamystats import job was cancelled",
            unexpectedErrorMessage = "Unexpected Streamystats import failure",
            logLabel = "Streamystats import",
            finalizeProgress = { _, report -> report.toDoneProgress() },
            onRegistered = { id, _ ->
                jobMeta[id] = StreamystatsJobMetadata(launch.uploadId, launch.request.dryRun, launch.normalizedServerId)
                uploadStager.bindActiveJob(launch.uploadId, id)
            },
            onBeforeCompleted = { id, _ ->
                uploadStager.completeUploadJob(launch.uploadId, id, deleteAfterCommit = !launch.request.dryRun)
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
                    source = "streamystats",
                )
            },
            onCompletedNotification = { completion ->
                buildCompletedNotification(launch.actorAccountId, completion.jobId, completion.report, completion.finishedAtMs)
            },
            onFailed = { id, finishedAtMs, _ -> uploadStager.releaseActiveJob(launch.uploadId, id, finishedAtMs) },
            onFailedWebhook = { failure ->
                WebhookEvent.ImportFailed(
                    serverId = launch.normalizedServerId,
                    jobId = failure.jobId,
                    dryRun = launch.request.dryRun,
                    reason = failure.problem.detail,
                    durationMs = failure.durationMs,
                    timestampMs = failure.finishedAtMs,
                    source = "streamystats",
                )
            },
            onFailedNotification = { failure, cancelled ->
                buildImportFailureNotification(
                    actorAccountId = launch.actorAccountId,
                    sourceLabel = "Streamystats import",
                    sourceParam = "streamystats",
                    jobId = failure.jobId,
                    failure = failure,
                    cancelled = cancelled,
                )
            },
            onRemoved = { id -> uploadStager.releaseActiveJob(launch.uploadId, id) },
            execute = { ctx ->
                streamystatsImporterService.import(
                    file = launch.stagedPath,
                    options =
                        StreamystatsImportOptions(
                            dryRun = launch.request.dryRun,
                            serverId = launch.normalizedServerId,
                            includeInferred = launch.request.includeInferred,
                            watchedThresholdPercent = watchedThresholdPercent,
                            upgradeSparsePlays = launch.request.upgradeSparsePlays,
                            deduplicateExistingPlays = launch.request.deduplicateExistingPlays,
                        ),
                    onProgress = ctx::updateProgress,
                )
            },
        )

    private fun buildCompletedNotification(
        actorAccountId: String?,
        jobId: String,
        report: StreamystatsImportReport,
        finishedAtMs: Long,
    ): UserNotification? {
        val accountId = actorAccountId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return UserNotification(
            targetAccountId = accountId,
            kind = UserNotificationKind.IMPORT_COMPLETED,
            severity = UserNotificationSeverity.SUCCESS,
            title = if (report.dryRun) "Streamystats dry-run complete" else "Streamystats import complete",
            detail = buildPlayImportDetail(imported = report.historyImported, upgraded = report.historyUpgraded, dryRun = report.dryRun),
            dedupeKey = "import:streamystats:$jobId",
            inlineScope = "import:streamystats",
            actionHref = "/admin?section=import&source=streamystats",
            actionLabel = "View import",
            createdAtMs = finishedAtMs,
        )
    }

    private fun StreamystatsImportReport.toDoneProgress(): StreamystatsImportProgress =
        StreamystatsImportProgress(
            phase = StreamystatsImportPhase.DONE,
            rowsRead = historyRowsRead,
            totalRows = historyRowsRead,
            historyImported = historyImported,
            historyUpgraded = historyUpgraded,
            historySkippedDuplicate = historySkippedDuplicate,
            historySkippedSemanticDuplicate = historySkippedSemanticDuplicate,
            inferredPlaysSkipped = inferredPlaysSkipped,
            activeZeroDurationSkipped = activeZeroDurationSkipped,
            malformedRows = malformedRows,
        )

    override fun getJob(jobId: String): Either<MiruError, StreamystatsImportJobResponse> {
        uploadStager.purgeExpiredUploads()
        return registry.get(jobId).fold(
            ifLeft = { Either.Left(it) },
            ifRight = { snapshot ->
                val meta =
                    jobMeta[jobId]
                        ?: return Either.Left(MiruError.NotFound("StreamystatsImportJob", jobId))
                Either.Right(snapshot.toResponse(meta))
            },
        )
    }

    override suspend fun cancelOrDeleteJob(jobId: String): Either<MiruError, Unit> = registry.cancelOrDelete(jobId)

    override fun start() {
        uploadStager.sweepOrphanedStagedFiles()
        registry.start()
    }

    override suspend fun stop() {
        val incompleteJobs = registry.stop()
        uploadStager.cleanupAllOnStop(incompleteJobs)
    }

    private fun BackgroundJobSnapshot<StreamystatsImportProgress, StreamystatsImportReport>.toResponse(
        meta: StreamystatsJobMetadata,
    ): StreamystatsImportJobResponse =
        StreamystatsImportJobResponse(
            jobId = jobId,
            uploadId = meta.uploadId,
            dryRun = meta.dryRun,
            status = status.toStreamystatsStatus(),
            progress = progress,
            report = report,
            error = error,
            startedAtMs = startedAtMs,
            finishedAtMs = finishedAtMs,
        )

    companion object {
        const val MAX_CHUNK_BYTES: Long = STREAMYSTATS_MAX_CHUNK_BYTES
        const val MAX_ACTIVE_STAGED_UPLOADS: Int = 2
        const val UPLOAD_IDLE_TTL_MS: Long = 30L * 60L * 1000L
        const val COMPLETED_JOB_TTL_MS: Long = 30L * 60L * 1000L
        const val MAX_JOB_SNAPSHOTS: Int = 32
    }
}

private fun BackgroundJobStatus.toStreamystatsStatus(): StreamystatsImportJobStatus =
    when (this) {
        BackgroundJobStatus.QUEUED, BackgroundJobStatus.RUNNING -> StreamystatsImportJobStatus.RUNNING
        BackgroundJobStatus.COMPLETED -> StreamystatsImportJobStatus.COMPLETED
        BackgroundJobStatus.FAILED, BackgroundJobStatus.CANCELLED -> StreamystatsImportJobStatus.FAILED
    }
