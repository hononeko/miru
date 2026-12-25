package app.hononeko.miru.backup

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.BackupS3StorageMode
import arrow.core.Either
import java.io.InputStream
import java.nio.file.Path

data class S3TargetSettings(
    val enabled: Boolean,
    val envManaged: Boolean,
    val endpoint: String,
    val region: String,
    val bucket: String,
    val prefix: String,
    val accessKeyId: String,
    val secretAccessKey: String,
    val forcePathStyle: Boolean = false,
    val storageMode: BackupS3StorageMode = BackupS3StorageMode.MIRROR,
    val clientEncryption: Boolean = false,
    val retentionCount: Int? = null,
    val retentionDays: Int? = null,
) {
    override fun toString(): String =
        "S3TargetSettings(enabled=$enabled, envManaged=$envManaged, endpoint=$endpoint, region=$region, " +
            "bucket=$bucket, prefix=$prefix, accessKeyId=${maskAccessKeyId(accessKeyId)}, secretAccessKey=***, " +
            "forcePathStyle=$forcePathStyle, storageMode=$storageMode, clientEncryption=$clientEncryption, " +
            "retentionCount=$retentionCount, retentionDays=$retentionDays)"

    companion object {
        fun maskAccessKeyId(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return if (trimmed.length <= 4) {
                "****"
            } else {
                "${trimmed.take(4)}…${trimmed.takeLast(2)}"
            }
        }
    }
}

data class S3ConnectionTestResult(
    val ok: Boolean,
    val latencyMs: Long,
    val message: String,
    val hint: String? = null,
)

data class S3BackupObject(
    val key: String,
    val filename: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val etag: String? = null,
    val encrypted: Boolean = filename.endsWith(".db.gz.enc"),
)

class S3DownloadStream(
    val sizeBytes: Long?,
    val contentType: String,
    val etag: String?,
    val stream: InputStream,
) : AutoCloseable {
    override fun close() {
        stream.close()
    }
}

/**
 * Hexagonal port for S3-compatible off-site backup storage operations.
 */
interface S3BackupClient {
    suspend fun testConnection(target: S3TargetSettings): Either<MiruError, S3ConnectionTestResult>

    suspend fun uploadFile(
        target: S3TargetSettings,
        key: String,
        filePath: Path,
        contentType: String,
        sha256Hex: String,
    ): Either<MiruError, Unit>

    suspend fun uploadBytes(
        target: S3TargetSettings,
        key: String,
        bytes: ByteArray,
        contentType: String,
    ): Either<MiruError, Unit>

    suspend fun downloadBytes(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, ByteArray?>

    suspend fun listBackups(target: S3TargetSettings): Either<MiruError, List<S3BackupObject>>

    /**
     * Direct `HEAD` lookup for a single S3 object key without listing the bucket.
     * Returns `null` when the object does not exist (HTTP 404).
     */
    suspend fun headBackup(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, S3BackupObject?>

    suspend fun openDownloadStream(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, S3DownloadStream>

    suspend fun deleteBackup(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, Unit>
}
