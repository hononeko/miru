package app.hononeko.miru.http

import app.hononeko.miru.backup.BackupRecord
import app.hononeko.miru.backup.BackupSystemStatus
import app.hononeko.miru.backup.BackupVerificationResult
import kotlinx.serialization.Serializable

@Serializable
data class CreateBackupRequest(
    val note: String? = null,
)

@Serializable
data class BackupRecordDto(
    val id: String,
    val filename: String,
    val trigger: String,
    val createdAtMs: Long,
    val compressedSizeBytes: Long,
    val uncompressedSizeBytes: Long? = null,
    val sha256: String? = null,
    val uncompressedSha256: String? = null,
    val schemaVersion: String? = null,
    val appVersion: String? = null,
    val verified: Boolean,
    val verifiedAtMs: Long? = null,
    val note: String? = null,
)

@Serializable
data class BackupOverviewResponse(
    val supported: Boolean,
    val dialect: String,
    val unsupportedReason: String? = null,
    val backupDir: String? = null,
    val usableSpaceBytes: Long? = null,
    val databaseSizeBytes: Long? = null,
    val totalBackupBytes: Long,
    val backupInProgress: Boolean,
    val backups: List<BackupRecordDto>,
)

@Serializable
data class BackupVerificationResponse(
    val id: String,
    val filename: String,
    val valid: Boolean,
    val checksumMatched: Boolean? = null,
    val computedSha256: String,
    val uncompressedSha256: String? = null,
    val quickCheckOk: Boolean,
    val quickCheckMessage: String,
    val schemaVersion: String? = null,
    val verifiedAtMs: Long,
    val durationMs: Long,
)

fun BackupRecord.toDto(): BackupRecordDto =
    BackupRecordDto(
        id = id,
        filename = filename,
        trigger = trigger.wireValue,
        createdAtMs = createdAtMs,
        compressedSizeBytes = compressedSizeBytes,
        uncompressedSizeBytes = uncompressedSizeBytes,
        sha256 = sha256,
        uncompressedSha256 = uncompressedSha256,
        schemaVersion = schemaVersion,
        appVersion = appVersion,
        verified = verified,
        verifiedAtMs = verifiedAtMs,
        note = note,
    )

fun BackupSystemStatus.toDto(): BackupOverviewResponse =
    BackupOverviewResponse(
        supported = supported,
        dialect = dialect.name.lowercase(),
        unsupportedReason = unsupportedReason,
        backupDir = backupDir,
        usableSpaceBytes = usableSpaceBytes,
        databaseSizeBytes = databaseSizeBytes,
        totalBackupBytes = totalBackupBytes,
        backupInProgress = backupInProgress,
        backups = backups.map { it.toDto() },
    )

fun BackupVerificationResult.toDto(): BackupVerificationResponse =
    BackupVerificationResponse(
        id = id,
        filename = filename,
        valid = valid,
        checksumMatched = checksumMatched,
        computedSha256 = computedSha256,
        uncompressedSha256 = uncompressedSha256,
        quickCheckOk = quickCheckOk,
        quickCheckMessage = quickCheckMessage,
        schemaVersion = schemaVersion,
        verifiedAtMs = verifiedAtMs,
        durationMs = durationMs,
    )
