package app.hononeko.miru.importer.streamystats

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.formatBinarySize
import app.hononeko.miru.importer.port.CreateStreamystatsUploadResponse
import app.hononeko.miru.importer.port.DEFAULT_STREAMYSTATS_MAX_UPLOAD_BYTES
import app.hononeko.miru.importer.port.FinalizeStreamystatsUploadResponse
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.STREAMYSTATS_MAX_CHUNK_BYTES
import app.hononeko.miru.importer.port.StreamystatsUploadChunkResponse
import app.hononeko.miru.importer.port.streamystatsUploadTooLarge
import arrow.core.Either
import arrow.core.raise.catch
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
private const val STAGED_FILE_PREFIX = "miru-streamystats-staged-"

/**
 * Manages temporary staged chunked Streamystats JSON backup uploads (identity or gzip-compressed):
 * creation, ordered chunk streaming, zip-bomb-safe decompression, JSON opening-object validation,
 * idle TTL purging, crash-orphan sweeping, and safe temp-file teardown.
 */
class StreamystatsUploadStager(
    private val stagingDir: Path,
    private val maxUncompressedBytes: Long = DEFAULT_STREAMYSTATS_MAX_UPLOAD_BYTES,
    private val maxChunkBytes: Long = STREAMYSTATS_MAX_CHUNK_BYTES,
    private val maxActiveStagedUploads: Int = StreamystatsImportJobManager.MAX_ACTIVE_STAGED_UPLOADS,
    private val uploadIdleTtlMs: Long = StreamystatsImportJobManager.UPLOAD_IDLE_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val stateLock: Any = Any(),
    private val isStopped: () -> Boolean = { false },
) {
    private val logger = LoggerFactory.getLogger(StreamystatsUploadStager::class.java)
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
        @Volatile var jsonFile: Path?,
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

    suspend fun createUpload(
        fileName: String,
        contentEncoding: String = "identity",
        totalSizeBytes: Long? = null,
    ): Either<MiruError, CreateStreamystatsUploadResponse> =
        either {
            val parsedEncoding = validateCreateUploadParams(fileName, contentEncoding, totalSizeBytes).bind()
            purgeExpiredUploads()

            val uploadId = idGenerator()
            val expiresAtMs = clock() + uploadIdleTtlMs
            val tempFile = createStagedTempFile(uploadId, parsedEncoding).bind()
            val entry =
                StagedUploadEntry(
                    uploadId = uploadId,
                    encoding = parsedEncoding,
                    gzFile = if (parsedEncoding == UploadEncoding.GZIP) tempFile else null,
                    jsonFile = if (parsedEncoding == UploadEncoding.IDENTITY) tempFile else null,
                    expiresAtMs = expiresAtMs,
                )
            registerUploadEntry(entry, tempFile).bind()

            CreateStreamystatsUploadResponse(
                uploadId = uploadId,
                maxChunkBytes = maxChunkBytes,
                maxUncompressedBytes = maxUncompressedBytes,
                expiresAtMs = expiresAtMs,
            )
        }

    private fun validateCreateUploadParams(
        fileName: String,
        contentEncoding: String,
        totalSizeBytes: Long?,
    ): Either<MiruError, UploadEncoding> =
        either {
            ensure(!isStopped()) { MiruError.Conflict("Streamystats import manager is shutting down") }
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
                    streamystatsUploadTooLarge(maxUncompressedBytes, receivedBytes = totalSizeBytes)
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
                    val suffix = if (encoding == UploadEncoding.GZIP) ".json.gz" else ".json"
                    Files.createTempFile(stagingDir, "$STAGED_FILE_PREFIX$uploadId-", suffix)
                }.mapLeft { ex ->
                    MiruError.InternalError(
                        "Failed to create Streamystats upload staging file: ${ex.message ?: "I/O error"}",
                        ex,
                    )
                }
        }

    private fun registerUploadEntry(
        entry: StagedUploadEntry,
        tempFile: Path,
    ): Either<MiruError, Unit> =
        either {
            val registered =
                synchronized(stateLock) {
                    if (isStopped() || uploads.size >= maxActiveStagedUploads) {
                        false
                    } else {
                        uploads[entry.uploadId] = entry
                        true
                    }
                }
            if (!registered) {
                deleteFileQuietly(tempFile)
                if (isStopped()) {
                    raise(MiruError.Conflict("Streamystats import manager is shutting down"))
                }
                raise(
                    MiruError.Conflict(
                        "Maximum of $maxActiveStagedUploads active Streamystats staged uploads reached; " +
                            "complete or cancel an existing upload first.",
                    ),
                )
            }
        }

    suspend fun appendChunk(
        uploadId: String,
        chunkIndex: Int,
        reader: ImportChunkReader,
        declaredLength: Long?,
    ): Either<MiruError, StreamystatsUploadChunkResponse> =
        either {
            ensure(chunkIndex >= 0) {
                MiruError.ValidationError(
                    message = "Chunk index must be >= 0",
                    fieldErrors = mapOf("index" to "must be >= 0"),
                )
            }
            purgeExpiredUploads()
            val entry = uploads[uploadId] ?: raise(MiruError.NotFound("StreamystatsUpload", uploadId))

            entry.mutex.withLock {
                ensure(!entry.deleted && uploads[uploadId] === entry) { MiruError.NotFound("StreamystatsUpload", uploadId) }
                ensure(!entry.ready) { MiruError.Conflict("Upload '$uploadId' has already been finalized") }
                ensure(chunkIndex == entry.expectedChunkIndex) {
                    MiruError.ValidationError(
                        message = "Expected chunk index ${entry.expectedChunkIndex}, got $chunkIndex",
                        fieldErrors = mapOf("index" to "expected ${entry.expectedChunkIndex}"),
                    )
                }
                validateDeclaredLength(entry, declaredLength).bind()

                val targetPath =
                    entry.gzFile ?: entry.jsonFile
                        ?: raise(MiruError.NotFound("StreamystatsUpload", uploadId))

                val previousBytes = entry.receivedBytes
                when (val outcome = streamChunkToFile(entry, targetPath, previousBytes, reader)) {
                    is ChunkWriteOutcome.Success -> {
                        entry.receivedBytes = previousBytes + outcome.bytesWritten
                        entry.expectedChunkIndex += 1
                        entry.expiresAtMs = clock() + uploadIdleTtlMs
                        StreamystatsUploadChunkResponse(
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

    suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizeStreamystatsUploadResponse> =
        either {
            purgeExpiredUploads()
            val entry = uploads[uploadId] ?: raise(MiruError.NotFound("StreamystatsUpload", uploadId))

            entry.mutex.withLock {
                ensure(!entry.deleted && uploads[uploadId] === entry) { MiruError.NotFound("StreamystatsUpload", uploadId) }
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

                val jsonPath = entry.jsonFile ?: raise(MiruError.NotFound("StreamystatsUpload", uploadId))
                val headerResult = withContext(Dispatchers.IO) { StreamystatsBackupReader.validateJsonObjectHeader(jsonPath) }
                if (headerResult is Either.Left) {
                    removeAndDeleteEntry(entry)
                    raise(headerResult.value)
                }

                val fileSize =
                    withContext(Dispatchers.IO) {
                        Either
                            .catch { Files.size(jsonPath) }
                            .mapLeft { ex ->
                                MiruError.InternalError(
                                    "Failed to read staged Streamystats backup size: ${ex.message ?: "I/O error"}",
                                    ex,
                                )
                            }
                    }.fold(
                        ifLeft = { err ->
                            removeAndDeleteEntry(entry)
                            raise(err)
                        },
                        ifRight = { it },
                    )
                if (fileSize > maxUncompressedBytes) {
                    removeAndDeleteEntry(entry)
                    raise(streamystatsUploadTooLarge(maxUncompressedBytes, receivedBytes = fileSize))
                }

                entry.ready = true
                entry.uncompressedBytes = fileSize
                entry.expiresAtMs = clock() + uploadIdleTtlMs

                FinalizeStreamystatsUploadResponse(
                    uploadId = uploadId,
                    ready = true,
                    uncompressedBytes = fileSize,
                )
            }
        }

    suspend fun deleteUpload(
        uploadId: String,
        cancelActiveJob: suspend (jobId: String) -> Job? = { null },
    ): Either<MiruError, Unit> =
        either {
            val entry = uploads[uploadId] ?: raise(MiruError.NotFound("StreamystatsUpload", uploadId))
            entry.deleted = true
            val incompleteJob = entry.activeJobId?.let { cancelActiveJob(it) }

            if (incompleteJob != null) {
                val gzFile = entry.gzFile
                val jsonFile = entry.jsonFile
                entry.mutex.withLock {
                    entry.deleted = true
                    entry.activeJobId = null
                    entry.gzFile = null
                    entry.jsonFile = null
                    uploads.remove(entry.uploadId, entry)
                }
                incompleteJob.invokeOnCompletion {
                    deleteFileQuietly(gzFile)
                    deleteFileQuietly(jsonFile)
                }
            } else {
                entry.mutex.withLock {
                    removeAndDeleteEntry(entry)
                }
            }
        }

    suspend fun <T> withReadyUpload(
        uploadId: String,
        block: suspend (stagedJsonPath: Path) -> Either<MiruError, T>,
    ): Either<MiruError, T> =
        either {
            purgeExpiredUploads()
            val entry = uploads[uploadId] ?: raise(MiruError.NotFound("StreamystatsUpload", uploadId))
            entry.mutex.withLock {
                ensure(!entry.deleted && uploads[uploadId] === entry) { MiruError.NotFound("StreamystatsUpload", uploadId) }
                ensure(entry.ready) { MiruError.Conflict("Upload '$uploadId' must be finalized before continuing") }
                ensure(entry.activeJobId == null) { MiruError.Conflict("An import job is already running for upload '$uploadId'") }
                val stagedPath = entry.jsonFile ?: raise(MiruError.NotFound("StreamystatsUpload", uploadId))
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
                    .flatMap { entry -> listOfNotNull(entry.gzFile, entry.jsonFile) }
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
                logger.warn("Failed to sweep orphaned Streamystats staging files in '{}': {}", stagingDir, ex.message)
            }
        if (deletedCount > 0) {
            logger.info("Swept {} orphaned Streamystats staged file(s) from '{}'", deletedCount, stagingDir)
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
                            val jsonFile = entry.jsonFile
                            runningJob.invokeOnCompletion {
                                deleteFileQuietly(gzFile)
                                deleteFileQuietly(jsonFile)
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
            deleteFileQuietly(entry.jsonFile)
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
                raise(streamystatsUploadTooLarge(maxUncompressedBytes, receivedBytes = total))
            }
        }

    private suspend fun decompressAndSwap(entry: StagedUploadEntry): Either<MiruError, Unit> =
        either {
            val gzPath = entry.gzFile ?: raise(MiruError.NotFound("StreamystatsUpload", entry.uploadId))
            val decompressedPath =
                withContext(Dispatchers.IO) {
                    Either
                        .catch {
                            Files.createTempFile(stagingDir, "$STAGED_FILE_PREFIX${entry.uploadId}-", ".json")
                        }.mapLeft { ex ->
                            MiruError.InternalError(
                                "Failed to create temp file for gzip decompression: ${ex.message ?: "I/O error"}",
                                ex,
                            )
                        }
                }.bind()
            var transferred = false
            try {
                val decompressResult = decompressGzipUpload(entry, gzPath, decompressedPath)
                if (decompressResult is Either.Left) {
                    removeAndDeleteEntry(entry)
                    raise(decompressResult.value)
                }
                entry.jsonFile = decompressedPath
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
            var committed = false
            try {
                either {
                    var chunkBytes = 0L
                    val buffer = ByteArray(STREAM_BUFFER_SIZE)
                    catch({
                        FileChannel
                            .open(targetPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                            .use { fileChannel ->
                                fileChannel.position(previousBytes)
                                while (!reader.isClosedForRead) {
                                    currentCoroutineContext().ensureActive()
                                    if (entry.deleted) {
                                        raise(
                                            ChunkWriteOutcome.Error(
                                                error = MiruError.NotFound("StreamystatsUpload", entry.uploadId),
                                                deleteUpload = true,
                                            ),
                                        )
                                    }
                                    val read = reader.readAvailable(buffer, 0, buffer.size)
                                    if (read < 0) break
                                    if (read == 0) continue

                                    chunkBytes += read
                                    if (chunkBytes > maxChunkBytes) {
                                        fileChannel.truncate(previousBytes)
                                        committed = true
                                        raise(ChunkWriteOutcome.Error(error = chunkTooLargeError()))
                                    }
                                    val cumulative = previousBytes + chunkBytes
                                    if (cumulative > maxUncompressedBytes) {
                                        raise(
                                            ChunkWriteOutcome.Error(
                                                error = streamystatsUploadTooLarge(maxUncompressedBytes, receivedBytes = cumulative),
                                                deleteUpload = true,
                                            ),
                                        )
                                    }

                                    val byteBuffer = ByteBuffer.wrap(buffer, 0, read)
                                    while (byteBuffer.hasRemaining()) {
                                        fileChannel.write(byteBuffer)
                                    }
                                }
                            }
                    }) { ex: IOException ->
                        raise(
                            ChunkWriteOutcome.Error(
                                error =
                                    MiruError.InternalError(
                                        "Failed to write Streamystats upload chunk: ${ex.message ?: "I/O error"}",
                                        ex,
                                    ),
                            ),
                        )
                    }
                    if (chunkBytes == 0L) {
                        raise(
                            ChunkWriteOutcome.Error(
                                error =
                                    MiruError.ValidationError(
                                        message = "Chunk body must not be empty",
                                        fieldErrors = mapOf("chunk" to "must not be empty"),
                                    ),
                            ),
                        )
                    }
                    committed = true
                    ChunkWriteOutcome.Success(chunkBytes)
                }.fold(ifLeft = { it }, ifRight = { it })
            } finally {
                if (!committed) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        truncateFileQuietly(targetPath, previousBytes)
                    }
                }
            }
        }

    private suspend fun decompressGzipUpload(
        entry: StagedUploadEntry,
        gzPath: Path,
        decompressedPath: Path,
    ): Either<MiruError, Long> =
        withContext(Dispatchers.IO) {
            either {
                var totalUncompressed = 0L
                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                catch({
                    Files.newInputStream(gzPath).buffered().use { rawInput ->
                        GZIPInputStream(rawInput, STREAM_BUFFER_SIZE).use { gzipInput ->
                            Files.newOutputStream(decompressedPath).use { output ->
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    if (entry.deleted) {
                                        raise(MiruError.NotFound("StreamystatsUpload", entry.uploadId))
                                    }
                                    val read = gzipInput.read(buffer)
                                    if (read < 0) break
                                    if (read == 0) continue

                                    totalUncompressed += read
                                    if (totalUncompressed > maxUncompressedBytes) {
                                        raise(
                                            streamystatsUploadTooLarge(maxUncompressedBytes, receivedBytes = totalUncompressed),
                                        )
                                    }
                                    output.write(buffer, 0, read)
                                }
                            }
                        }
                    }
                }) { ex: IOException ->
                    raise(
                        MiruError.ValidationError(
                            message = "Invalid gzip-compressed Streamystats upload: ${ex.message ?: "corrupt gzip stream"}",
                            fieldErrors = mapOf("file" to "must be a valid gzip stream"),
                        ),
                    )
                }
                ensure(totalUncompressed > 0L) {
                    MiruError.ValidationError(
                        message = "Uploaded Streamystats backup is empty",
                        fieldErrors = mapOf("file" to "must not be empty"),
                    )
                }
                totalUncompressed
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
        deleteFileQuietly(entry.jsonFile)
        entry.gzFile = null
        entry.jsonFile = null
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
                logger.warn("Failed to delete staged Streamystats temp file '{}': {}", path.fileName, ex.message)
            }
    }
}
