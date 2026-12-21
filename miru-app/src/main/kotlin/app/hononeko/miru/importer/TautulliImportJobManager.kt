package app.hononeko.miru.importer

import app.hononeko.miru.config.TautulliImportConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.ProblemDetails
import app.hononeko.miru.http.formatBinarySize
import app.hononeko.miru.http.tautulliUploadTooLarge
import app.hononeko.miru.http.toProblemDetails
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.core.ImportOperationCoordinator
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import kotlin.time.Duration.Companion.seconds

private const val STREAM_BUFFER_SIZE = 16 * 1024
private const val STAGED_FILE_PREFIX = "miru-tautulli-staged-"
private val SHUTDOWN_JOIN_TIMEOUT = 3.seconds
private val DELETE_JOIN_TIMEOUT = 2.seconds

/**
 * Coordinates staged chunked (optionally gzip-compressed) Tautulli SQLite uploads and executes
 * background import jobs with cooperative cancellation, progress tracking, and temp-file cleanup.
 */
@Suppress("TooManyFunctions")
class TautulliImportJobManager(
    private val tautulliImporterService: TautulliImporterService,
    private val stagingDir: Path,
    private val maxUncompressedBytes: Long = TautulliImportConfig.DEFAULT_MAX_UPLOAD_BYTES,
    private val watchedThresholdPercent: Int = DEFAULT_TAUTULLI_WATCHED_THRESHOLD_PERCENT,
    private val maxChunkBytes: Long = MAX_CHUNK_BYTES,
    private val maxActiveStagedUploads: Int = MAX_ACTIVE_STAGED_UPLOADS,
    private val uploadIdleTtlMs: Long = UPLOAD_IDLE_TTL_MS,
    private val completedJobTtlMs: Long = COMPLETED_JOB_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    scope: CoroutineScope? = null,
    private val webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    private val importCoordinator: ImportOperationCoordinator = ImportOperationCoordinator(),
) : ImportJobLifecycle, TautulliImportJobPort {
    override val shutdownTaskName: String = "tautulli-import-jobs"
    private val logger = LoggerFactory.getLogger(TautulliImportJobManager::class.java)
    private val stateLock = Any()
    private val parentScope: CoroutineScope? = scope
    private var activeScope: CoroutineScope = createActiveScope()
    private val uploads = ConcurrentHashMap<String, StagedUploadEntry>()
    private val jobs = ConcurrentHashMap<String, ImportJobEntry>()

    @Volatile
    private var stopped = false

    private fun createActiveScope(): CoroutineScope {
        val parent = parentScope
        return if (parent != null) {
            CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
        } else {
            CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("tautulli-import-jobs"))
        }
    }

    private enum class UploadEncoding(
        val wireValue: String,
    ) {
        IDENTITY("identity"),
        GZIP("gzip"),
        ;

        companion object {
            fun parse(raw: String): UploadEncoding? =
                when (raw.trim().lowercase()) {
                    "identity" -> IDENTITY
                    "gzip" -> GZIP
                    else -> null
                }
        }
    }

    private class StagedUploadEntry(
        val uploadId: String,
        val encoding: UploadEncoding,
        @Volatile var gzFile: Path?,
        @Volatile var dbFile: Path?,
        @Volatile var expiresAtMs: Long,
    ) {
        val mutex = Mutex()

        @Volatile
        var expectedChunkIndex: Int = 0

        @Volatile
        var receivedBytes: Long = 0L

        @Volatile
        var uncompressedBytes: Long = 0L

        @Volatile
        var ready: Boolean = false

        @Volatile
        var activeJobId: String? = null

        @Volatile
        var deleted: Boolean = false
    }

    private class ImportJobEntry(
        val jobId: String,
        val uploadId: String?,
        val dryRun: Boolean,
        val requestedServerId: String?,
        val startedAtMs: Long,
        val lease: ImportOperationCoordinator.Lease? = null,
        initialPhase: TautulliImportPhase = TautulliImportPhase.OPENING,
    ) {
        @Volatile
        var status: TautulliImportJobStatus = TautulliImportJobStatus.RUNNING

        @Volatile
        var progress: TautulliImportProgress = TautulliImportProgress(phase = initialPhase)

        @Volatile
        var report: TautulliImportReport? = null

        @Volatile
        var error: ProblemDetails? = null

        @Volatile
        var finishedAtMs: Long? = null

        @Volatile
        var coroutineJob: Job? = null

        fun snapshot(): TautulliImportJobResponse =
            TautulliImportJobResponse(
                jobId = jobId,
                uploadId = uploadId,
                dryRun = dryRun,
                status = status,
                progress = progress,
                report = report,
                error = error,
                startedAtMs = startedAtMs,
                finishedAtMs = finishedAtMs,
            )
    }

    /** Creates a new staged upload session in [stagingDir] after purging expired sessions. */
    override suspend fun createUpload(
        fileName: String,
        contentEncoding: String,
        totalSizeBytes: Long?,
    ): Either<MiruError, CreateTautulliUploadResponse> =
        either {
            ensure(!stopped) {
                MiruError.Conflict("Tautulli import manager is shutting down")
            }
            ensure(fileName.trim().isNotEmpty()) {
                MiruError.ValidationError(
                    message = "fileName must not be blank",
                    fieldErrors = mapOf("fileName" to "must not be blank"),
                )
            }
            val parsedEncoding =
                UploadEncoding.parse(contentEncoding)
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Unsupported contentEncoding '$contentEncoding'; expected 'identity' or 'gzip'",
                            fieldErrors = mapOf("contentEncoding" to "must be 'identity' or 'gzip'"),
                        ),
                    )
            if (totalSizeBytes != null) {
                ensure(totalSizeBytes > 0L) {
                    MiruError.ValidationError(
                        message = "totalSizeBytes must be greater than 0",
                        fieldErrors = mapOf("totalSizeBytes" to "must be > 0"),
                    )
                }
                ensure(totalSizeBytes <= maxUncompressedBytes) {
                    tautulliUploadTooLarge(maxUncompressedBytes, receivedBytes = totalSizeBytes)
                }
            }

            purgeExpiredEntries()

            val uploadId = idGenerator()
            val nowMs = clock()
            val expiresAtMs = nowMs + uploadIdleTtlMs

            val tempFile =
                withContext(Dispatchers.IO) {
                    Files.createDirectories(stagingDir)
                    val suffix = if (parsedEncoding == UploadEncoding.GZIP) ".db.gz" else ".db"
                    Files.createTempFile(stagingDir, "miru-tautulli-staged-$uploadId-", suffix)
                }

            val entry =
                StagedUploadEntry(
                    uploadId = uploadId,
                    encoding = parsedEncoding,
                    gzFile = if (parsedEncoding == UploadEncoding.GZIP) tempFile else null,
                    dbFile = if (parsedEncoding == UploadEncoding.IDENTITY) tempFile else null,
                    expiresAtMs = expiresAtMs,
                )

            val registered =
                synchronized(stateLock) {
                    if (stopped || uploads.size >= maxActiveStagedUploads) {
                        false
                    } else {
                        uploads[uploadId] = entry
                        true
                    }
                }
            if (!registered) {
                deleteFileQuietly(tempFile)
                if (stopped) {
                    raise(MiruError.Conflict("Tautulli import manager is shutting down"))
                }
                raise(
                    MiruError.Conflict(
                        "Maximum of $maxActiveStagedUploads active Tautulli staged uploads reached; " +
                            "complete or cancel an existing upload first.",
                    ),
                )
            }

            CreateTautulliUploadResponse(
                uploadId = uploadId,
                maxChunkBytes = maxChunkBytes,
                maxUncompressedBytes = maxUncompressedBytes,
                expiresAtMs = expiresAtMs,
            )
        }

    /** Appends an ordered binary chunk to the staged upload [uploadId]. */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    override suspend fun appendChunk(
        uploadId: String,
        chunkIndex: Int,
        channel: ByteReadChannel,
        declaredLength: Long?,
    ): Either<MiruError, TautulliUploadChunkResponse> =
        either {
            ensure(chunkIndex >= 0) {
                MiruError.ValidationError(
                    message = "Chunk index must be >= 0",
                    fieldErrors = mapOf("index" to "must be >= 0"),
                )
            }

            purgeExpiredEntries()
            val entry =
                uploads[uploadId]
                    ?: raise(MiruError.NotFound("TautulliUpload", uploadId))

            entry.mutex.withLock {
                ensure(!entry.deleted && uploads[uploadId] === entry) {
                    MiruError.NotFound("TautulliUpload", uploadId)
                }
                ensure(!entry.ready) {
                    MiruError.Conflict("Upload '$uploadId' has already been finalized")
                }
                ensure(chunkIndex == entry.expectedChunkIndex) {
                    MiruError.ValidationError(
                        message = "Expected chunk index ${entry.expectedChunkIndex}, got $chunkIndex",
                        fieldErrors = mapOf("index" to "expected ${entry.expectedChunkIndex}"),
                    )
                }
                if (declaredLength != null) {
                    ensure(declaredLength > 0L) {
                        MiruError.ValidationError(
                            message = "Chunk body must not be empty",
                            fieldErrors = mapOf("chunk" to "must not be empty"),
                        )
                    }
                    ensure(declaredLength <= maxChunkBytes) {
                        chunkTooLargeError()
                    }
                    if (entry.receivedBytes + declaredLength > maxUncompressedBytes) {
                        val total = entry.receivedBytes + declaredLength
                        removeAndDeleteEntry(entry)
                        raise(tautulliUploadTooLarge(maxUncompressedBytes, receivedBytes = total))
                    }
                }

                val targetPath =
                    entry.gzFile ?: entry.dbFile
                        ?: raise(MiruError.NotFound("TautulliUpload", uploadId))

                val previousBytes = entry.receivedBytes
                when (val outcome = streamChunkToFile(entry, targetPath, previousBytes, channel)) {
                    is ChunkWriteOutcome.Success -> {
                        entry.receivedBytes = previousBytes + outcome.bytesWritten
                        entry.expectedChunkIndex += 1
                        entry.expiresAtMs = clock() + uploadIdleTtlMs
                        TautulliUploadChunkResponse(
                            uploadId = uploadId,
                            chunkIndex = chunkIndex,
                            receivedBytes = entry.receivedBytes,
                        )
                    }

                    is ChunkWriteOutcome.Error -> {
                        if (outcome.deleteUpload) {
                            removeAndDeleteEntry(entry)
                        }
                        raise(outcome.error)
                    }
                }
            }
        }

    /** Finalizes a staged upload: gunzips if gzip-encoded (enforcing zip-bomb limit) and checks SQLite header. */
    @Suppress("LongMethod")
    override suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizeTautulliUploadResponse> =
        either {
            purgeExpiredEntries()
            val entry =
                uploads[uploadId]
                    ?: raise(MiruError.NotFound("TautulliUpload", uploadId))

            entry.mutex.withLock {
                ensure(!entry.deleted && uploads[uploadId] === entry) {
                    MiruError.NotFound("TautulliUpload", uploadId)
                }
                ensure(!entry.ready) {
                    MiruError.Conflict("Upload '$uploadId' has already been finalized")
                }
                ensure(entry.receivedBytes > 0L) {
                    MiruError.ValidationError(
                        message = "No upload chunks have been received for upload '$uploadId'",
                        fieldErrors = mapOf("uploadId" to "must have at least one uploaded chunk"),
                    )
                }

                if (entry.encoding == UploadEncoding.GZIP) {
                    val gzPath =
                        entry.gzFile
                            ?: raise(MiruError.NotFound("TautulliUpload", uploadId))
                    val decompressedPath =
                        withContext(Dispatchers.IO) {
                            Files.createTempFile(stagingDir, "miru-tautulli-staged-$uploadId-", ".db")
                        }
                    val decompressResult = decompressGzipUpload(entry, gzPath, decompressedPath)
                    if (decompressResult is Either.Left) {
                        deleteFileQuietly(decompressedPath)
                        removeAndDeleteEntry(entry)
                        raise(decompressResult.value)
                    }
                    entry.dbFile = decompressedPath
                    entry.gzFile = null
                    deleteFileQuietly(gzPath)
                }

                val dbPath =
                    entry.dbFile
                        ?: raise(MiruError.NotFound("TautulliUpload", uploadId))

                val headerResult = withContext(Dispatchers.IO) { TautulliSqliteReader.validateSqliteHeader(dbPath) }
                if (headerResult is Either.Left) {
                    removeAndDeleteEntry(entry)
                    raise(headerResult.value)
                }

                val dbSize = withContext(Dispatchers.IO) { Files.size(dbPath) }
                if (dbSize > maxUncompressedBytes) {
                    removeAndDeleteEntry(entry)
                    raise(tautulliUploadTooLarge(maxUncompressedBytes, receivedBytes = dbSize))
                }

                entry.ready = true
                entry.uncompressedBytes = dbSize
                entry.expiresAtMs = clock() + uploadIdleTtlMs

                FinalizeTautulliUploadResponse(
                    uploadId = uploadId,
                    ready = true,
                    uncompressedBytes = dbSize,
                )
            }
        }

    /** Cancels any active job for [uploadId], deletes staged temp files, and removes the upload. */
    override suspend fun deleteUpload(uploadId: String): Either<MiruError, Unit> =
        either {
            val entry =
                uploads[uploadId]
                    ?: raise(MiruError.NotFound("TautulliUpload", uploadId))

            entry.deleted = true
            val runningJob = entry.activeJobId?.let { jobs[it] }
            val coroutineJob = runningJob?.coroutineJob
            var stillActive = false
            if (coroutineJob != null) {
                if (coroutineJob.isActive) {
                    coroutineJob.cancel()
                    withTimeoutOrNull(DELETE_JOIN_TIMEOUT) {
                        coroutineJob.join()
                    }
                }
                stillActive = !coroutineJob.isCompleted
            }

            if (stillActive && coroutineJob != null) {
                val gzFile = entry.gzFile
                val dbFile = entry.dbFile
                entry.mutex.withLock {
                    entry.deleted = true
                    entry.activeJobId = null
                    entry.gzFile = null
                    entry.dbFile = null
                    uploads.remove(entry.uploadId, entry)
                }
                coroutineJob.invokeOnCompletion {
                    deleteFileQuietly(gzFile)
                    deleteFileQuietly(dbFile)
                }
            } else {
                runningJob?.lease?.release()
                entry.mutex.withLock {
                    removeAndDeleteEntry(entry)
                }
            }
        }

    /** Starts an asynchronous background import job against a finalized staged upload. */
    override suspend fun startJob(
        uploadId: String,
        dryRun: Boolean,
        serverId: String?,
        upgradeSparsePlays: Boolean,
        deduplicateExistingPlays: Boolean,
    ): Either<MiruError, TautulliImportJobResponse> =
        either {
            ensure(!stopped) {
                MiruError.Conflict("Tautulli import manager is shutting down")
            }
            purgeExpiredEntries()
            val entry =
                uploads[uploadId]
                    ?: raise(MiruError.NotFound("TautulliUpload", uploadId))

            entry.mutex.withLock {
                ensure(!entry.deleted && uploads[uploadId] === entry) {
                    MiruError.NotFound("TautulliUpload", uploadId)
                }
                ensure(entry.ready) {
                    MiruError.Conflict("Upload '$uploadId' must be finalized before starting an import")
                }
                ensure(entry.activeJobId == null) {
                    MiruError.Conflict("An import job is already running for upload '$uploadId'")
                }
                val stagedDbPath =
                    entry.dbFile
                        ?: raise(MiruError.NotFound("TautulliUpload", uploadId))

                val nowMs = clock()
                val jobId = idGenerator()
                val lease =
                    if (!dryRun) {
                        importCoordinator.tryAcquire("Tautulli import", "tautulli:$jobId").bind()
                    } else {
                        null
                    }
                val jobEntry =
                    ImportJobEntry(
                        jobId = jobId,
                        uploadId = uploadId,
                        dryRun = dryRun,
                        requestedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() },
                        startedAtMs = nowMs,
                        lease = lease,
                    )

                val lazyJob =
                    synchronized(stateLock) {
                        if (stopped || !activeScope.isActive) {
                            lease?.release()
                            raise(MiruError.Conflict("Tautulli import manager is shutting down"))
                        }
                        val created =
                            activeScope.launch(start = CoroutineStart.LAZY) {
                                try {
                                    executeImportJob(
                                        jobEntry = jobEntry,
                                        upload = entry,
                                        stagedDbPath = stagedDbPath,
                                        dryRun = dryRun,
                                        serverId = serverId,
                                        upgradeSparsePlays = upgradeSparsePlays,
                                        deduplicateExistingPlays = deduplicateExistingPlays,
                                    )
                                } finally {
                                    lease?.release()
                                }
                            }
                        created.invokeOnCompletion { lease?.release() }
                        jobs[jobId] = jobEntry
                        entry.activeJobId = jobId
                        entry.expiresAtMs = nowMs + uploadIdleTtlMs
                        jobEntry.coroutineJob = created
                        created
                    }

                val initialSnapshot = jobEntry.snapshot()
                lazyJob.start()
                initialSnapshot
            }
        }

    /** Starts an asynchronous background import job directly against a live Tautulli HTTP API v2 instance. */
    override suspend fun startApiJob(request: StartTautulliApiImportRequest): Either<MiruError, TautulliImportJobResponse> =
        either {
            ensure(!stopped) {
                MiruError.Conflict("Tautulli import manager is shutting down")
            }
            val normalizedBaseUrl = TautulliApiClient.validateBaseUrlSyntax(request.baseUrl).bind()
            val validatedApiKey = TautulliApiClient.validateApiKey(request.apiKey).bind()
            purgeExpiredEntries()

            val nowMs = clock()
            val jobId = idGenerator()
            val requestedServerId = request.serverId?.trim()?.takeIf { it.isNotEmpty() }

            val (jobEntry, lazyJob) =
                synchronized(stateLock) {
                    if (stopped || !activeScope.isActive) {
                        raise(MiruError.Conflict("Tautulli import manager is shutting down"))
                    }
                    val activeApiJob = jobs.values.any { it.uploadId == null && it.status == TautulliImportJobStatus.RUNNING }
                    if (activeApiJob) {
                        raise(
                            MiruError.Conflict(
                                "A live Tautulli API import job is already running; wait for it to finish or cancel it first.",
                            ),
                        )
                    }
                    val lease =
                        if (!request.dryRun) {
                            importCoordinator.tryAcquire("Tautulli API import", "tautulli-api:$jobId").bind()
                        } else {
                            null
                        }
                    val entry =
                        ImportJobEntry(
                            jobId = jobId,
                            uploadId = null,
                            dryRun = request.dryRun,
                            requestedServerId = requestedServerId,
                            startedAtMs = nowMs,
                            lease = lease,
                            initialPhase = TautulliImportPhase.CONNECTING,
                        )
                    val created =
                        activeScope.launch(start = CoroutineStart.LAZY) {
                            try {
                                executeApiImportJob(
                                    jobEntry = entry,
                                    baseUrl = normalizedBaseUrl,
                                    apiKey = validatedApiKey,
                                    request = request,
                                )
                            } finally {
                                lease?.release()
                            }
                        }
                    created.invokeOnCompletion { lease?.release() }
                    jobs[jobId] = entry
                    entry.coroutineJob = created
                    entry to created
                }

            val initialSnapshot = jobEntry.snapshot()
            lazyJob.start()
            initialSnapshot
        }

    /** Returns the current status snapshot for [jobId]. */
    override fun getJob(jobId: String): Either<MiruError, TautulliImportJobResponse> {
        purgeExpiredEntries()
        val entry = jobs[jobId] ?: return Either.Left(MiruError.NotFound("TautulliImportJob", jobId))
        return Either.Right(entry.snapshot())
    }

    /** Cancels a running Tautulli import job (upload or live API) and removes its snapshot. */
    override suspend fun cancelOrDeleteJob(jobId: String): Either<MiruError, Unit> =
        either {
            val entry =
                jobs[jobId]
                    ?: raise(MiruError.NotFound("TautulliImportJob", jobId))

            val coroutineJob = entry.coroutineJob
            if (coroutineJob != null && coroutineJob.isActive) {
                coroutineJob.cancel()
                withTimeoutOrNull(DELETE_JOIN_TIMEOUT) {
                    coroutineJob.join()
                }
            }
            fun finishCleanup() {
                entry.lease?.release()
                synchronized(stateLock) {
                    entry.uploadId?.let { stagedId ->
                        val upload = uploads[stagedId]
                        if (upload != null && upload.activeJobId == jobId) {
                            upload.activeJobId = null
                            if (!upload.deleted) {
                                upload.expiresAtMs = clock() + uploadIdleTtlMs
                            }
                        }
                    }
                    jobs.remove(jobId, entry)
                }
            }
            if (coroutineJob == null || coroutineJob.isCompleted) {
                finishCleanup()
            } else {
                coroutineJob.invokeOnCompletion { finishCleanup() }
            }
        }

    /** Re-enables staged uploads, sweeps crash-orphaned staging files, and ensures an active scope. */
    override fun start() {
        synchronized(stateLock) {
            stopped = false
            if (!activeScope.isActive) {
                activeScope = createActiveScope()
            }
        }
        sweepOrphanedStagedFiles()
    }

    /** Deletes any `miru-tautulli-staged-*` files in [stagingDir] not owned by an active staged upload. */
    internal fun sweepOrphanedStagedFiles(): Int {
        if (!Files.isDirectory(stagingDir)) return 0
        val activePaths =
            synchronized(stateLock) {
                uploads.values
                    .flatMap { entry -> listOfNotNull(entry.gzFile, entry.dbFile) }
                    .map { it.toAbsolutePath().normalize() }
                    .toSet()
            }
        var deletedCount = 0
        runCatching {
            Files.list(stagingDir).use { stream ->
                val candidates = stream.toList()
                for (candidate in candidates) {
                    val fileName = candidate.fileName?.toString() ?: continue
                    if (!fileName.startsWith(STAGED_FILE_PREFIX)) continue
                    if (!Files.isRegularFile(candidate)) continue
                    if (candidate.toAbsolutePath().normalize() in activePaths) continue
                    if (runCatching { Files.deleteIfExists(candidate) }.getOrDefault(false)) {
                        deletedCount++
                    }
                }
            }
        }.onFailure { ex ->
            logger.warn("Failed to sweep orphaned Tautulli staging files in '{}': {}", stagingDir, ex.message)
        }
        if (deletedCount > 0) {
            logger.info("Swept {} orphaned Tautulli staged file(s) from '{}'", deletedCount, stagingDir)
        }
        return deletedCount
    }

    /** Cancels all running import jobs, shuts down the active child scope, and deletes all staged files. */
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
        val uploadsToDelete =
            synchronized(stateLock) {
                if (!stopped) {
                    emptyList()
                } else {
                    val snapshot = uploads.values.toList()
                    val activeUploadJobs =
                        jobs.values
                            .filter { it.uploadId != null && it.coroutineJob?.isCompleted == false }
                            .associateBy { it.uploadId }
                    snapshot.forEach { it.deleted = true }
                    jobs.values.forEach { entry ->
                        val job = entry.coroutineJob
                        if (job == null || job.isCompleted) {
                            entry.lease?.release()
                        }
                    }
                    uploads.clear()
                    jobs.clear()
                    val immediate = ArrayList<StagedUploadEntry>(snapshot.size)
                    for (entry in snapshot) {
                        val runningJob = activeUploadJobs[entry.uploadId]?.coroutineJob
                        if (runningJob != null && !runningJob.isCompleted) {
                            val gzFile = entry.gzFile
                            val dbFile = entry.dbFile
                            runningJob.invokeOnCompletion {
                                deleteFileQuietly(gzFile)
                                deleteFileQuietly(dbFile)
                            }
                        } else {
                            immediate += entry
                        }
                    }
                    immediate
                }
            }
        uploadsToDelete.forEach { entry ->
            deleteFileQuietly(entry.gzFile)
            deleteFileQuietly(entry.dbFile)
        }
    }

    @Suppress("LongParameterList")
    private suspend fun executeImportJob(
        jobEntry: ImportJobEntry,
        upload: StagedUploadEntry,
        stagedDbPath: Path,
        dryRun: Boolean,
        serverId: String?,
        upgradeSparsePlays: Boolean,
        deduplicateExistingPlays: Boolean,
    ) {
        val result: Either<MiruError, TautulliImportReport> =
            try {
                tautulliImporterService.import(
                    file = stagedDbPath,
                    options =
                        TautulliImportOptions(
                            dryRun = dryRun,
                            serverId = serverId?.trim()?.takeIf { it.isNotEmpty() },
                            watchedThresholdPercent = watchedThresholdPercent,
                            upgradeSparsePlays = upgradeSparsePlays,
                            deduplicateExistingPlays = deduplicateExistingPlays,
                        ),
                    onProgress = { progress ->
                        jobEntry.progress = progress
                    },
                )
            } catch (ex: CancellationException) {
                withContext(NonCancellable) {
                    markJobFailed(
                        jobEntry = jobEntry,
                        upload = upload,
                        problem = MiruError.Conflict("Tautulli import job was cancelled").toProblemDetails(),
                        emitWebhook = false,
                    )
                }
                throw ex
            } catch (ex: Throwable) {
                logger.error("Unexpected failure during async Tautulli import job '{}'", jobEntry.jobId, ex)
                markJobFailed(
                    jobEntry = jobEntry,
                    upload = upload,
                    problem =
                        MiruError
                            .InternalError(
                                message = ex.message ?: "Unexpected Tautulli import failure",
                                cause = ex,
                            ).toProblemDetails(),
                )
                return
            }

        result.fold(
            ifLeft = { error ->
                if (error is MiruError.PersistenceError || error is MiruError.InternalError) {
                    val cause = (error as? MiruError.InternalError)?.cause ?: (error as? MiruError.PersistenceError)?.cause
                    logger.error("Tautulli import job '{}' failed: {}", jobEntry.jobId, error.message, cause)
                }
                markJobFailed(
                    jobEntry = jobEntry,
                    upload = upload,
                    problem = error.toProblemDetails(),
                )
            },
            ifRight = { report ->
                withContext(NonCancellable) {
                    if (!dryRun) {
                        upload.mutex.withLock {
                            removeAndDeleteEntry(upload)
                        }
                    } else {
                        synchronized(stateLock) {
                            upload.activeJobId = null
                            upload.expiresAtMs = clock() + uploadIdleTtlMs
                        }
                    }
                    val finishedAtMs = clock()
                    webhookEmitter.emit(
                        WebhookEvent.ImportCompleted(
                            serverId = report.serverId.takeIf { it.isNotBlank() },
                            jobId = jobEntry.jobId,
                            dryRun = report.dryRun,
                            usersUpserted = report.usersUpserted,
                            historyImported = report.historyImported,
                            historySkippedDuplicate = report.historySkippedDuplicate,
                            malformedRows = report.malformedRows,
                            durationMs = (finishedAtMs - jobEntry.startedAtMs).coerceAtLeast(0L),
                            timestampMs = finishedAtMs,
                        ),
                    )
                    jobEntry.progress =
                        TautulliImportProgress(
                            phase = TautulliImportPhase.DONE,
                            rowsRead = report.historyRowsRead,
                            historyImported = report.historyImported,
                            historyUpgraded = report.historyUpgraded,
                            historySkippedDuplicate = report.historySkippedDuplicate,
                            historySkippedSemanticDuplicate = report.historySkippedSemanticDuplicate,
                            malformedRows = report.malformedRows,
                        )
                    jobEntry.report = report
                    jobEntry.finishedAtMs = finishedAtMs
                    jobEntry.lease?.release()
                    jobEntry.status = TautulliImportJobStatus.COMPLETED
                    evictExcessFinishedJobs()
                }
            },
        )
    }

    private suspend fun executeApiImportJob(
        jobEntry: ImportJobEntry,
        baseUrl: String,
        apiKey: String,
        request: StartTautulliApiImportRequest,
    ) {
        val result: Either<MiruError, TautulliImportReport> =
            try {
                tautulliImporterService.importFromApi(
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                    options =
                        TautulliImportOptions(
                            dryRun = request.dryRun,
                            serverId = request.serverId?.trim()?.takeIf { it.isNotEmpty() },
                            watchedThresholdPercent = watchedThresholdPercent,
                            upgradeSparsePlays = request.upgradeSparsePlays,
                            deduplicateExistingPlays = request.deduplicateExistingPlays,
                        ),
                    onProgress = { progress ->
                        jobEntry.progress = progress
                    },
                )
            } catch (ex: CancellationException) {
                withContext(NonCancellable) {
                    markJobFailed(
                        jobEntry = jobEntry,
                        upload = null,
                        problem = MiruError.Conflict("Tautulli import job was cancelled").toProblemDetails(),
                        emitWebhook = false,
                    )
                }
                throw ex
            } catch (ex: Throwable) {
                val sanitizedMessage =
                    TautulliApiClient.sanitizeApiKeyInText(
                        raw = ex.message ?: "Unexpected Tautulli API import failure",
                        apiKey = apiKey,
                    )
                logger.error(
                    "Unexpected failure during async Tautulli API import job '{}' ({}: {})",
                    jobEntry.jobId,
                    ex::class.simpleName,
                    sanitizedMessage,
                )
                markJobFailed(
                    jobEntry = jobEntry,
                    upload = null,
                    problem =
                        MiruError
                            .InternalError(
                                message = sanitizedMessage,
                            ).toProblemDetails(),
                )
                return
            }

        result.fold(
            ifLeft = { error ->
                if (error is MiruError.PersistenceError || error is MiruError.InternalError) {
                    val cause = (error as? MiruError.InternalError)?.cause ?: (error as? MiruError.PersistenceError)?.cause
                    logger.error("Tautulli API import job '{}' failed: {}", jobEntry.jobId, error.message, cause)
                }
                markJobFailed(
                    jobEntry = jobEntry,
                    upload = null,
                    problem = error.toProblemDetails(),
                )
            },
            ifRight = { report ->
                withContext(NonCancellable) {
                    val finishedAtMs = clock()
                    webhookEmitter.emit(
                        WebhookEvent.ImportCompleted(
                            serverId = report.serverId.takeIf { it.isNotBlank() },
                            jobId = jobEntry.jobId,
                            dryRun = report.dryRun,
                            usersUpserted = report.usersUpserted,
                            historyImported = report.historyImported,
                            historySkippedDuplicate = report.historySkippedDuplicate,
                            malformedRows = report.malformedRows,
                            durationMs = (finishedAtMs - jobEntry.startedAtMs).coerceAtLeast(0L),
                            timestampMs = finishedAtMs,
                        ),
                    )
                    jobEntry.progress =
                        TautulliImportProgress(
                            phase = TautulliImportPhase.DONE,
                            rowsRead = report.historyRowsRead,
                            totalRows = report.historyRowsRead,
                            historyImported = report.historyImported,
                            historyUpgraded = report.historyUpgraded,
                            historySkippedDuplicate = report.historySkippedDuplicate,
                            historySkippedSemanticDuplicate = report.historySkippedSemanticDuplicate,
                            malformedRows = report.malformedRows,
                        )
                    jobEntry.report = report
                    jobEntry.finishedAtMs = finishedAtMs
                    jobEntry.lease?.release()
                    jobEntry.status = TautulliImportJobStatus.COMPLETED
                    evictExcessFinishedJobs()
                }
            },
        )
    }

    private fun markJobFailed(
        jobEntry: ImportJobEntry,
        upload: StagedUploadEntry?,
        problem: ProblemDetails,
        emitWebhook: Boolean = true,
    ) {
        val finishedAtMs = clock()
        if (emitWebhook) {
            webhookEmitter.emit(
                WebhookEvent.ImportFailed(
                    serverId = jobEntry.requestedServerId,
                    jobId = jobEntry.jobId,
                    dryRun = jobEntry.dryRun,
                    reason = problem.detail,
                    durationMs = (finishedAtMs - jobEntry.startedAtMs).coerceAtLeast(0L),
                    timestampMs = finishedAtMs,
                ),
            )
        }
        synchronized(stateLock) {
            if (upload != null && upload.activeJobId == jobEntry.jobId) {
                upload.activeJobId = null
                if (!upload.deleted) {
                    upload.expiresAtMs = finishedAtMs + uploadIdleTtlMs
                }
            }
            jobEntry.error = problem
            jobEntry.finishedAtMs = finishedAtMs
            jobEntry.lease?.release()
            jobEntry.status = TautulliImportJobStatus.FAILED
        }
        evictExcessFinishedJobs()
    }

    private sealed interface ChunkWriteOutcome {
        data class Success(
            val bytesWritten: Long,
        ) : ChunkWriteOutcome

        data class Error(
            val error: MiruError,
            val deleteUpload: Boolean = false,
        ) : ChunkWriteOutcome
    }

    private suspend fun streamChunkToFile(
        entry: StagedUploadEntry,
        targetPath: Path,
        previousBytes: Long,
        channel: ByteReadChannel,
    ): ChunkWriteOutcome =
        withContext(Dispatchers.IO) {
            var chunkBytes = 0L
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            try {
                FileChannel
                    .open(
                        targetPath,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,
                    ).use { fileChannel ->
                        fileChannel.position(previousBytes)
                        while (!channel.isClosedForRead) {
                            currentCoroutineContext().ensureActive()
                            if (entry.deleted) {
                                return@withContext ChunkWriteOutcome.Error(
                                    error = MiruError.NotFound("TautulliUpload", entry.uploadId),
                                    deleteUpload = true,
                                )
                            }
                            val read = channel.readAvailable(buffer, 0, buffer.size)
                            if (read < 0) break
                            if (read == 0) continue

                            chunkBytes += read
                            if (chunkBytes > maxChunkBytes) {
                                fileChannel.truncate(previousBytes)
                                return@withContext ChunkWriteOutcome.Error(
                                    error = chunkTooLargeError(),
                                    deleteUpload = false,
                                )
                            }
                            val cumulative = previousBytes + chunkBytes
                            if (cumulative > maxUncompressedBytes) {
                                return@withContext ChunkWriteOutcome.Error(
                                    error = tautulliUploadTooLarge(maxUncompressedBytes, receivedBytes = cumulative),
                                    deleteUpload = true,
                                )
                            }

                            val byteBuffer = ByteBuffer.wrap(buffer, 0, read)
                            while (byteBuffer.hasRemaining()) {
                                fileChannel.write(byteBuffer)
                            }
                        }
                    }
                if (chunkBytes == 0L) {
                    ChunkWriteOutcome.Error(
                        error =
                            MiruError.ValidationError(
                                message = "Chunk body must not be empty",
                                fieldErrors = mapOf("chunk" to "must not be empty"),
                            ),
                        deleteUpload = false,
                    )
                } else {
                    ChunkWriteOutcome.Success(chunkBytes)
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: IOException) {
                runCatching {
                    FileChannel.open(targetPath, StandardOpenOption.WRITE).use { it.truncate(previousBytes) }
                }
                ChunkWriteOutcome.Error(
                    error = MiruError.InternalError("Failed to write Tautulli upload chunk: ${ex.message ?: "I/O error"}", ex),
                    deleteUpload = false,
                )
            }
        }

    private suspend fun decompressGzipUpload(
        entry: StagedUploadEntry,
        gzPath: Path,
        decompressedPath: Path,
    ): Either<MiruError, Long> =
        withContext(Dispatchers.IO) {
            var totalUncompressed = 0L
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            try {
                Files.newInputStream(gzPath).buffered().use { rawInput ->
                    GZIPInputStream(rawInput, STREAM_BUFFER_SIZE).use { gzipInput ->
                        Files.newOutputStream(decompressedPath).use { output ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                if (entry.deleted) {
                                    return@withContext Either.Left(MiruError.NotFound("TautulliUpload", entry.uploadId))
                                }
                                val read = gzipInput.read(buffer)
                                if (read < 0) break
                                if (read == 0) continue

                                totalUncompressed += read
                                if (totalUncompressed > maxUncompressedBytes) {
                                    return@withContext Either.Left(
                                        tautulliUploadTooLarge(maxUncompressedBytes, receivedBytes = totalUncompressed),
                                    )
                                }
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                }
                if (totalUncompressed <= 0L) {
                    Either.Left(
                        MiruError.ValidationError(
                            message = "Uploaded Tautulli database is empty",
                            fieldErrors = mapOf("file" to "must not be empty"),
                        ),
                    )
                } else {
                    Either.Right(totalUncompressed)
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: IOException) {
                Either.Left(
                    MiruError.ValidationError(
                        message = "Invalid gzip-compressed Tautulli upload: ${ex.message ?: "corrupt gzip stream"}",
                        fieldErrors = mapOf("file" to "must be a valid gzip stream"),
                    ),
                )
            }
        }

    private fun chunkTooLargeError(): MiruError.PayloadTooLarge {
        val limit = formatBinarySize(maxChunkBytes)
        return MiruError.PayloadTooLarge(
            maxBytes = maxChunkBytes,
            field = "chunk",
            message = "Upload chunk exceeds the maximum chunk size of $limit",
        )
    }

    private fun removeAndDeleteEntry(entry: StagedUploadEntry) {
        entry.deleted = true
        entry.activeJobId = null
        deleteFileQuietly(entry.gzFile)
        deleteFileQuietly(entry.dbFile)
        entry.gzFile = null
        entry.dbFile = null
        uploads.remove(entry.uploadId, entry)
    }

    private fun deleteFileQuietly(path: Path?) {
        if (path == null) return
        runCatching { Files.deleteIfExists(path) }
            .onFailure { ex ->
                logger.warn("Failed to delete staged Tautulli temp file '{}': {}", path.fileName, ex.message)
            }
    }

    private fun purgeExpiredEntries() {
        val nowMs = clock()
        for (entry in uploads.values.toList()) {
            if (entry.activeJobId != null || nowMs < entry.expiresAtMs) continue
            if (entry.mutex.tryLock()) {
                try {
                    if (!entry.deleted && entry.activeJobId == null && clock() >= entry.expiresAtMs) {
                        removeAndDeleteEntry(entry)
                    }
                } finally {
                    entry.mutex.unlock()
                }
            }
        }

        for (job in jobs.values.toList()) {
            val finishedAt = job.finishedAtMs ?: continue
            if (nowMs - finishedAt >= completedJobTtlMs) {
                jobs.remove(job.jobId, job)
            }
        }
    }

    private fun evictExcessFinishedJobs() {
        val finishedJobs =
            jobs.values
                .filter { it.finishedAtMs != null }
                .sortedBy { it.finishedAtMs }
        val excess = finishedJobs.size - MAX_JOB_SNAPSHOTS
        if (excess > 0) {
            finishedJobs.take(excess).forEach { jobs.remove(it.jobId, it) }
        }
    }

    companion object {
        const val MAX_CHUNK_BYTES: Long = TAUTULLI_MAX_CHUNK_BYTES
        const val MAX_ACTIVE_STAGED_UPLOADS: Int = 2
        const val UPLOAD_IDLE_TTL_MS: Long = 30L * 60L * 1000L
        const val COMPLETED_JOB_TTL_MS: Long = 30L * 60L * 1000L
        const val MAX_JOB_SNAPSHOTS: Int = 32
    }
}
