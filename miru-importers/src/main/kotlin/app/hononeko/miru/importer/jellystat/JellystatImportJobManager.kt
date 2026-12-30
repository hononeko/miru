package app.hononeko.miru.importer.jellystat

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.BackgroundJobContext
import app.hononeko.miru.importer.core.BackgroundJobLeaseSpec
import app.hononeko.miru.importer.core.BackgroundJobRegistry
import app.hononeko.miru.importer.core.BackgroundJobSnapshot
import app.hononeko.miru.importer.core.BackgroundJobSpec
import app.hononeko.miru.importer.core.BackgroundJobStatus
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.core.StagedChunkUploadStore
import app.hononeko.miru.importer.core.StagedUploadSpec
import app.hononeko.miru.importer.core.buildImportFailureNotification
import app.hononeko.miru.importer.core.buildPlayImportDetail
import app.hononeko.miru.importer.port.CreateJellystatUploadResponse
import app.hononeko.miru.importer.port.DEFAULT_JELLYSTAT_MAX_UPLOAD_BYTES
import app.hononeko.miru.importer.port.DEFAULT_JELLYSTAT_MIN_PLAY_DURATION_SECONDS
import app.hononeko.miru.importer.port.DEFAULT_JELLYSTAT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.importer.port.FinalizeJellystatUploadResponse
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.JELLYSTAT_MAX_CHUNK_BYTES
import app.hononeko.miru.importer.port.JellystatImportJobPort
import app.hononeko.miru.importer.port.JellystatImportJobResponse
import app.hononeko.miru.importer.port.JellystatImportJobStatus
import app.hononeko.miru.importer.port.JellystatImportOptions
import app.hononeko.miru.importer.port.JellystatImportPhase
import app.hononeko.miru.importer.port.JellystatImportProgress
import app.hononeko.miru.importer.port.JellystatImportReport
import app.hononeko.miru.importer.port.JellystatUploadChunkResponse
import app.hononeko.miru.importer.port.jellystatUploadTooLarge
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val SHUTTING_DOWN_MESSAGE = "Jellystat import manager is shutting down"

private val JELLYSTAT_UPLOAD_SPEC =
    StagedUploadSpec(
        filePrefix = "miru-jellystat-staged-",
        plainSuffix = ".json",
        gzipSuffix = ".json.gz",
        resourceName = "JellystatUpload",
        displayLabel = "Jellystat",
        emptyUploadMessage = "Uploaded Jellystat backup is empty",
        uploadTooLarge = ::jellystatUploadTooLarge,
    )

/**
 * Coordinates staged chunked (optionally gzip-compressed) Jellystat backup uploads and executes
 * background import jobs via [StagedChunkUploadStore] and [BackgroundJobRegistry].
 */
@Suppress("LongParameterList")
class JellystatImportJobManager(
    private val jellystatImporterService: JellystatImporterService,
    stagingDir: Path,
    maxUncompressedBytes: Long = DEFAULT_JELLYSTAT_MAX_UPLOAD_BYTES,
    private val watchedThresholdPercent: Int = DEFAULT_JELLYSTAT_WATCHED_THRESHOLD_PERCENT,
    private val minPlayDurationSeconds: Int = DEFAULT_JELLYSTAT_MIN_PLAY_DURATION_SECONDS,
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
    JellystatImportJobPort {
    override val shutdownTaskName: String = "jellystat-import-jobs"
    private val stateLock = Any()
    private val jobMeta = ConcurrentHashMap<String, JellystatJobMetadata>()

    private val registry =
        BackgroundJobRegistry<JellystatImportProgress, JellystatImportReport>(
            scopeName = shutdownTaskName,
            resourceName = "JellystatImportJob",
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
            logger = LoggerFactory.getLogger(JellystatImportJobManager::class.java),
        )

    private val uploadStore =
        StagedChunkUploadStore(
            spec = JELLYSTAT_UPLOAD_SPEC,
            stagingDir = stagingDir,
            maxUncompressedBytes = maxUncompressedBytes,
            maxChunkBytes = maxChunkBytes,
            maxActiveStagedUploads = maxActiveStagedUploads,
            uploadIdleTtlMs = uploadIdleTtlMs,
            clock = clock,
            idGenerator = idGenerator,
            stateLock = stateLock,
            isStopped = { registry.isStopped },
            logger = LoggerFactory.getLogger(JellystatImportJobManager::class.java),
        )

    private data class JellystatJobMetadata(
        val uploadId: String,
        val dryRun: Boolean,
        val requestedServerId: String?,
    )

    override suspend fun createUpload(
        fileName: String,
        contentEncoding: String,
        totalSizeBytes: Long?,
    ): Either<MiruError, CreateJellystatUploadResponse> =
        uploadStore.createUpload(fileName, contentEncoding, totalSizeBytes).map { created ->
            CreateJellystatUploadResponse(
                uploadId = created.uploadId,
                maxChunkBytes = created.maxChunkBytes,
                maxUncompressedBytes = created.maxUncompressedBytes,
                expiresAtMs = created.expiresAtMs,
            )
        }

    override suspend fun appendChunk(
        uploadId: String,
        chunkIndex: Int,
        reader: ImportChunkReader,
        declaredLength: Long?,
    ): Either<MiruError, JellystatUploadChunkResponse> =
        uploadStore.appendChunk(uploadId, chunkIndex, reader, declaredLength).map { chunk ->
            JellystatUploadChunkResponse(
                uploadId = chunk.uploadId,
                chunkIndex = chunk.chunkIndex,
                receivedBytes = chunk.receivedBytes,
            )
        }

    override suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizeJellystatUploadResponse> =
        uploadStore
            .finalizeUpload(uploadId) { stagedPath ->
                withContext(Dispatchers.IO) {
                    either {
                        val format = JellystatBackupReader.detectFormat(stagedPath, allowGzip = false).bind()
                        val firstServerId = JellystatBackupReader.peekFirstServerId(stagedPath, allowGzip = false)
                        val suggested = jellystatImporterService.suggestTargetServerId(firstServerId)
                        format to suggested
                    }
                }
            }.map { finalized ->
                FinalizeJellystatUploadResponse(
                    uploadId = finalized.uploadId,
                    ready = true,
                    uncompressedBytes = finalized.uncompressedBytes,
                    detectedFormat = finalized.metadata.first,
                    suggestedServerId = finalized.metadata.second,
                )
            }

    override suspend fun deleteUpload(uploadId: String): Either<MiruError, Unit> =
        uploadStore.deleteUpload(uploadId) { activeJobId ->
            registry.cancelAndAwaitIncomplete(activeJobId)
        }

    override suspend fun startJob(
        uploadId: String,
        dryRun: Boolean,
        serverId: String?,
        upgradeSparsePlays: Boolean,
        deduplicateExistingPlays: Boolean,
        actorAccountId: String?,
    ): Either<MiruError, JellystatImportJobResponse> =
        either {
            ensure(!registry.isStopped) { MiruError.Conflict(SHUTTING_DOWN_MESSAGE) }
            uploadStore
                .withReadyUpload(uploadId) { stagedPath ->
                    submitJob(
                        uploadId = uploadId,
                        dryRun = dryRun,
                        serverId = serverId,
                        actorAccountId = actorAccountId,
                    ) { ctx ->
                        jellystatImporterService.import(
                            file = stagedPath,
                            options =
                                JellystatImportOptions(
                                    dryRun = dryRun,
                                    serverId = serverId?.trim()?.takeIf { it.isNotEmpty() },
                                    watchedThresholdPercent = watchedThresholdPercent,
                                    minPlayDurationSeconds = minPlayDurationSeconds,
                                    upgradeSparsePlays = upgradeSparsePlays,
                                    deduplicateExistingPlays = deduplicateExistingPlays,
                                ),
                            onProgress = ctx::updateProgress,
                        )
                    }
                }.bind()
        }

    override fun getJob(jobId: String): Either<MiruError, JellystatImportJobResponse> {
        uploadStore.purgeExpiredUploads()
        return registry.get(jobId).fold(
            ifLeft = { Either.Left(it) },
            ifRight = { snapshot ->
                val meta =
                    jobMeta[jobId]
                        ?: return Either.Left(MiruError.NotFound("JellystatImportJob", jobId))
                Either.Right(snapshot.toResponse(meta))
            },
        )
    }

    override suspend fun cancelOrDeleteJob(jobId: String): Either<MiruError, Unit> = registry.cancelOrDelete(jobId)

    override fun start() {
        registry.start()
        uploadStore.sweepOrphanedStagedFiles()
    }

    override suspend fun stop() {
        val incompleteJobs = registry.stop()
        uploadStore.cleanupAllOnStop(incompleteJobs)
    }

    private fun submitJob(
        uploadId: String,
        dryRun: Boolean,
        serverId: String?,
        actorAccountId: String?,
        execute: suspend (BackgroundJobContext<JellystatImportProgress>) -> Either<MiruError, JellystatImportReport>,
    ): Either<MiruError, JellystatImportJobResponse> {
        val jobId = idGenerator()
        val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
        val meta = JellystatJobMetadata(uploadId = uploadId, dryRun = dryRun, requestedServerId = normalizedServerId)

        return registry
            .submit(
                BackgroundJobSpec(
                    jobId = jobId,
                    initialProgress = JellystatImportProgress(phase = JellystatImportPhase.OPENING),
                    leaseSpec = if (!dryRun) BackgroundJobLeaseSpec("Jellystat import", "jellystat:$jobId") else null,
                    cancelledMessage = "Jellystat import job was cancelled",
                    unexpectedErrorMessage = "Unexpected Jellystat import failure",
                    logLabel = "Jellystat import",
                    finalizeProgress = { current, report ->
                        JellystatImportProgress(
                            phase = JellystatImportPhase.DONE,
                            usersIndexed = current.usersIndexed,
                            metadataIndexed = current.metadataIndexed,
                            rowsRead = report.historyRowsRead,
                            historyImported = report.historyImported,
                            historyUpgraded = report.historyUpgraded,
                            historySkippedDuplicate = report.historySkippedDuplicate,
                            historySkippedSemanticDuplicate = report.historySkippedSemanticDuplicate,
                            historySkippedShort = report.historySkippedShort,
                            historySkippedUnsupportedMedia = report.historySkippedUnsupportedMedia,
                            malformedRows = report.malformedRows,
                        )
                    },
                    onRegistered = { id, _ ->
                        jobMeta[id] = meta
                        uploadStore.bindActiveJob(uploadId, id)
                    },
                    onBeforeCompleted = { id, _ ->
                        uploadStore.completeUploadJob(uploadId, id, deleteAfterCommit = !dryRun)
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
                        )
                    },
                    onCompletedNotification = { completion ->
                        actorAccountId?.trim()?.takeIf { it.isNotEmpty() }?.let { accountId ->
                            UserNotification(
                                targetAccountId = accountId,
                                kind = UserNotificationKind.IMPORT_COMPLETED,
                                severity = UserNotificationSeverity.SUCCESS,
                                title = if (completion.report.dryRun) "Jellystat dry-run complete" else "Jellystat import complete",
                                detail =
                                    buildPlayImportDetail(
                                        imported = completion.report.historyImported,
                                        upgraded = completion.report.historyUpgraded,
                                        dryRun = completion.report.dryRun,
                                    ),
                                dedupeKey = "import:jellystat:${completion.jobId}",
                                inlineScope = "import:jellystat",
                                actionHref = "/admin?section=import&source=jellystat",
                                actionLabel = "View import",
                                createdAtMs = completion.finishedAtMs,
                            )
                        }
                    },
                    onFailed = { id, finishedAtMs, _ ->
                        uploadStore.releaseActiveJob(uploadId, id, finishedAtMs)
                    },
                    onFailedWebhook = { failure ->
                        WebhookEvent.ImportFailed(
                            serverId = normalizedServerId,
                            jobId = failure.jobId,
                            dryRun = dryRun,
                            reason = failure.problem.detail,
                            durationMs = failure.durationMs,
                            timestampMs = failure.finishedAtMs,
                        )
                    },
                    onFailedNotification = { failure, cancelled ->
                        buildImportFailureNotification(
                            actorAccountId = actorAccountId,
                            sourceLabel = "Jellystat import",
                            sourceParam = "jellystat",
                            jobId = failure.jobId,
                            failure = failure,
                            cancelled = cancelled,
                        )
                    },
                    onRemoved = { id ->
                        uploadStore.releaseActiveJob(uploadId, id)
                    },
                    execute = execute,
                ),
            ).map { it.toResponse(meta) }
    }

    private fun BackgroundJobSnapshot<JellystatImportProgress, JellystatImportReport>.toResponse(
        meta: JellystatJobMetadata,
    ): JellystatImportJobResponse =
        JellystatImportJobResponse(
            jobId = jobId,
            uploadId = meta.uploadId,
            dryRun = meta.dryRun,
            status = status.toJellystatStatus(),
            progress = progress,
            report = report,
            error = error,
            startedAtMs = startedAtMs,
            finishedAtMs = finishedAtMs,
        )

    companion object {
        const val MAX_CHUNK_BYTES: Long = JELLYSTAT_MAX_CHUNK_BYTES
        const val MAX_ACTIVE_STAGED_UPLOADS: Int = 2
        const val UPLOAD_IDLE_TTL_MS: Long = 30L * 60L * 1000L
        const val COMPLETED_JOB_TTL_MS: Long = 30L * 60L * 1000L
        const val MAX_JOB_SNAPSHOTS: Int = 32
    }
}

private fun BackgroundJobStatus.toJellystatStatus(): JellystatImportJobStatus =
    when (this) {
        BackgroundJobStatus.QUEUED, BackgroundJobStatus.RUNNING -> JellystatImportJobStatus.RUNNING
        BackgroundJobStatus.COMPLETED -> JellystatImportJobStatus.COMPLETED
        BackgroundJobStatus.FAILED, BackgroundJobStatus.CANCELLED -> JellystatImportJobStatus.FAILED
    }
