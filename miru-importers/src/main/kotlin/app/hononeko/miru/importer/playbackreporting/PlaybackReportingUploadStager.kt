package app.hononeko.miru.importer.playbackreporting

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.formatBinarySize
import app.hononeko.miru.importer.port.CreatePlaybackReportingUploadResponse
import app.hononeko.miru.importer.port.DEFAULT_PLAYBACK_REPORTING_MAX_UPLOAD_BYTES
import app.hononeko.miru.importer.port.FinalizePlaybackReportingUploadResponse
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.PLAYBACK_REPORTING_MAX_CHUNK_BYTES
import app.hononeko.miru.importer.port.PlaybackReportingFormat
import app.hononeko.miru.importer.port.PlaybackReportingUploadChunkResponse
import app.hononeko.miru.importer.port.playbackReportingUploadTooLarge
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val STREAM_BUFFER_SIZE = 16 * 1024
private const val STAGED_FILE_PREFIX = "miru-playback-reporting-staged-"

/**
 * Manages temporary staged chunked Jellyfin Playback Reporting uploads (SQLite `.db` or UTF-8 `.tsv`,
 * identity or gzip-compressed): ordered chunk streaming, zip-bomb-safe decompression, magic-header
 * format detection, idle TTL purging, crash-orphan sweeping, and safe temp-file teardown.
 */
class PlaybackReportingUploadStager(
    private val stagingDir: Path,
    private val maxUncompressedBytes: Long = DEFAULT_PLAYBACK_REPORTING_MAX_UPLOAD_BYTES,
    private val maxChunkBytes: Long = PLAYBACK_REPORTING_MAX_CHUNK_BYTES,
    private val maxActiveStagedUploads: Int = PlaybackReportingImportJobManager.MAX_ACTIVE_STAGED_UPLOADS,
    private val uploadIdleTtlMs: Long = PlaybackReportingImportJobManager.UPLOAD_IDLE_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val stateLock: Any = Any(),
    private val isStopped: () -> Boolean = { false },
) {
    private val logger = LoggerFactory.getLogger(PlaybackReportingUploadStager::class.java)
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
        @Volatile var payloadFile: Path?,
        @Volatile var expiresAtMs: Long,
    ) {
        val mutex = Mutex()

        @Volatile var expectedChunkIndex: Int = 0

        @Volatile var receivedBytes: Long = 0L

        @Volatile var ready: Boolean = false

        @Volatile var detectedFormat: PlaybackReportingFormat? = null

        @Volatile var activeJobId: String? = null

        @Volatile var deleted: Boolean = false
    }

    suspend fun createUpload(
        fileName: String,
        contentEncoding: String = "identity",
        totalSizeBytes: Long? = null,
    ): Either<MiruError, CreatePlaybackReportingUploadResponse> =
        either {
            val parsedEncoding = validateCreateUploadRequest(fileName, contentEncoding, totalSizeBytes).bind()
            purgeExpiredUploads()
            val uploadId = idGenerator()
            val expiresAtMs = clock() + uploadIdleTtlMs
            val tempFile = createStagedTempFile(uploadId, parsedEncoding).bind()

            val entry =
                StagedUploadEntry(
                    uploadId = uploadId,
                    encoding = parsedEncoding,
                    gzFile = if (parsedEncoding == UploadEncoding.GZIP) tempFile else null,
                    payloadFile = if (parsedEncoding == UploadEncoding.IDENTITY) tempFile else null,
                    expiresAtMs = expiresAtMs,
                )

            val registered =
                synchronized(stateLock) {
                    if (isStopped() || uploads.size >= maxActiveStagedUploads) {
                        false
                    } else {
                        uploads[uploadId] = entry
                        true
                    }
                }
            if (!registered) {
                deleteFileQuietly(tempFile)
                if (isStopped()) {
                    raise(MiruError.Conflict("Playback Reporting import manager is shutting down"))
                }
                raise(
                    MiruError.Conflict(
                        "Maximum of $maxActiveStagedUploads active Playback Reporting staged uploads reached; " +
                            "complete or cancel an existing upload first.",
                    ),
                )
            }

            CreatePlaybackReportingUploadResponse(
                uploadId = uploadId,
                maxChunkBytes = maxChunkBytes,
                maxUncompressedBytes = maxUncompressedBytes,
                expiresAtMs = expiresAtMs,
            )
        }

    private fun validateCreateUploadRequest(
        fileName: String,
        contentEncoding: String,
        totalSizeBytes: Long?,
    ): Either<MiruError, UploadEncoding> =
        either {
            ensure(!isStopped()) { MiruError.Conflict("Playback Reporting import manager is shutting down") }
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
                    playbackReportingUploadTooLarge(maxUncompressedBytes, receivedBytes = totalSizeBytes)
                }
            }
            parsedEncoding
        }

    private suspend fun createStagedTempFile(
        uploadId: String,
        encoding: UploadEncoding,
    ): Either<MiruError, Path> =
        withContext(Dispatchers.IO) {
            Either
                .catch {
                    Files.createDirectories(stagingDir)
                    val suffix = if (encoding == UploadEncoding.GZIP) ".upload.gz" else ".upload"
                    Files.createTempFile(stagingDir, "$STAGED_FILE_PREFIX$uploadId-", suffix)
                }.mapLeft { ex ->
                    MiruError.InternalError(
                        message = "Failed to create staged upload file: ${ex.message ?: "I/O error"}",
                        cause = ex,
                    )
                }
        }

    suspend fun appendChunk(
        uploadId: String,
        chunkIndex: Int,
        reader: ImportChunkReader,
        declaredLength: Long?,
    ): Either<MiruError, PlaybackReportingUploadChunkResponse> =
        either {
            ensure(chunkIndex >= 0) {
                MiruError.ValidationError(
                    message = "Chunk index must be >= 0",
                    fieldErrors = mapOf("index" to "must be >= 0"),
                )
            }
            purgeExpiredUploads()
            val entry = uploads[uploadId] ?: raise(MiruError.NotFound("PlaybackReportingUpload", uploadId))

            entry.mutex.withLock {
                ensure(!entry.deleted && uploads[uploadId] === entry) {
                    MiruError.NotFound("PlaybackReportingUpload", uploadId)
                }
                ensure(!entry.ready) { MiruError.Conflict("Upload '$uploadId' has already been finalized") }
                ensure(chunkIndex == entry.expectedChunkIndex) {
                    MiruError.ValidationError(
                        message = "Expected chunk index ${entry.expectedChunkIndex}, got $chunkIndex",
                        fieldErrors = mapOf("index" to "expected ${entry.expectedChunkIndex}"),
                    )
                }
                validateDeclaredLength(entry, declaredLength).bind()

                val targetPath =
                    entry.gzFile ?: entry.payloadFile
                        ?: raise(MiruError.NotFound("PlaybackReportingUpload", uploadId))
                val previousBytes = entry.receivedBytes
                when (val outcome = streamChunkToFile(entry, targetPath, previousBytes, reader)) {
                    is ChunkWriteOutcome.Success -> {
                        entry.receivedBytes = previousBytes + outcome.bytesWritten
                        entry.expectedChunkIndex += 1
                        entry.expiresAtMs = clock() + uploadIdleTtlMs
                        PlaybackReportingUploadChunkResponse(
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

    suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizePlaybackReportingUploadResponse> =
        either {
            purgeExpiredUploads()
            val entry = uploads[uploadId] ?: raise(MiruError.NotFound("PlaybackReportingUpload", uploadId))

            entry.mutex.withLock {
                ensure(!entry.deleted && uploads[uploadId] === entry) {
                    MiruError.NotFound("PlaybackReportingUpload", uploadId)
                }
                ensure(!entry.ready) { MiruError.Conflict("Upload '$uploadId' has already been finalized") }
                ensure(entry.receivedBytes > 0L) {
                    MiruError.ValidationError(
                        message = "No upload chunks have been received for upload '$uploadId'",
                        fieldErrors = mapOf("uploadId" to "must have at least one uploaded chunk"),
                    )
                }

                if (entry.encoding == UploadEncoding.GZIP) {
                    decompressAndSwap(entry).bind()
                }
                val payloadPath = entry.payloadFile ?: raise(MiruError.NotFound("PlaybackReportingUpload", uploadId))
                val formatResult = withContext(Dispatchers.IO) { PlaybackReportingFormatDetector.detect(payloadPath) }
                val format =
                    formatResult.fold(
                        ifLeft = { err ->
                            removeAndDeleteEntry(entry)
                            raise(err)
                        },
                        ifRight = { it },
                    )

                val fileSize =
                    withContext(Dispatchers.IO) { Either.catch { Files.size(payloadPath) } }
                        .mapLeft { ex ->
                            MiruError.InternalError(
                                message = "Failed to read finalized upload size: ${ex.message ?: "I/O error"}",
                                cause = ex,
                            )
                        }.bind()
                if (fileSize > maxUncompressedBytes) {
                    removeAndDeleteEntry(entry)
                    raise(playbackReportingUploadTooLarge(maxUncompressedBytes, receivedBytes = fileSize))
                }

                entry.ready = true
                entry.detectedFormat = format
                entry.expiresAtMs = clock() + uploadIdleTtlMs

                FinalizePlaybackReportingUploadResponse(
                    uploadId = uploadId,
                    ready = true,
                    uncompressedBytes = fileSize,
                    format = format,
                )
            }
        }

    suspend fun deleteUpload(
        uploadId: String,
        cancelActiveJob: suspend (jobId: String) -> Job? = { null },
    ): Either<MiruError, Unit> =
        either {
            val entry = uploads[uploadId] ?: raise(MiruError.NotFound("PlaybackReportingUpload", uploadId))
            entry.deleted = true
            val incompleteJob = entry.activeJobId?.let { cancelActiveJob(it) }

            if (incompleteJob != null) {
                val gzFile = entry.gzFile
                val payloadFile = entry.payloadFile
                entry.mutex.withLock {
                    entry.deleted = true
                    entry.activeJobId = null
                    entry.gzFile = null
                    entry.payloadFile = null
                    uploads.remove(entry.uploadId, entry)
                }
                incompleteJob.invokeOnCompletion {
                    deleteFileQuietly(gzFile)
                    deleteFileQuietly(payloadFile)
                }
            } else {
                entry.mutex.withLock {
                    removeAndDeleteEntry(entry)
                }
            }
        }

    suspend fun <T> withReadyUpload(
        uploadId: String,
        block: suspend (stagedPath: Path) -> Either<MiruError, T>,
    ): Either<MiruError, T> =
        either {
            purgeExpiredUploads()
            val entry = uploads[uploadId] ?: raise(MiruError.NotFound("PlaybackReportingUpload", uploadId))
            entry.mutex.withLock {
                ensure(!entry.deleted && uploads[uploadId] === entry) {
                    MiruError.NotFound("PlaybackReportingUpload", uploadId)
                }
                ensure(entry.ready) { MiruError.Conflict("Upload '$uploadId' must be finalized before starting an import") }
                ensure(entry.activeJobId == null) { MiruError.Conflict("An import job is already running for upload '$uploadId'") }
                val stagedPath = entry.payloadFile ?: raise(MiruError.NotFound("PlaybackReportingUpload", uploadId))
                block(stagedPath).bind()
            }
        }

    fun bindActiveJob(
        uploadId: String,
        jobId: String,
        nowMs: Long = clock(),
    ) {
        val entry = uploads[uploadId] ?: return
        entry.activeJobId = jobId
        entry.expiresAtMs = nowMs + uploadIdleTtlMs
    }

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

    fun purgeExpiredUploads() {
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
    }

    fun sweepOrphanedStagedFiles(): Int {
        if (!Files.isDirectory(stagingDir)) return 0
        val activePaths =
            synchronized(stateLock) {
                uploads.values
                    .flatMap { entry -> listOfNotNull(entry.gzFile, entry.payloadFile) }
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
                            fileName.startsWith(STAGED_FILE_PREFIX) &&
                                Files.isRegularFile(candidate) &&
                                candidate.toAbsolutePath().normalize() !in activePaths
                        if (isOrphan && Either.catch { Files.deleteIfExists(candidate) }.getOrNull() == true) {
                            deletedCount++
                        }
                    }
                }
            }.onLeft { ex ->
                logger.warn("Failed to sweep orphaned Playback Reporting staging files in '{}': {}", stagingDir, ex.message)
            }
        return deletedCount
    }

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
                            val payloadFile = entry.payloadFile
                            runningJob.invokeOnCompletion {
                                deleteFileQuietly(gzFile)
                                deleteFileQuietly(payloadFile)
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
            deleteFileQuietly(entry.payloadFile)
        }
    }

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
                raise(playbackReportingUploadTooLarge(maxUncompressedBytes, receivedBytes = total))
            }
        }

    private suspend fun decompressAndSwap(entry: StagedUploadEntry): Either<MiruError, Unit> =
        either {
            val gzPath = entry.gzFile ?: raise(MiruError.NotFound("PlaybackReportingUpload", entry.uploadId))
            val decompressedPath =
                withContext(Dispatchers.IO) {
                    Either.catch {
                        Files.createTempFile(stagingDir, "$STAGED_FILE_PREFIX${entry.uploadId}-", ".payload")
                    }
                }.mapLeft { ex ->
                    MiruError.InternalError(
                        message = "Failed to create temporary decompression file: ${ex.message ?: "I/O error"}",
                        cause = ex,
                    )
                }.bind()
            var transferred = false
            try {
                val decompressResult =
                    PlaybackReportingFormatDetector.decompressGzipFile(
                        source = gzPath,
                        destination = decompressedPath,
                        maxUncompressedBytes = maxUncompressedBytes,
                        isCancelled = { entry.deleted },
                        onCancelledError = { MiruError.NotFound("PlaybackReportingUpload", entry.uploadId) },
                    )
                if (decompressResult is Either.Left) {
                    removeAndDeleteEntry(entry)
                    raise(decompressResult.value)
                }
                entry.payloadFile = decompressedPath
                transferred = true
                entry.gzFile = null
                deleteFileQuietly(gzPath)
            } finally {
                if (!transferred) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        deleteFileQuietly(decompressedPath)
                    }
                }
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
                    .open(targetPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                    .use { fileChannel ->
                        fileChannel.position(previousBytes)
                        while (!reader.isClosedForRead) {
                            currentCoroutineContext().ensureActive()
                            if (entry.deleted) {
                                return@withContext ChunkWriteOutcome.Error(
                                    error = MiruError.NotFound("PlaybackReportingUpload", entry.uploadId),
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
                                return@withContext ChunkWriteOutcome.Error(
                                    error = playbackReportingUploadTooLarge(maxUncompressedBytes, receivedBytes = cumulative),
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
                withContext(NonCancellable + Dispatchers.IO) {
                    truncateQuietly(targetPath, previousBytes)
                }
                throw ex
            } catch (ex: IOException) {
                truncateQuietly(targetPath, previousBytes)
                ChunkWriteOutcome.Error(
                    error = MiruError.InternalError("Failed to write upload chunk: ${ex.message ?: "I/O error"}", ex),
                    deleteUpload = false,
                )
            }
        }

    private fun truncateQuietly(
        targetPath: Path,
        previousBytes: Long,
    ) {
        Either
            .catch { FileChannel.open(targetPath, StandardOpenOption.WRITE).use { it.truncate(previousBytes) } }
            .fold(ifLeft = {}, ifRight = {})
    }

    private fun chunkTooLargeError(): MiruError.PayloadTooLarge =
        MiruError.PayloadTooLarge(
            maxBytes = maxChunkBytes,
            field = "chunk",
            message = "Upload chunk exceeds the maximum chunk size of ${formatBinarySize(maxChunkBytes)}",
        )

    private fun removeAndDeleteEntry(entry: StagedUploadEntry) {
        entry.deleted = true
        entry.activeJobId = null
        deleteFileQuietly(entry.gzFile)
        deleteFileQuietly(entry.payloadFile)
        entry.gzFile = null
        entry.payloadFile = null
        uploads.remove(entry.uploadId, entry)
    }

    private fun deleteFileQuietly(path: Path?) {
        if (path == null) return
        Either
            .catch { Files.deleteIfExists(path) }
            .onLeft { ex ->
                logger.warn("Failed to delete staged Playback Reporting file '{}': {}", path.fileName, ex.message)
            }
    }
}
