package app.hononeko.miru.importer.playbackreporting

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.StagedChunkUploadStore
import app.hononeko.miru.importer.core.StagedUploadSpec
import app.hononeko.miru.importer.port.CreatePlaybackReportingUploadResponse
import app.hononeko.miru.importer.port.DEFAULT_PLAYBACK_REPORTING_MAX_UPLOAD_BYTES
import app.hononeko.miru.importer.port.FinalizePlaybackReportingUploadResponse
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.PLAYBACK_REPORTING_MAX_CHUNK_BYTES
import app.hononeko.miru.importer.port.PlaybackReportingUploadChunkResponse
import app.hononeko.miru.importer.port.playbackReportingUploadTooLarge
import arrow.core.Either
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.UUID

private val PLAYBACK_REPORTING_UPLOAD_SPEC =
    StagedUploadSpec(
        filePrefix = "miru-playback-reporting-staged-",
        plainSuffix = ".upload",
        gzipSuffix = ".upload.gz",
        resourceName = "PlaybackReportingUpload",
        displayLabel = "Playback Reporting",
        emptyUploadMessage = "Uploaded Playback Reporting file is empty",
        uploadTooLarge = ::playbackReportingUploadTooLarge,
    )

/**
 * Manages temporary staged chunked Jellyfin Playback Reporting uploads (SQLite `.db` or UTF-8 `.tsv`,
 * identity or gzip-compressed), delegating staging mechanics to [StagedChunkUploadStore] and
 * detecting payload format via [PlaybackReportingFormatDetector].
 */
class PlaybackReportingUploadStager(
    stagingDir: Path,
    maxUncompressedBytes: Long = DEFAULT_PLAYBACK_REPORTING_MAX_UPLOAD_BYTES,
    maxChunkBytes: Long = PLAYBACK_REPORTING_MAX_CHUNK_BYTES,
    maxActiveStagedUploads: Int = PlaybackReportingImportJobManager.MAX_ACTIVE_STAGED_UPLOADS,
    uploadIdleTtlMs: Long = PlaybackReportingImportJobManager.UPLOAD_IDLE_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    idGenerator: () -> String = { UUID.randomUUID().toString() },
    stateLock: Any = Any(),
    isStopped: () -> Boolean = { false },
) {
    private val store =
        StagedChunkUploadStore(
            spec = PLAYBACK_REPORTING_UPLOAD_SPEC,
            stagingDir = stagingDir,
            maxUncompressedBytes = maxUncompressedBytes,
            maxChunkBytes = maxChunkBytes,
            maxActiveStagedUploads = maxActiveStagedUploads,
            uploadIdleTtlMs = uploadIdleTtlMs,
            clock = clock,
            idGenerator = idGenerator,
            stateLock = stateLock,
            isStopped = isStopped,
            logger = LoggerFactory.getLogger(PlaybackReportingUploadStager::class.java),
        )

    suspend fun createUpload(
        fileName: String,
        contentEncoding: String = "identity",
        totalSizeBytes: Long? = null,
    ): Either<MiruError, CreatePlaybackReportingUploadResponse> =
        store.createUpload(fileName, contentEncoding, totalSizeBytes).map { created ->
            CreatePlaybackReportingUploadResponse(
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
    ): Either<MiruError, PlaybackReportingUploadChunkResponse> =
        store.appendChunk(uploadId, chunkIndex, reader, declaredLength).map { chunk ->
            PlaybackReportingUploadChunkResponse(
                uploadId = chunk.uploadId,
                chunkIndex = chunk.chunkIndex,
                receivedBytes = chunk.receivedBytes,
            )
        }

    suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizePlaybackReportingUploadResponse> =
        store
            .finalizeUpload(uploadId) { payloadPath ->
                withContext(Dispatchers.IO) { PlaybackReportingFormatDetector.detect(payloadPath) }
            }.map { finalized ->
                FinalizePlaybackReportingUploadResponse(
                    uploadId = finalized.uploadId,
                    ready = true,
                    uncompressedBytes = finalized.uncompressedBytes,
                    format = finalized.metadata,
                )
            }

    suspend fun deleteUpload(
        uploadId: String,
        cancelActiveJob: suspend (jobId: String) -> Job? = { null },
    ): Either<MiruError, Unit> = store.deleteUpload(uploadId, cancelActiveJob)

    suspend fun <T> withReadyUpload(
        uploadId: String,
        block: suspend (stagedPath: Path) -> Either<MiruError, T>,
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
