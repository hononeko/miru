package app.hononeko.miru.importer

import app.hononeko.miru.config.TautulliImportConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.StagedChunkUploadStore
import app.hononeko.miru.importer.core.StagedUploadSpec
import app.hononeko.miru.importer.port.CreateTautulliUploadResponse
import app.hononeko.miru.importer.port.FinalizeTautulliUploadResponse
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.TAUTULLI_MAX_CHUNK_BYTES
import app.hononeko.miru.importer.port.TautulliUploadChunkResponse
import app.hononeko.miru.importer.port.tautulliUploadTooLarge
import arrow.core.Either
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.UUID

private val TAUTULLI_UPLOAD_SPEC =
    StagedUploadSpec(
        filePrefix = "miru-tautulli-staged-",
        plainSuffix = ".db",
        gzipSuffix = ".db.gz",
        resourceName = "TautulliUpload",
        displayLabel = "Tautulli",
        emptyUploadMessage = "Uploaded Tautulli database is empty",
        uploadTooLarge = ::tautulliUploadTooLarge,
    )

/**
 * Manages temporary staged chunked Tautulli SQLite uploads (identity or gzip-compressed),
 * delegating staging mechanics to [StagedChunkUploadStore] and validating SQLite headers.
 */
class TautulliUploadStager(
    stagingDir: Path,
    maxUncompressedBytes: Long = TautulliImportConfig.DEFAULT_MAX_UPLOAD_BYTES,
    maxChunkBytes: Long = TAUTULLI_MAX_CHUNK_BYTES,
    maxActiveStagedUploads: Int = TautulliImportJobManager.MAX_ACTIVE_STAGED_UPLOADS,
    uploadIdleTtlMs: Long = TautulliImportJobManager.UPLOAD_IDLE_TTL_MS,
    clock: () -> Long = System::currentTimeMillis,
    idGenerator: () -> String = { UUID.randomUUID().toString() },
    stateLock: Any = Any(),
    isStopped: () -> Boolean = { false },
) {
    private val store =
        StagedChunkUploadStore(
            spec = TAUTULLI_UPLOAD_SPEC,
            stagingDir = stagingDir,
            maxUncompressedBytes = maxUncompressedBytes,
            maxChunkBytes = maxChunkBytes,
            maxActiveStagedUploads = maxActiveStagedUploads,
            uploadIdleTtlMs = uploadIdleTtlMs,
            clock = clock,
            idGenerator = idGenerator,
            stateLock = stateLock,
            isStopped = isStopped,
            logger = LoggerFactory.getLogger(TautulliUploadStager::class.java),
        )

    suspend fun createUpload(
        fileName: String,
        contentEncoding: String = "identity",
        totalSizeBytes: Long? = null,
    ): Either<MiruError, CreateTautulliUploadResponse> =
        store.createUpload(fileName, contentEncoding, totalSizeBytes).map { created ->
            CreateTautulliUploadResponse(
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
    ): Either<MiruError, TautulliUploadChunkResponse> =
        store.appendChunk(uploadId, chunkIndex, reader, declaredLength).map { chunk ->
            TautulliUploadChunkResponse(
                uploadId = chunk.uploadId,
                chunkIndex = chunk.chunkIndex,
                receivedBytes = chunk.receivedBytes,
            )
        }

    suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizeTautulliUploadResponse> =
        store
            .finalizeUpload(uploadId) { dbPath ->
                withContext(Dispatchers.IO) { TautulliSqliteReader.validateSqliteHeader(dbPath) }
            }.map { finalized ->
                FinalizeTautulliUploadResponse(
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
        block: suspend (stagedDbPath: Path) -> Either<MiruError, T>,
    ): Either<MiruError, T> = store.withReadyUpload(uploadId, block)

    fun bindActiveJob(
        uploadId: String,
        jobId: String,
        nowMs: Long = System.currentTimeMillis(),
    ) = store.bindActiveJob(uploadId, jobId, nowMs)

    suspend fun completeUploadJob(
        uploadId: String,
        jobId: String,
        deleteAfterCommit: Boolean,
    ) = store.completeUploadJob(uploadId, jobId, deleteAfterCommit)

    fun releaseActiveJob(
        uploadId: String,
        jobId: String,
        nowMs: Long = System.currentTimeMillis(),
    ) = store.releaseActiveJob(uploadId, jobId, nowMs)

    fun purgeExpiredUploads() = store.purgeExpiredUploads()

    fun sweepOrphanedStagedFiles(): Int = store.sweepOrphanedStagedFiles()

    fun cleanupAllOnStop(incompleteJobs: Map<String, Job>) = store.cleanupAllOnStop(incompleteJobs)
}
