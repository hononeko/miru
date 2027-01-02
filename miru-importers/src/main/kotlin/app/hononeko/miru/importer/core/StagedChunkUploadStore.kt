package app.hononeko.miru.importer.core

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.formatBinarySize
import app.hononeko.miru.importer.port.ImportChunkReader
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.Logger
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

private const val STREAM_BUFFER_SIZE = 16 * 1024

/** Descriptor customizing [StagedChunkUploadStore] for a specific file-based importer. */
data class StagedUploadSpec(
    val filePrefix: String,
    val plainSuffix: String,
    val gzipSuffix: String,
    val resourceName: String,
    val displayLabel: String,
    val emptyUploadMessage: String,
    val uploadTooLarge: (maxBytes: Long, receivedBytes: Long?) -> MiruError.PayloadTooLarge,
)

/** Created staged upload session metadata returned to callers. */
data class StagedUploadCreated(
    val uploadId: String,
    val maxChunkBytes: Long,
    val maxUncompressedBytes: Long,
    val expiresAtMs: Long,
)

/** Cumulative byte receipt returned after appending a sequential upload chunk. */
data class StagedUploadChunkResult(
    val uploadId: String,
    val chunkIndex: Int,
    val receivedBytes: Long,
)

/** Validated upload result returned after finalizing (and optionally decompressing) a staged file. */
data class StagedUploadFinalized<T>(
    val uploadId: String,
    val uncompressedBytes: Long,
    val metadata: T,
)

/**
 * Source-agnostic staged chunked upload store (identity or gzip-compressed): creation, ordered
 * chunk streaming, zip-bomb-safe decompression, caller-supplied validation, idle TTL purging,
 * crash-orphan sweeping, and safe temp-file teardown.
 */
@Suppress("LongParameterList")
class StagedChunkUploadStore(
    private val spec: StagedUploadSpec,
    private val stagingDir: Path,
    private val maxUncompressedBytes: Long,
    private val maxChunkBytes: Long,
    private val maxActiveStagedUploads: Int,
    private val uploadIdleTtlMs: Long,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val stateLock: Any = Any(),
    private val isStopped: () -> Boolean = { false },
    private val logger: Logger = LoggerFactory.getLogger(StagedChunkUploadStore::class.java),
) {
    private val uploads = ConcurrentHashMap<String, StagedUploadEntry>()

    private enum class UploadEncoding {
        IDENTITY,
        GZIP,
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
        @Volatile var plainFile: Path?,
        @Volatile var expiresAtMs: Long,
    ) {
        val mutex = Mutex()

        @Volatile
        var expectedChunkIndex: Int = 0

        @Volatile
        var receivedBytes: Long = 0L

        @Volatile
        var ready: Boolean = false

        @Volatile
        var activeJobId: String? = null

        @Volatile
        var deleted: Boolean = false
    }

    /** Creates a new staged upload session in [stagingDir] after purging expired sessions. */
    suspend fun createUpload(
        fileName: String,
        contentEncoding: String = "identity",
        totalSizeBytes: Long? = null,
    ): Either<MiruError, StagedUploadCreated> =
        either {
            ensure(!isStopped()) { MiruError.Conflict("${spec.displayLabel} import manager is shutting down") }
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
                    spec.uploadTooLarge(maxUncompressedBytes, totalSizeBytes)
                }
            }

            purgeExpiredUploads()

            // Fast-path cap check before touching the filesystem so rejected requests don't churn temp files.
            synchronized(stateLock) {
                ensure(!isStopped()) { MiruError.Conflict("${spec.displayLabel} import manager is shutting down") }
                ensure(uploads.size < maxActiveStagedUploads) { maxActiveUploadsError() }
            }

            val uploadId = idGenerator()
            val expiresAtMs = clock() + uploadIdleTtlMs

            var tempFile: Path? = null
            var registered = false
            try {
                val createdPath = createTempStagingFile(uploadId, parsedEncoding).bind()
                tempFile = createdPath

                val entry =
                    StagedUploadEntry(
                        uploadId = uploadId,
                        encoding = parsedEncoding,
                        gzFile = if (parsedEncoding == UploadEncoding.GZIP) createdPath else null,
                        plainFile = if (parsedEncoding == UploadEncoding.IDENTITY) createdPath else null,
                        expiresAtMs = expiresAtMs,
                    )

                registered =
                    synchronized(stateLock) {
                        if (isStopped() || uploads.size >= maxActiveStagedUploads) {
                            false
                        } else {
                            uploads[uploadId] = entry
                            true
                        }
                    }
                if (!registered) {
                    if (isStopped()) {
                        raise(MiruError.Conflict("${spec.displayLabel} import manager is shutting down"))
                    }
                    raise(maxActiveUploadsError())
                }
            } finally {
                if (!registered && tempFile != null) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        deleteFileQuietly(tempFile)
                    }
                }
            }

            StagedUploadCreated(
                uploadId = uploadId,
                maxChunkBytes = maxChunkBytes,
                maxUncompressedBytes = maxUncompressedBytes,
                expiresAtMs = expiresAtMs,
            )
        }

    /** Appends an ordered binary chunk to the staged upload [uploadId]. */
    suspend fun appendChunk(
        uploadId: String,
        chunkIndex: Int,
        reader: ImportChunkReader,
        declaredLength: Long?,
    ): Either<MiruError, StagedUploadChunkResult> =
        either {
            ensure(chunkIndex >= 0) {
                MiruError.ValidationError(
                    message = "Chunk index must be >= 0",
                    fieldErrors = mapOf("index" to "must be >= 0"),
                )
            }

            purgeExpiredUploads()
            val entry = uploads[uploadId] ?: raise(MiruError.NotFound(spec.resourceName, uploadId))

            entry.mutex.withLock {
                val targetPath = validateChunkAppendState(entry, uploadId, chunkIndex, declaredLength).bind()
                val previousBytes = entry.receivedBytes
                var committed = false
                var deleteOnRollback = false
                try {
                    val outcome = streamChunkToFile(entry, targetPath, previousBytes, reader)
                    if (outcome is ChunkWriteOutcome.Error && outcome.deleteUpload) {
                        deleteOnRollback = true
                    }
                    val result = applyChunkWriteOutcome(entry, uploadId, chunkIndex, previousBytes, outcome)
                    committed = true
                    result.bind()
                } finally {
                    if (!committed) {
                        withContext(NonCancellable + Dispatchers.IO) {
                            if (deleteOnRollback) {
                                removeAndDeleteEntry(entry)
                            } else {
                                truncateFileQuietly(targetPath, previousBytes)
                            }
                        }
                    }
                }
            }
        }

    private fun validateChunkAppendState(
        entry: StagedUploadEntry,
        uploadId: String,
        chunkIndex: Int,
        declaredLength: Long?,
    ): Either<MiruError, Path> =
        either {
            ensure(!entry.deleted && uploads[uploadId] === entry) { MiruError.NotFound(spec.resourceName, uploadId) }
            ensure(!entry.ready) { MiruError.Conflict("Upload '$uploadId' has already been finalized") }
            ensure(chunkIndex == entry.expectedChunkIndex) {
                MiruError.ValidationError(
                    message = "Expected chunk index ${entry.expectedChunkIndex}, got $chunkIndex",
                    fieldErrors = mapOf("index" to "expected ${entry.expectedChunkIndex}"),
                )
            }
            validateDeclaredLength(entry, declaredLength).bind()
            entry.gzFile ?: entry.plainFile
                ?: raise(MiruError.NotFound(spec.resourceName, uploadId))
        }

    private fun applyChunkWriteOutcome(
        entry: StagedUploadEntry,
        uploadId: String,
        chunkIndex: Int,
        previousBytes: Long,
        outcome: ChunkWriteOutcome,
    ): Either<MiruError, StagedUploadChunkResult> =
        either {
            when (outcome) {
                is ChunkWriteOutcome.Success -> {
                    ensure(!entry.deleted && uploads[uploadId] === entry) {
                        MiruError.NotFound(spec.resourceName, uploadId)
                    }
                    entry.receivedBytes = previousBytes + outcome.bytesWritten
                    entry.expectedChunkIndex += 1
                    entry.expiresAtMs = clock() + uploadIdleTtlMs
                    StagedUploadChunkResult(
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

    /** Finalizes a staged upload: gunzips if gzip-encoded (enforcing zip-bomb limit) and validates with [validate]. */
    suspend fun <T> finalizeUpload(
        uploadId: String,
        validate: suspend (stagedPath: Path) -> Either<MiruError, T>,
    ): Either<MiruError, StagedUploadFinalized<T>> =
        either {
            purgeExpiredUploads()
            val entry = uploads[uploadId] ?: raise(MiruError.NotFound(spec.resourceName, uploadId))

            entry.mutex.withLock {
                ensure(!entry.deleted && uploads[uploadId] === entry) { MiruError.NotFound(spec.resourceName, uploadId) }
                ensure(!entry.ready) { MiruError.Conflict("Upload '$uploadId' has already been finalized") }
                ensure(entry.receivedBytes > 0L) {
                    MiruError.ValidationError(
                        message = "No upload chunks have been received for upload '$uploadId'",
                        fieldErrors = mapOf("uploadId" to "must have at least one uploaded chunk"),
                    )
                }

                var decompressedPath: Path? = null
                var transferred = false
                try {
                    val candidatePath =
                        if (entry.encoding == UploadEncoding.GZIP) {
                            val gzPath = entry.gzFile ?: raise(MiruError.NotFound(spec.resourceName, uploadId))
                            val target = createTempStagingFile(entry.uploadId, UploadEncoding.IDENTITY).bind()
                            decompressedPath = target
                            val decompressResult = decompressGzipUpload(entry, gzPath, target)
                            if (decompressResult is Either.Left) {
                                removeAndDeleteEntry(entry)
                                raise(decompressResult.value)
                            }
                            target
                        } else {
                            entry.plainFile ?: raise(MiruError.NotFound(spec.resourceName, uploadId))
                        }

                    val validationResult = validate(candidatePath)
                    if (validationResult is Either.Left) {
                        removeAndDeleteEntry(entry)
                        raise(validationResult.value)
                    }
                    val metadata = (validationResult as Either.Right<T>).value

                    val fileSize =
                        readFileSize(candidatePath).fold(
                            ifLeft = { err ->
                                removeAndDeleteEntry(entry)
                                raise(err)
                            },
                            ifRight = { it },
                        )
                    if (fileSize > maxUncompressedBytes) {
                        removeAndDeleteEntry(entry)
                        raise(spec.uploadTooLarge(maxUncompressedBytes, fileSize))
                    }

                    ensure(!entry.deleted && uploads[uploadId] === entry) {
                        MiruError.NotFound(spec.resourceName, uploadId)
                    }

                    if (decompressedPath != null) {
                        val oldGz = entry.gzFile
                        entry.plainFile = decompressedPath
                        entry.gzFile = null
                        transferred = true
                        withContext(NonCancellable + Dispatchers.IO) {
                            deleteFileQuietly(oldGz)
                        }
                    }

                    entry.ready = true
                    entry.expiresAtMs = clock() + uploadIdleTtlMs

                    StagedUploadFinalized(
                        uploadId = uploadId,
                        uncompressedBytes = fileSize,
                        metadata = metadata,
                    )
                } finally {
                    if (!transferred && decompressedPath != null) {
                        withContext(NonCancellable + Dispatchers.IO) {
                            deleteFileQuietly(decompressedPath)
                        }
                    }
                }
            }
        }

    /**
     * Cancels any active job for [uploadId] via [cancelActiveJob], removes the staged upload, and
     * deletes temp files (deferring deletion until job completion if cancellation timed out).
     */
    suspend fun deleteUpload(
        uploadId: String,
        cancelActiveJob: suspend (jobId: String) -> Job? = { null },
    ): Either<MiruError, Unit> =
        either {
            val entry = uploads[uploadId] ?: raise(MiruError.NotFound(spec.resourceName, uploadId))
            withContext(NonCancellable) {
                val activeJobId =
                    entry.mutex.withLock {
                        entry.deleted = true
                        val jobId = entry.activeJobId
                        if (jobId == null) {
                            removeAndDeleteEntry(entry)
                        }
                        jobId
                    } ?: return@withContext

                val incompleteJob = cancelActiveJob(activeJobId)
                if (incompleteJob != null) {
                    val gzFile: Path?
                    val plainFile: Path?
                    entry.mutex.withLock {
                        entry.deleted = true
                        entry.activeJobId = null
                        gzFile = entry.gzFile
                        plainFile = entry.plainFile
                        entry.gzFile = null
                        entry.plainFile = null
                        uploads.remove(entry.uploadId, entry)
                    }
                    incompleteJob.invokeOnCompletion {
                        deleteFileQuietly(gzFile)
                        deleteFileQuietly(plainFile)
                    }
                } else {
                    entry.mutex.withLock {
                        removeAndDeleteEntry(entry)
                    }
                }
            }
        }

    /**
     * Locks [uploadId], verifies it is finalized and idle, and executes [block] with its staged
     * file path so a job or inspection can run atomically against the upload.
     */
    suspend fun <T> withReadyUpload(
        uploadId: String,
        block: suspend (stagedPath: Path) -> Either<MiruError, T>,
    ): Either<MiruError, T> =
        either {
            purgeExpiredUploads()
            val entry = uploads[uploadId] ?: raise(MiruError.NotFound(spec.resourceName, uploadId))
            entry.mutex.withLock {
                ensure(!entry.deleted && uploads[uploadId] === entry) { MiruError.NotFound(spec.resourceName, uploadId) }
                ensure(entry.ready) { MiruError.Conflict("Upload '$uploadId' must be finalized before continuing") }
                ensure(entry.activeJobId == null) { MiruError.Conflict("An import job is already running for upload '$uploadId'") }
                val stagedPath = entry.plainFile ?: raise(MiruError.NotFound(spec.resourceName, uploadId))
                block(stagedPath).bind()
            }
        }

    /** Records [jobId] as actively consuming [uploadId] (called under `stateLock` on job start). */
    fun bindActiveJob(
        uploadId: String,
        jobId: String,
        nowMs: Long = clock(),
    ) {
        val entry = uploads[uploadId] ?: return
        entry.activeJobId = jobId
        entry.expiresAtMs = nowMs + uploadIdleTtlMs
    }

    /** Completes a job using [uploadId]: deletes staged files on commit or unlocks for reuse on dry-run. */
    suspend fun completeUploadJob(
        uploadId: String,
        jobId: String,
        deleteAfterCommit: Boolean,
    ) {
        val entry = uploads[uploadId] ?: return
        if (deleteAfterCommit) {
            entry.mutex.withLock {
                removeAndDeleteEntry(entry)
            }
        } else {
            releaseActiveJob(uploadId, jobId)
        }
    }

    /** Unbinds [jobId] from [uploadId] (if still bound) and refreshes its idle expiration TTL. */
    fun releaseActiveJob(
        uploadId: String,
        jobId: String,
        nowMs: Long = clock(),
    ) {
        synchronized(stateLock) {
            val entry = uploads[uploadId] ?: return
            if (entry.activeJobId == jobId) {
                entry.activeJobId = null
                if (!entry.deleted) {
                    entry.expiresAtMs = nowMs + uploadIdleTtlMs
                }
            }
        }
    }

    /** Purges idle expired or deleted staged uploads and deletes their temporary files. */
    fun purgeExpiredUploads() {
        val nowMs = clock()
        for (entry in uploads.values.toList()) {
            if (entry.activeJobId != null || (!entry.deleted && nowMs < entry.expiresAtMs)) continue
            if (entry.mutex.tryLock()) {
                try {
                    if (entry.activeJobId == null && (entry.deleted || clock() >= entry.expiresAtMs)) {
                        removeAndDeleteEntry(entry)
                    }
                } finally {
                    entry.mutex.unlock()
                }
            }
        }
    }

    /** Deletes any `${spec.filePrefix}*` files in [stagingDir] not owned by an active staged upload. */
    fun sweepOrphanedStagedFiles(): Int {
        if (!Files.isDirectory(stagingDir)) return 0
        val activePaths =
            synchronized(stateLock) {
                uploads.values
                    .flatMap { entry -> listOfNotNull(entry.gzFile, entry.plainFile) }
                    .map { it.toAbsolutePath().normalize() }
                    .toSet()
            }
        var deletedCount = 0
        Either
            .catch {
                Files.list(stagingDir).use { stream ->
                    for (candidate in stream.toList()) {
                        val fileName = candidate.fileName?.toString() ?: continue
                        val isOrphan =
                            fileName.startsWith(spec.filePrefix) &&
                                Files.isRegularFile(candidate) &&
                                candidate.toAbsolutePath().normalize() !in activePaths
                        if (isOrphan && Either.catch { Files.deleteIfExists(candidate) }.getOrNull() == true) {
                            deletedCount++
                        }
                    }
                }
            }.onLeft { ex ->
                logger.warn("Failed to sweep orphaned {} staging files in '{}': {}", spec.displayLabel, stagingDir, ex.message)
            }
        if (deletedCount > 0) {
            logger.info("Swept {} orphaned {} staged file(s) from '{}'", deletedCount, spec.displayLabel, stagingDir)
        }
        return deletedCount
    }

    /** Clears all staged uploads on shutdown, deferring deletion for any [incompleteJobs] still running. */
    fun cleanupAllOnStop(incompleteJobs: Map<String, Job>) {
        val uploadsToDelete =
            synchronized(stateLock) {
                if (!isStopped()) {
                    emptyList()
                } else {
                    val snapshot = uploads.values.toList()
                    snapshot.forEach { it.deleted = true }
                    uploads.clear()
                    val immediate = ArrayList<StagedUploadEntry>(snapshot.size)
                    for (entry in snapshot) {
                        val runningJob = entry.activeJobId?.let { incompleteJobs[it] }
                        if (runningJob != null && !runningJob.isCompleted) {
                            val gzFile = entry.gzFile
                            val plainFile = entry.plainFile
                            runningJob.invokeOnCompletion {
                                deleteFileQuietly(gzFile)
                                deleteFileQuietly(plainFile)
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
            deleteFileQuietly(entry.plainFile)
        }
    }

    private suspend fun createTempStagingFile(
        uploadId: String,
        encoding: UploadEncoding,
    ): Either<MiruError, Path> =
        withContext(Dispatchers.IO) {
            Either
                .catch {
                    Files.createDirectories(stagingDir)
                    val suffix = if (encoding == UploadEncoding.GZIP) spec.gzipSuffix else spec.plainSuffix
                    Files.createTempFile(stagingDir, "${spec.filePrefix}$uploadId-", suffix)
                }.mapLeft { ex ->
                    MiruError.InternalError(
                        "Failed to create ${spec.displayLabel} staged upload file: ${ex.message ?: "I/O error"}",
                        ex,
                    )
                }
        }

    private suspend fun readFileSize(path: Path): Either<MiruError, Long> =
        withContext(Dispatchers.IO) {
            Either
                .catch { Files.size(path) }
                .mapLeft { ex ->
                    MiruError.InternalError(
                        "Failed to read ${spec.displayLabel} staged upload size: ${ex.message ?: "I/O error"}",
                        ex,
                    )
                }
        }

    private fun maxActiveUploadsError(): MiruError.Conflict =
        MiruError.Conflict(
            "Maximum of $maxActiveStagedUploads active ${spec.displayLabel} staged uploads reached; " +
                "complete or cancel an existing upload first.",
        )

    private fun validateDeclaredLength(
        entry: StagedUploadEntry,
        declaredLength: Long?,
    ): Either<MiruError, Unit> =
        either {
            if (declaredLength == null) return@either
            ensure(declaredLength > 0L) {
                MiruError.ValidationError(
                    message = "Chunk body must not be empty",
                    fieldErrors = mapOf("chunk" to "must not be empty"),
                )
            }
            ensure(declaredLength <= maxChunkBytes) { chunkTooLargeError() }
            val total = entry.receivedBytes + declaredLength
            if (total > maxUncompressedBytes) {
                removeAndDeleteEntry(entry)
                raise(spec.uploadTooLarge(maxUncompressedBytes, total))
            }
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
        reader: ImportChunkReader,
    ): ChunkWriteOutcome =
        withContext(Dispatchers.IO) {
            var chunkBytes = 0L
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            try {
                FileChannel
                    .open(targetPath, StandardOpenOption.WRITE)
                    .use { fileChannel ->
                        fileChannel.position(previousBytes)
                        while (!reader.isClosedForRead) {
                            currentCoroutineContext().ensureActive()
                            if (entry.deleted) {
                                return@withContext ChunkWriteOutcome.Error(
                                    error = MiruError.NotFound(spec.resourceName, entry.uploadId),
                                    deleteUpload = true,
                                )
                            }
                            val read = reader.readAvailable(buffer, 0, buffer.size)
                            if (read < 0) break
                            if (read == 0) continue

                            chunkBytes += read
                            if (chunkBytes > maxChunkBytes) {
                                fileChannel.truncate(previousBytes)
                                return@withContext ChunkWriteOutcome.Error(error = chunkTooLargeError(), deleteUpload = false)
                            }
                            val cumulative = previousBytes + chunkBytes
                            if (cumulative > maxUncompressedBytes) {
                                fileChannel.truncate(previousBytes)
                                return@withContext ChunkWriteOutcome.Error(
                                    error = spec.uploadTooLarge(maxUncompressedBytes, cumulative),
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
            } catch (ex: IOException) {
                truncateFileQuietly(targetPath, previousBytes)
                ChunkWriteOutcome.Error(
                    error =
                        MiruError.InternalError(
                            "Failed to write ${spec.displayLabel} upload chunk: ${ex.message ?: "I/O error"}",
                            ex,
                        ),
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
                    val gzipInput =
                        try {
                            GZIPInputStream(rawInput, STREAM_BUFFER_SIZE)
                        } catch (ex: IOException) {
                            return@withContext Either.Left(invalidGzipError(ex))
                        }
                    gzipInput.use { stream ->
                        Files.newOutputStream(decompressedPath).use { output ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                if (entry.deleted) {
                                    return@withContext Either.Left(MiruError.NotFound(spec.resourceName, entry.uploadId))
                                }
                                val read =
                                    try {
                                        stream.read(buffer)
                                    } catch (ex: IOException) {
                                        return@withContext Either.Left(invalidGzipError(ex))
                                    }
                                if (read < 0) break
                                if (read == 0) continue

                                totalUncompressed += read
                                if (totalUncompressed > maxUncompressedBytes) {
                                    return@withContext Either.Left(
                                        spec.uploadTooLarge(maxUncompressedBytes, totalUncompressed),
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
                            message = spec.emptyUploadMessage,
                            fieldErrors = mapOf("file" to "must not be empty"),
                        ),
                    )
                } else {
                    Either.Right(totalUncompressed)
                }
            } catch (ex: IOException) {
                Either.Left(
                    MiruError.InternalError(
                        "Failed to write decompressed ${spec.displayLabel} staging file: ${ex.message ?: "I/O error"}",
                        ex,
                    ),
                )
            }
        }

    private fun invalidGzipError(ex: IOException): MiruError.ValidationError =
        MiruError.ValidationError(
            message = "Invalid gzip-compressed ${spec.displayLabel} upload: ${ex.message ?: "corrupt gzip stream"}",
            fieldErrors = mapOf("file" to "must be a valid gzip stream"),
        )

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
        deleteFileQuietly(entry.plainFile)
        entry.gzFile = null
        entry.plainFile = null
        uploads.remove(entry.uploadId, entry)
    }

    private fun truncateFileQuietly(
        path: Path,
        size: Long,
    ) {
        Either
            .catch {
                FileChannel.open(path, StandardOpenOption.WRITE).use { it.truncate(size) }
            }.fold(ifLeft = {}, ifRight = {})
    }

    private fun deleteFileQuietly(path: Path?) {
        if (path == null) return
        Either
            .catch { Files.deleteIfExists(path) }
            .onLeft { ex ->
                logger.warn("Failed to delete staged {} temp file '{}': {}", spec.displayLabel, path.fileName, ex.message)
            }
    }
}
