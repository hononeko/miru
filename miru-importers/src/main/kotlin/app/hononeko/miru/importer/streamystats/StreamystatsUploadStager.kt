package app.hononeko.miru.importer.streamystats

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.StagedChunkUploadStore
import app.hononeko.miru.importer.core.StagedUploadSpec
import app.hononeko.miru.importer.port.CreateStreamystatsUploadResponse
import app.hononeko.miru.importer.port.DEFAULT_STREAMYSTATS_MAX_UPLOAD_BYTES
import app.hononeko.miru.importer.port.FinalizeStreamystatsUploadResponse
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.STREAMYSTATS_MAX_CHUNK_BYTES
import app.hononeko.miru.importer.port.StreamystatsUploadChunkResponse
import app.hononeko.miru.importer.port.streamystatsUploadTooLarge
import arrow.core.Either
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.UUID

private val STREAMYSTATS_UPLOAD_SPEC =
    StagedUploadSpec(
        filePrefix = "miru-streamystats-staged-",
        plainSuffix = ".json",
        gzipSuffix = ".json.gz",
        resourceName = "StreamystatsUpload",
        displayLabel = "Streamystats",
        emptyUploadMessage = "Uploaded Streamystats backup is empty",
        uploadTooLarge = ::streamystatsUploadTooLarge,
    )

/**
 * Manages temporary staged chunked Streamystats JSON backup uploads (identity or gzip-compressed),
 * delegating staging mechanics to [StagedChunkUploadStore] and validating JSON opening-object
 * headers via [StreamystatsBackupReader].
 */
class StreamystatsUploadStager(
    stagingDir: Path,
    maxUncompressedBytes: Long = DEFAULT_STREAMYSTATS_MAX_UPLOAD_BYTES,
    maxChunkBytes: Long = STREAMYSTATS_MAX_CHUNK_BYTES,
    maxActiveStagedUploads: Int = StreamystatsImportJobManager.MAX_ACTIVE_STAGED_UPLOADS,
    uploadIdleTtlMs: Long = StreamystatsImportJobManager.UPLOAD_IDLE_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    idGenerator: () -> String = { UUID.randomUUID().toString() },
    stateLock: Any = Any(),
    isStopped: () -> Boolean = { false },
) {
    private val store =
        StagedChunkUploadStore(
            spec = STREAMYSTATS_UPLOAD_SPEC,
            stagingDir = stagingDir,
            maxUncompressedBytes = maxUncompressedBytes,
            maxChunkBytes = maxChunkBytes,
            maxActiveStagedUploads = maxActiveStagedUploads,
            uploadIdleTtlMs = uploadIdleTtlMs,
            clock = clock,
            idGenerator = idGenerator,
            stateLock = stateLock,
            isStopped = isStopped,
            logger = LoggerFactory.getLogger(StreamystatsUploadStager::class.java),
        )

    suspend fun createUpload(
        fileName: String,
        contentEncoding: String = "identity",
        totalSizeBytes: Long? = null,
    ): Either<MiruError, CreateStreamystatsUploadResponse> =
        store.createUpload(fileName, contentEncoding, totalSizeBytes).map { created ->
            CreateStreamystatsUploadResponse(
                uploadId = created.uploadId,
                maxChunkBytes = created.maxChunkBytes,
                maxUncompressedBytes = created.maxUncompressedBytes,
                expiresAtMs = created.expiresAtMs,
            )
        }

    suspend fun appendChunk(
        uploadId: String,
        chunkIndex: Int,
        reader: ImportChunkReader,
        declaredLength: Long?,
    ): Either<MiruError, StreamystatsUploadChunkResponse> =
        store.appendChunk(uploadId, chunkIndex, reader, declaredLength).map { chunk ->
            StreamystatsUploadChunkResponse(
                uploadId = chunk.uploadId,
                chunkIndex = chunk.chunkIndex,
                receivedBytes = chunk.receivedBytes,
            )
        }

    suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizeStreamystatsUploadResponse> =
        store
            .finalizeUpload(uploadId) { jsonPath ->
                withContext(Dispatchers.IO) { StreamystatsBackupReader.validateJsonObjectHeader(jsonPath) }
            }.map { finalized ->
                FinalizeStreamystatsUploadResponse(
                    uploadId = finalized.uploadId,
                    ready = true,
                    uncompressedBytes = finalized.uncompressedBytes,
                )
            }

    suspend fun deleteUpload(
        uploadId: String,
        cancelActiveJob: suspend (jobId: String) -> Job? = { null },
    ): Either<MiruError, Unit> = store.deleteUpload(uploadId, cancelActiveJob)

    suspend fun <T> withReadyUpload(
        uploadId: String,
        block: suspend (stagedJsonPath: Path) -> Either<MiruError, T>,
    ): Either<MiruError, T> = store.withReadyUpload(uploadId, block)

    fun bindActiveJob(
        uploadId: String,
        jobId: String,
        nowMs: Long = clock(),
    ) = store.bindActiveJob(uploadId, jobId, nowMs)

    suspend fun completeUploadJob(
        uploadId: String,
        jobId: String,
        deleteAfterCommit: Boolean,
    ) = store.completeUploadJob(uploadId, jobId, deleteAfterCommit)

    fun releaseActiveJob(
        uploadId: String,
        jobId: String,
        nowMs: Long = clock(),
    ) = store.releaseActiveJob(uploadId, jobId, nowMs)

    fun purgeExpiredUploads() = store.purgeExpiredUploads()

    fun sweepOrphanedStagedFiles(): Int = store.sweepOrphanedStagedFiles()

    fun cleanupAllOnStop(incompleteJobs: Map<String, Job>) = store.cleanupAllOnStop(incompleteJobs)
}
