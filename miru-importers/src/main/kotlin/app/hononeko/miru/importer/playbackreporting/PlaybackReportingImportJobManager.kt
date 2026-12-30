package app.hononeko.miru.importer.playbackreporting

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.BackgroundJobLeaseSpec
import app.hononeko.miru.importer.core.BackgroundJobRegistry
import app.hononeko.miru.importer.core.BackgroundJobSnapshot
import app.hononeko.miru.importer.core.BackgroundJobSpec
import app.hononeko.miru.importer.core.BackgroundJobStatus
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.core.buildImportFailureNotification
import app.hononeko.miru.importer.core.buildPlayImportDetail
import app.hononeko.miru.importer.port.CreatePlaybackReportingUploadResponse
import app.hononeko.miru.importer.port.DEFAULT_PLAYBACK_REPORTING_MAX_UPLOAD_BYTES
import app.hononeko.miru.importer.port.DEFAULT_PLAYBACK_REPORTING_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.importer.port.FinalizePlaybackReportingUploadResponse
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.PLAYBACK_REPORTING_MAX_CHUNK_BYTES
import app.hononeko.miru.importer.port.PlaybackReportingImportJobPort
import app.hononeko.miru.importer.port.PlaybackReportingImportJobResponse
import app.hononeko.miru.importer.port.PlaybackReportingImportJobStatus
import app.hononeko.miru.importer.port.PlaybackReportingImportOptions
import app.hononeko.miru.importer.port.PlaybackReportingImportPhase
import app.hononeko.miru.importer.port.PlaybackReportingImportProgress
import app.hononeko.miru.importer.port.PlaybackReportingImportReport
import app.hononeko.miru.importer.port.PlaybackReportingUploadChunkResponse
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

private const val SHUTTING_DOWN_MESSAGE = "Playback Reporting import manager is shutting down"

/**
 * Coordinates staged chunked Jellyfin Playback Reporting uploads (SQLite/TSV, identity/gzip) and
 * executes background import jobs via [PlaybackReportingUploadStager] and [BackgroundJobRegistry].
 */
class PlaybackReportingImportJobManager(
    private val importerService: PlaybackReportingImporterService,
    stagingDir: Path,
    maxUncompressedBytes: Long = DEFAULT_PLAYBACK_REPORTING_MAX_UPLOAD_BYTES,
    private val watchedThresholdPercent: Int = DEFAULT_PLAYBACK_REPORTING_WATCHED_THRESHOLD_PERCENT,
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
    PlaybackReportingImportJobPort {
    override val shutdownTaskName: String = "playback-reporting-import-jobs"
    private val stateLock = Any()
    private val jobMeta = ConcurrentHashMap<String, PlaybackReportingJobMetadata>()

    private val registry =
        BackgroundJobRegistry<PlaybackReportingImportProgress, PlaybackReportingImportReport>(
            scopeName = shutdownTaskName,
            resourceName = "PlaybackReportingImportJob",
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
            logger = LoggerFactory.getLogger(PlaybackReportingImportJobManager::class.java),
        )

    private val uploadStager =
        PlaybackReportingUploadStager(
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

    private data class PlaybackReportingJobMetadata(
        val uploadId: String,
        val dryRun: Boolean,
        val requestedServerId: String?,
    )

    private data class PlaybackReportingJobRequest(
        val jobId: String,
        val uploadId: String,
        val stagedPath: Path,
        val dryRun: Boolean,
        val serverId: String?,
        val sourceTimezone: String,
        val upgradeSparsePlays: Boolean,
        val deduplicateExistingPlays: Boolean,
        val actorAccountId: String?,
        val meta: PlaybackReportingJobMetadata,
    )

    override suspend fun createUpload(
        fileName: String,
        contentEncoding: String,
        totalSizeBytes: Long?,
    ): Either<MiruError, CreatePlaybackReportingUploadResponse> =
        uploadStager.createUpload(fileName, contentEncoding, totalSizeBytes)

    override suspend fun appendChunk(
        uploadId: String,
        chunkIndex: Int,
        reader: ImportChunkReader,
        declaredLength: Long?,
    ): Either<MiruError, PlaybackReportingUploadChunkResponse> =
        uploadStager.appendChunk(uploadId, chunkIndex, reader, declaredLength)

    override suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizePlaybackReportingUploadResponse> =
        uploadStager.finalizeUpload(uploadId)

    override suspend fun deleteUpload(uploadId: String): Either<MiruError, Unit> =
        uploadStager.deleteUpload(uploadId) { activeJobId ->
            registry.cancelAndAwaitIncomplete(activeJobId)
        }

    override suspend fun startJob(
        uploadId: String,
        dryRun: Boolean,
        serverId: String?,
        sourceTimezone: String,
        upgradeSparsePlays: Boolean,
        deduplicateExistingPlays: Boolean,
        actorAccountId: String?,
    ): Either<MiruError, PlaybackReportingImportJobResponse> =
        either {
            ensure(!registry.isStopped) { MiruError.Conflict(SHUTTING_DOWN_MESSAGE) }
            PlaybackReportingParsers.parseTimeZone(sourceTimezone).fold(
                ifLeft = { message ->
                    raise(
                        MiruError.ValidationError(
                            message = message,
                            fieldErrors = mapOf("sourceTimezone" to message),
                        ),
                    )
                },
                ifRight = {},
            )
            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            uploadStager
                .withReadyUpload(uploadId) { stagedPath ->
                    val jobId = idGenerator()
                    val meta =
                        PlaybackReportingJobMetadata(
                            uploadId = uploadId,
                            dryRun = dryRun,
                            requestedServerId = normalizedServerId,
                        )
                    val spec =
                        buildJobSpec(
                            PlaybackReportingJobRequest(
                                jobId = jobId,
                                uploadId = uploadId,
                                stagedPath = stagedPath,
                                dryRun = dryRun,
                                serverId = normalizedServerId,
                                sourceTimezone = sourceTimezone,
                                upgradeSparsePlays = upgradeSparsePlays,
                                deduplicateExistingPlays = deduplicateExistingPlays,
                                actorAccountId = actorAccountId,
                                meta = meta,
                            ),
                        )
                    registry.submit(spec).map { it.toResponse(meta) }
                }.bind()
        }

    private fun buildJobSpec(
        req: PlaybackReportingJobRequest,
    ): BackgroundJobSpec<PlaybackReportingImportProgress, PlaybackReportingImportReport> =
        BackgroundJobSpec(
            jobId = req.jobId,
            initialProgress = PlaybackReportingImportProgress(phase = PlaybackReportingImportPhase.OPENING),
            leaseSpec =
                if (!req.dryRun) {
                    BackgroundJobLeaseSpec("Playback Reporting import", "playback-reporting:${req.jobId}")
                } else {
                    null
                },
            cancelledMessage = "Playback Reporting import job was cancelled",
            unexpectedErrorMessage = "Unexpected Playback Reporting import failure",
            logLabel = "Playback Reporting import",
            finalizeProgress = { _, report ->
                PlaybackReportingImportProgress(
                    phase = PlaybackReportingImportPhase.DONE,
                    rowsRead = report.historyRowsRead,
                    historyImported = report.historyImported,
                    historyUpgraded = report.historyUpgraded,
                    historySkippedDuplicate = report.historySkippedDuplicate,
                    historySkippedSemanticDuplicate = report.historySkippedSemanticDuplicate,
                    malformedRows = report.malformedRows,
                )
            },
            onRegistered = { id, _ ->
                jobMeta[id] = req.meta
                uploadStager.bindActiveJob(req.uploadId, id)
            },
            onBeforeCompleted = { id, _ ->
                uploadStager.completeUploadJob(req.uploadId, id, deleteAfterCommit = !req.dryRun)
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
                    source = PLAYBACK_REPORTING_SOURCE_NAME,
                )
            },
            onCompletedNotification = { completion ->
                buildCompletedNotification(req.actorAccountId, completion)
            },
            onFailed = { id, finishedAtMs, _ ->
                uploadStager.releaseActiveJob(req.uploadId, id, finishedAtMs)
            },
            onFailedWebhook = { failure ->
                WebhookEvent.ImportFailed(
                    serverId = req.serverId,
                    jobId = failure.jobId,
                    dryRun = req.dryRun,
                    reason = failure.problem.detail,
                    durationMs = failure.durationMs,
                    timestampMs = failure.finishedAtMs,
                    source = PLAYBACK_REPORTING_SOURCE_NAME,
                )
            },
            onFailedNotification = { failure, cancelled ->
                buildImportFailureNotification(
                    actorAccountId = req.actorAccountId,
                    sourceLabel = "Playback Reporting import",
                    sourceParam = "playback-reporting",
                    jobId = failure.jobId,
                    failure = failure,
                    cancelled = cancelled,
                )
            },
            onRemoved = { id -> uploadStager.releaseActiveJob(req.uploadId, id) },
            execute = { ctx ->
                importerService.import(
                    file = req.stagedPath,
                    options =
                        PlaybackReportingImportOptions(
                            dryRun = req.dryRun,
                            serverId = req.serverId,
                            sourceTimezone = req.sourceTimezone,
                            watchedThresholdPercent = watchedThresholdPercent,
                            upgradeSparsePlays = req.upgradeSparsePlays,
                            deduplicateExistingPlays = req.deduplicateExistingPlays,
                        ),
                    onProgress = ctx::updateProgress,
                )
            },
        )

    private fun buildCompletedNotification(
        actorAccountId: String?,
        completion: app.hononeko.miru.importer.core.BackgroundJobCompletion<PlaybackReportingImportReport>,
    ): UserNotification? =
        actorAccountId?.trim()?.takeIf { it.isNotEmpty() }?.let { accountId ->
            UserNotification(
                targetAccountId = accountId,
                kind = UserNotificationKind.IMPORT_COMPLETED,
                severity = UserNotificationSeverity.SUCCESS,
                title =
                    if (completion.report.dryRun) {
                        "Playback Reporting dry-run complete"
                    } else {
                        "Playback Reporting import complete"
                    },
                detail =
                    buildPlayImportDetail(
                        imported = completion.report.historyImported,
                        upgraded = completion.report.historyUpgraded,
                        dryRun = completion.report.dryRun,
                    ),
                dedupeKey = "import:playback-reporting:${completion.jobId}",
                inlineScope = "import:playback-reporting",
                actionHref = "/admin?section=import&source=playback-reporting",
                actionLabel = "View import",
                createdAtMs = completion.finishedAtMs,
            )
        }

    override fun getJob(jobId: String): Either<MiruError, PlaybackReportingImportJobResponse> {
        uploadStager.purgeExpiredUploads()
        return registry.get(jobId).fold(
            ifLeft = { Either.Left(it) },
            ifRight = { snapshot ->
                val meta =
                    jobMeta[jobId]
                        ?: return Either.Left(MiruError.NotFound("PlaybackReportingImportJob", jobId))
                Either.Right(snapshot.toResponse(meta))
            },
        )
    }

    override suspend fun cancelOrDeleteJob(jobId: String): Either<MiruError, Unit> = registry.cancelOrDelete(jobId)

    override fun start() {
        registry.start()
        uploadStager.sweepOrphanedStagedFiles()
    }

    override suspend fun stop() {
        val incompleteJobs = registry.stop()
        uploadStager.cleanupAllOnStop(incompleteJobs)
    }

    private fun BackgroundJobSnapshot<PlaybackReportingImportProgress, PlaybackReportingImportReport>.toResponse(
        meta: PlaybackReportingJobMetadata,
    ): PlaybackReportingImportJobResponse =
        PlaybackReportingImportJobResponse(
            jobId = jobId,
            uploadId = meta.uploadId,
            dryRun = meta.dryRun,
            status = status.toPlaybackReportingStatus(),
            progress = progress,
            report = report,
            error = error,
            startedAtMs = startedAtMs,
            finishedAtMs = finishedAtMs,
        )

    companion object {
        const val MAX_CHUNK_BYTES: Long = PLAYBACK_REPORTING_MAX_CHUNK_BYTES
        const val MAX_ACTIVE_STAGED_UPLOADS: Int = 2
        const val UPLOAD_IDLE_TTL_MS: Long = 30L * 60L * 1000L
        const val COMPLETED_JOB_TTL_MS: Long = 30L * 60L * 1000L
        const val MAX_JOB_SNAPSHOTS: Int = 32
    }
}

private fun BackgroundJobStatus.toPlaybackReportingStatus(): PlaybackReportingImportJobStatus =
    when (this) {
        BackgroundJobStatus.QUEUED, BackgroundJobStatus.RUNNING -> PlaybackReportingImportJobStatus.RUNNING
        BackgroundJobStatus.COMPLETED -> PlaybackReportingImportJobStatus.COMPLETED
        BackgroundJobStatus.FAILED, BackgroundJobStatus.CANCELLED -> PlaybackReportingImportJobStatus.FAILED
    }
