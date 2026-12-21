package app.hononeko.miru.importer

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import io.ktor.utils.io.ByteReadChannel
import java.nio.file.Path

const val TAUTULLI_MAX_CHUNK_BYTES: Long = 8L * 1024L * 1024L

/**
 * Port for one-shot Tautulli SQLite file imports invoked by admin HTTP routes.
 */
interface TautulliDirectImporter {
    suspend fun import(
        file: Path,
        options: TautulliImportOptions,
        onProgress: (TautulliImportProgress) -> Unit = {},
    ): Either<MiruError, TautulliImportReport>
}

/**
 * Port for staged chunked Tautulli uploads and asynchronous import jobs.
 */
interface TautulliImportJobPort {
    suspend fun createUpload(
        fileName: String,
        contentEncoding: String = "identity",
        totalSizeBytes: Long? = null,
    ): Either<MiruError, CreateTautulliUploadResponse>

    suspend fun appendChunk(
        uploadId: String,
        chunkIndex: Int,
        channel: ByteReadChannel,
        declaredLength: Long?,
    ): Either<MiruError, TautulliUploadChunkResponse>

    suspend fun finalizeUpload(uploadId: String): Either<MiruError, FinalizeTautulliUploadResponse>

    suspend fun deleteUpload(uploadId: String): Either<MiruError, Unit>

    suspend fun startJob(
        uploadId: String,
        dryRun: Boolean = false,
        serverId: String? = null,
        upgradeSparsePlays: Boolean = true,
        deduplicateExistingPlays: Boolean = true,
    ): Either<MiruError, TautulliImportJobResponse>

    suspend fun startApiJob(request: StartTautulliApiImportRequest): Either<MiruError, TautulliImportJobResponse>

    fun getJob(jobId: String): Either<MiruError, TautulliImportJobResponse>

    suspend fun cancelOrDeleteJob(jobId: String): Either<MiruError, Unit>
}
