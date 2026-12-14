package app.hononeko.miru.backup

import app.hononeko.miru.persistence.DatabaseDialect
import app.hononeko.miru.persistence.model.BackupS3StorageMode
import app.hononeko.miru.scheduler.ScheduledJobView
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.nio.file.Path

@Serializable
enum class BackupTrigger(
    val wireValue: String,
) {
    @SerialName("manual")
    MANUAL("manual"),

    @SerialName("scheduled")
    SCHEDULED("scheduled"),
    ;

    companion object {
        fun fromFilenameMarker(filename: String): BackupTrigger =
            if (filename.contains("-scheduled-", ignoreCase = true)) SCHEDULED else MANUAL
    }
}

@Serializable
enum class BackupLocation(
    val wireValue: String,
) {
    @SerialName("local")
    LOCAL("local"),

    @SerialName("s3")
    S3("s3"),

    @SerialName("both")
    BOTH("both"),
}

enum class BackupDeleteScope(
    val wireValue: String,
) {
    LOCAL("local"),
    S3("s3"),
    ALL("all"),
    ;

    companion object {
        fun fromWireOrNull(raw: String?): BackupDeleteScope? =
            when (raw?.trim()?.lowercase()) {
                null, "", "all" -> ALL
                "local" -> LOCAL
                "s3" -> S3
                else -> null
            }
    }
}

@Serializable
data class BackupMetadataSidecar(
    val id: String,
    val filename: String,
    val trigger: BackupTrigger,
    val createdAtMs: Long,
    val compressedSizeBytes: Long,
    val uncompressedSizeBytes: Long? = null,
    val sha256: String? = null,
    val uncompressedSha256: String? = null,
    val schemaVersion: String? = null,
    val appVersion: String? = null,
    val verified: Boolean = false,
    val verifiedAtMs: Long? = null,
    val note: String? = null,
    val encrypted: Boolean = false,
    val s3Key: String? = null,
    val s3Error: String? = null,
)

data class BackupRecord(
    val id: String,
    val filename: String,
    val trigger: BackupTrigger,
    val createdAtMs: Long,
    val compressedSizeBytes: Long,
    val uncompressedSizeBytes: Long? = null,
    val sha256: String? = null,
    val uncompressedSha256: String? = null,
    val schemaVersion: String? = null,
    val appVersion: String? = null,
    val verified: Boolean = false,
    val verifiedAtMs: Long? = null,
    val note: String? = null,
    val location: BackupLocation = BackupLocation.LOCAL,
    val encrypted: Boolean = false,
    val s3Key: String? = null,
    val s3Error: String? = null,
)

data class BackupRetentionPolicy(
    val retentionCount: Int,
    val defaultRetentionCount: Int,
    val retentionDays: Int,
    val defaultRetentionDays: Int,
    val countOverridden: Boolean = false,
    val daysOverridden: Boolean = false,
)

data class BackupPolicyUpdate(
    val enabled: Boolean? = null,
    val cronExpression: String? = null,
    val runOnStartup: Boolean? = null,
    val updateRetentionCount: Boolean = false,
    val retentionCount: Int? = null,
    val updateRetentionDays: Boolean = false,
    val retentionDays: Int? = null,
)

data class BackupS3ConfigView(
    val configured: Boolean,
    val enabled: Boolean,
    val envManaged: Boolean,
    val endpoint: String? = null,
    val region: String = "us-east-1",
    val bucket: String? = null,
    val prefix: String = "miru/backups/",
    val accessKeyIdPreview: String? = null,
    val hasCredentials: Boolean = false,
    val forcePathStyle: Boolean = false,
    val storageMode: BackupS3StorageMode = BackupS3StorageMode.MIRROR,
    val clientEncryption: Boolean = false,
    val encryptionKeyConfigured: Boolean = false,
    val retentionCount: Int? = null,
    val retentionDays: Int? = null,
    val updatedAtMs: Long? = null,
)

@Suppress("LongParameterList")
data class BackupS3ConfigUpdate(
    val enabled: Boolean,
    val endpoint: String,
    val region: String,
    val bucket: String,
    val prefix: String? = null,
    val accessKeyId: String? = null,
    val secretAccessKey: String? = null,
    val forcePathStyle: Boolean = false,
    val storageMode: BackupS3StorageMode = BackupS3StorageMode.MIRROR,
    val clientEncryption: Boolean = false,
    val retentionCount: Int? = null,
    val retentionDays: Int? = null,
) {
    override fun toString(): String =
        "BackupS3ConfigUpdate(enabled=$enabled, endpoint=$endpoint, region=$region, bucket=$bucket, " +
            "prefix=$prefix, accessKeyId=${S3TargetSettings.maskAccessKeyId(accessKeyId)}, secretAccessKey=***, " +
            "forcePathStyle=$forcePathStyle, storageMode=$storageMode, clientEncryption=$clientEncryption, " +
            "retentionCount=$retentionCount, retentionDays=$retentionDays)"
}

data class BackupS3TestRequest(
    val endpoint: String? = null,
    val region: String? = null,
    val bucket: String? = null,
    val prefix: String? = null,
    val accessKeyId: String? = null,
    val secretAccessKey: String? = null,
    val forcePathStyle: Boolean? = null,
) {
    override fun toString(): String =
        "BackupS3TestRequest(endpoint=$endpoint, region=$region, bucket=$bucket, prefix=$prefix, " +
            "accessKeyId=${S3TargetSettings.maskAccessKeyId(accessKeyId)}, secretAccessKey=***, " +
            "forcePathStyle=$forcePathStyle)"
}

data class BackupSystemStatus(
    val supported: Boolean,
    val dialect: DatabaseDialect,
    val unsupportedReason: String? = null,
    val backupDir: String? = null,
    val usableSpaceBytes: Long? = null,
    val databaseSizeBytes: Long? = null,
    val totalBackupBytes: Long = 0L,
    val backupInProgress: Boolean = false,
    val backups: List<BackupRecord> = emptyList(),
    val schedule: ScheduledJobView? = null,
    val retention: BackupRetentionPolicy? = null,
    val s3Enabled: Boolean = false,
    val s3DegradedReason: String? = null,
)

data class BackupVerificationResult(
    val id: String,
    val filename: String,
    val valid: Boolean,
    val checksumMatched: Boolean?,
    val computedSha256: String,
    val uncompressedSha256: String?,
    val quickCheckOk: Boolean,
    val quickCheckMessage: String,
    val schemaVersion: String?,
    val verifiedAtMs: Long,
    val durationMs: Long,
)

sealed interface BackupDownloadHandle {
    val id: String
    val filename: String
    val sizeBytes: Long?
    val sha256: String?
    val encrypted: Boolean

    data class LocalFile(
        override val id: String,
        override val filename: String,
        val path: Path,
        override val sizeBytes: Long,
        override val sha256: String?,
        override val encrypted: Boolean = false,
    ) : BackupDownloadHandle

    data class RemoteStream(
        override val id: String,
        override val filename: String,
        override val sizeBytes: Long?,
        override val sha256: String?,
        override val encrypted: Boolean,
        val downloadStream: S3DownloadStream,
    ) : BackupDownloadHandle
}
