package app.hononeko.miru.backup

import app.hononeko.miru.persistence.DatabaseDialect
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

data class BackupDownloadHandle(
    val id: String,
    val filename: String,
    val path: Path,
    val sizeBytes: Long,
    val sha256: String?,
)
