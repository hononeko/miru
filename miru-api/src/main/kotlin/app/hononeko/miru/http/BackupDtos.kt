package app.hononeko.miru.http

import app.hononeko.miru.backup.BackupRecord
import app.hononeko.miru.backup.BackupRetentionPolicy
import app.hononeko.miru.backup.BackupS3ConfigView
import app.hononeko.miru.backup.BackupSystemStatus
import app.hononeko.miru.backup.BackupVerificationResult
import app.hononeko.miru.backup.S3ConnectionTestResult
import app.hononeko.miru.scheduler.ScheduledJobView
import kotlinx.serialization.Serializable

@Serializable
data class CreateBackupRequest(
    val note: String? = null,
)

@Serializable
data class UpdateBackupPolicyRequest(
    val enabled: Boolean? = null,
    val cronExpression: String? = null,
    val runOnStartup: Boolean? = null,
    val retentionCount: PatchField<Int?> = PatchField.Absent,
    val retentionDays: PatchField<Int?> = PatchField.Absent,
)

@Serializable
data class BackupScheduleDto(
    val enabled: Boolean,
    val cronExpression: String,
    val defaultCronExpression: String,
    val runOnStartup: Boolean,
    val defaultRunOnStartup: Boolean,
    val isRunning: Boolean,
    val nextRunAtMs: Long? = null,
    val lastRunAtMs: Long? = null,
    val lastStatus: String? = null,
    val lastDurationMs: Long? = null,
    val lastSummary: String? = null,
    val lastError: String? = null,
)

@Serializable
data class BackupRetentionDto(
    val retentionCount: Int,
    val defaultRetentionCount: Int,
    val retentionDays: Int,
    val defaultRetentionDays: Int,
    val countOverridden: Boolean = false,
    val daysOverridden: Boolean = false,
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
    val location: String = "local",
    val encrypted: Boolean = false,
    val s3Key: String? = null,
    val s3Error: String? = null,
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
    val schedule: BackupScheduleDto? = null,
    val retention: BackupRetentionDto? = null,
    val s3Enabled: Boolean = false,
    val s3DegradedReason: String? = null,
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

@Serializable
data class BackupS3ConfigResponse(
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
    val storageMode: String = "mirror",
    val clientEncryption: Boolean = false,
    val encryptionKeyConfigured: Boolean = false,
    val retentionCount: Int? = null,
    val retentionDays: Int? = null,
    val updatedAtMs: Long? = null,
)

@Serializable
data class UpsertBackupS3ConfigRequest(
    val enabled: Boolean = true,
    val endpoint: String,
    val region: String = "us-east-1",
    val bucket: String,
    val prefix: String? = null,
    val accessKeyId: String? = null,
    val secretAccessKey: String? = null,
    val forcePathStyle: Boolean = false,
    val storageMode: String = "mirror",
    val clientEncryption: Boolean = false,
    val retentionCount: Int? = null,
    val retentionDays: Int? = null,
)

@Serializable
data class TestBackupS3Request(
    val endpoint: String? = null,
    val region: String? = null,
    val bucket: String? = null,
    val prefix: String? = null,
    val accessKeyId: String? = null,
    val secretAccessKey: String? = null,
    val forcePathStyle: Boolean? = null,
)

@Serializable
data class BackupS3TestResponse(
    val ok: Boolean,
    val latencyMs: Long,
    val message: String,
    val hint: String? = null,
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
        location = location.wireValue,
        encrypted = encrypted,
        s3Key = s3Key,
        s3Error = s3Error,
    )

fun ScheduledJobView.toBackupScheduleDto(): BackupScheduleDto =
    BackupScheduleDto(
        enabled = enabled,
        cronExpression = cronExpression,
        defaultCronExpression = defaultCronExpression,
        runOnStartup = runOnStartup,
        defaultRunOnStartup = defaultRunOnStartup,
        isRunning = isRunning,
        nextRunAtMs = nextRunAtMs,
        lastRunAtMs = lastRunAtMs,
        lastStatus = lastStatus?.name,
        lastDurationMs = lastDurationMs,
        lastSummary = lastSummary,
        lastError = lastError,
    )

fun BackupRetentionPolicy.toDto(): BackupRetentionDto =
    BackupRetentionDto(
        retentionCount = retentionCount,
        defaultRetentionCount = defaultRetentionCount,
        retentionDays = retentionDays,
        defaultRetentionDays = defaultRetentionDays,
        countOverridden = countOverridden,
        daysOverridden = daysOverridden,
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
        schedule = schedule?.toBackupScheduleDto(),
        retention = retention?.toDto(),
        s3Enabled = s3Enabled,
        s3DegradedReason = s3DegradedReason,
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

fun BackupS3ConfigView.toDto(): BackupS3ConfigResponse =
    BackupS3ConfigResponse(
        configured = configured,
        enabled = enabled,
        envManaged = envManaged,
        endpoint = endpoint,
        region = region,
        bucket = bucket,
        prefix = prefix,
        accessKeyIdPreview = accessKeyIdPreview,
        hasCredentials = hasCredentials,
        forcePathStyle = forcePathStyle,
        storageMode = storageMode.wireValue,
        clientEncryption = clientEncryption,
        encryptionKeyConfigured = encryptionKeyConfigured,
        retentionCount = retentionCount,
        retentionDays = retentionDays,
        updatedAtMs = updatedAtMs,
    )

fun S3ConnectionTestResult.toDto(): BackupS3TestResponse =
    BackupS3TestResponse(
        ok = ok,
        latencyMs = latencyMs,
        message = message,
        hint = hint,
    )
