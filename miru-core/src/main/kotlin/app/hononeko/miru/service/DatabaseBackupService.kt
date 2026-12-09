package app.hononeko.miru.service

import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.backup.BackupArchiveCrypto
import app.hononeko.miru.backup.BackupDeleteScope
import app.hononeko.miru.backup.BackupDownloadHandle
import app.hononeko.miru.backup.BackupLocation
import app.hononeko.miru.backup.BackupMetadataSidecar
import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.backup.BackupPolicyUpdate
import app.hononeko.miru.backup.BackupRecord
import app.hononeko.miru.backup.BackupRetentionPolicy
import app.hononeko.miru.backup.BackupS3ConfigUpdate
import app.hononeko.miru.backup.BackupS3ConfigView
import app.hononeko.miru.backup.BackupS3Support
import app.hononeko.miru.backup.BackupS3TestRequest
import app.hononeko.miru.backup.BackupSystemStatus
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.backup.BackupVerificationResult
import app.hononeko.miru.backup.DatabaseBackupSnapshotPort
import app.hononeko.miru.backup.S3BackupClient
import app.hononeko.miru.backup.S3ConnectionTestResult
import app.hononeko.miru.backup.S3TargetSettings
import app.hononeko.miru.config.BackupConfig
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.BackupS3StorageMode
import app.hononeko.miru.persistence.model.BackupSettingsRecord
import app.hononeko.miru.persistence.repository.BackupS3ConfigRepository
import app.hononeko.miru.persistence.repository.BackupSettingsRepository
import app.hononeko.miru.scheduler.CronExpression
import app.hononeko.miru.scheduler.ScheduledJobService
import app.hononeko.miru.scheduler.ScheduledJobView
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import app.hononeko.miru.webhook.WebhookUrlSafety
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val STREAM_BUFFER_SIZE_BYTES = 64 * 1024
private const val DISK_HEADROOM_BYTES = 32L * 1024L * 1024L
private const val UNCOMPRESSED_ESTIMATE_MULTIPLIER = 5L
private const val NANOS_PER_MILLI = 1_000_000L
private const val MILLIS_PER_SECOND = 1_000L
private const val MILLIS_PER_DAY = 86_400_000L
private const val SHORT_ID_LENGTH = 8
private const val DISK_RETRY_AFTER_SECONDS = 60L
private const val ARCHIVE_SUFFIX = ".db.gz"
private const val ENCRYPTED_ARCHIVE_SUFFIX = ".db.gz.enc"
private const val SIDECAR_SUFFIX = ".meta.json"
private const val TEMP_PREFIX = ".tmp-"
private const val CONTENT_TYPE_GZIP = "application/gzip"
private const val CONTENT_TYPE_OCTET_STREAM = "application/octet-stream"
private const val CONTENT_TYPE_JSON = "application/json"

private val BACKUP_ID_REGEX = Regex("^[a-zA-Z0-9._-]+$")
private val UTC_COMPACT_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
private val OWNER_ONLY_FILE_PERMS = PosixFilePermissions.fromString("rw-------")

/**
 * Manages hot SQLite database backups: single-flight creation (`VACUUM INTO` -> `PRAGMA quick_check`
 * -> streaming gzip + SHA-256 -> atomic sidecar publish), filesystem inventory listing, on-demand
 * verification, streaming download preparation, and safe deletion.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class DatabaseBackupService(
    private val snapshotPort: DatabaseBackupSnapshotPort,
    private val backupDir: Path?,
    private val unsupportedReason: String? = snapshotPort.unsupportedReason,
    private val appVersion: String = "dev",
    private val backupConfig: BackupConfig = BackupConfig(),
    private val settingsRepository: BackupSettingsRepository? = null,
    private val s3ConfigRepository: BackupS3ConfigRepository? = null,
    private val s3Client: S3BackupClient? = null,
    private val encryptionKey: String? = null,
    private val webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    metricsListener: BackupMetricsListener = BackupMetricsListener.Noop,
    private val clock: () -> Long = System::currentTimeMillis,
    private val nanoClock: () -> Long = System::nanoTime,
    private val usableSpaceProvider: (Path) -> Long = { dir -> Files.getFileStore(dir).usableSpace },
    private val idGenerator: () -> String = { UUID.randomUUID().toString().replace("-", "").take(SHORT_ID_LENGTH) },
) {
    private val logger = LoggerFactory.getLogger(DatabaseBackupService::class.java)
    private val backupMutex = Mutex()
    private val metricsListenerRef = AtomicReference(metricsListener)

    private val effectiveArchiveEncryptionKey: String?
        get() =
            backupConfig.s3.encryptionKey?.trim()?.takeIf { it.isNotEmpty() }
                ?: encryptionKey?.trim()?.takeIf { it.isNotEmpty() }

    private val isArchiveEncryptionKeyConfigured: Boolean
        get() = (effectiveArchiveEncryptionKey?.length ?: 0) >= CredentialCrypto.MIN_KEY_LENGTH

    val isSupported: Boolean
        get() = snapshotPort.supported && backupDir != null

    val effectiveUnsupportedReason: String
        get() =
            unsupportedReason
                ?: snapshotPort.unsupportedReason
                ?: "Built-in database backups are not available for this configuration."

    fun attachMetricsListener(listener: BackupMetricsListener) {
        metricsListenerRef.set(listener)
        refreshStoredInventoryMetrics()
    }

    /**
     * Removes orphaned `.tmp-*` artifacts left behind by an abrupt crash or restart and seeds
     * stored backup gauges. Safe to invoke on startup regardless of dialect.
     */
    fun initializeOnStartup() {
        val dir = backupDir ?: return
        if (!snapshotPort.supported) return
        cleanupOrphanTempFiles(dir)
        refreshStoredInventoryMetrics()
    }

    suspend fun getOverview(scheduleView: ScheduledJobView? = null): Either<MiruError, BackupSystemStatus> =
        either {
            val dir = backupDir
            if (!isSupported || dir == null) {
                return@either BackupSystemStatus(
                    supported = false,
                    dialect = snapshotPort.dialect,
                    unsupportedReason = effectiveUnsupportedReason,
                    backupDir = null,
                    usableSpaceBytes = null,
                    databaseSizeBytes = null,
                    totalBackupBytes = 0L,
                    backupInProgress = false,
                    backups = emptyList(),
                    schedule = null,
                    retention = null,
                    s3Enabled = false,
                    s3DegradedReason = null,
                )
            }
            val localBackups = listBackupsInternal(dir).bind()
            val dbSize = snapshotPort.measureDatabaseBytes().getOrNull()
            val usableSpace = readUsableSpace(dir).getOrNull()
            val localTotalBytes = localBackups.sumOf { it.compressedSizeBytes }
            val retention = resolveEffectiveRetentionPolicy().bind()
            metricsListenerRef.get().onStoredInventoryUpdated(localBackups.size, localTotalBytes)

            val activeS3Target = resolveActiveS3Target()
            var s3Enabled = false
            var s3DegradedReason: String? = null
            val mergedBackups =
                activeS3Target.fold(
                    ifLeft = { err ->
                        s3Enabled = true
                        s3DegradedReason = WebhookUrlSafety.sanitizeErrorMessage(err.message)
                        localBackups
                    },
                    ifRight = { target ->
                        if (target != null && s3Client != null) {
                            s3Enabled = true
                            s3Client.listBackups(target).fold(
                                ifLeft = { err ->
                                    s3DegradedReason = WebhookUrlSafety.sanitizeErrorMessage(err.message)
                                    logger.warn("Failed to list S3 backups (serving local inventory): {}", s3DegradedReason)
                                    localBackups
                                },
                                ifRight = { s3Objects ->
                                    BackupS3Support.mergeInventories(localBackups, s3Objects)
                                },
                            )
                        } else {
                            localBackups
                        }
                    },
                )

            BackupSystemStatus(
                supported = true,
                dialect = snapshotPort.dialect,
                unsupportedReason = null,
                backupDir = dir.toAbsolutePath().normalize().toString(),
                usableSpaceBytes = usableSpace,
                databaseSizeBytes = dbSize,
                totalBackupBytes = localTotalBytes,
                backupInProgress = backupMutex.isLocked,
                backups = mergedBackups,
                schedule = scheduleView,
                retention = retention,
                s3Enabled = s3Enabled,
                s3DegradedReason = s3DegradedReason,
            )
        }

    suspend fun getS3Config(): Either<MiruError, BackupS3ConfigView> =
        either {
            if (backupConfig.s3.isEnvManaged) {
                return@either BackupS3Support.buildEnvManagedView(backupConfig.s3, isArchiveEncryptionKeyConfigured)
            }
            val stored = s3ConfigRepository?.get()?.bind()
            BackupS3Support.buildStoredView(stored, encryptionKey, isArchiveEncryptionKeyConfigured)
        }

    suspend fun saveS3Config(update: BackupS3ConfigUpdate): Either<MiruError, BackupS3ConfigView> =
        either {
            requireSupportedDir().map {}.bind()
            ensure(!backupConfig.s3.isEnvManaged) {
                MiruError.Conflict(
                    "S3 backup target is managed via environment variables and cannot be modified from the Admin UI",
                )
            }
            val repo =
                s3ConfigRepository
                    ?: raise(MiruError.InternalError("S3 backup configuration storage is unavailable"))
            val existing = repo.get().bind()
            val encryptedRecord =
                BackupS3Support
                    .validateAndEncryptRecord(
                        update = update,
                        existing = existing,
                        dbEncryptionKey = encryptionKey,
                        archiveEncryptionKeyConfigured = isArchiveEncryptionKeyConfigured,
                        nowMs = clock(),
                    ).bind()
            repo.upsert(encryptedRecord).map {}.bind()
            BackupS3Support.buildStoredView(encryptedRecord, encryptionKey, isArchiveEncryptionKeyConfigured)
        }

    suspend fun deleteS3Config(): Either<MiruError, Unit> =
        either {
            requireSupportedDir().map {}.bind()
            ensure(!backupConfig.s3.isEnvManaged) {
                MiruError.Conflict(
                    "S3 backup target is managed via environment variables and cannot be removed from the Admin UI",
                )
            }
            s3ConfigRepository?.delete()?.map {}?.bind() ?: Unit
        }

    suspend fun testS3Connection(draft: BackupS3TestRequest? = null): Either<MiruError, S3ConnectionTestResult> =
        either {
            requireSupportedDir().map {}.bind()
            val client = s3Client ?: raise(MiruError.InternalError("S3 backup client is not configured"))
            val fallback = resolveAnyConfiguredS3Target().getOrNull()
            val target = BackupS3Support.buildTestTarget(draft, fallback).bind()
            client.testConnection(target).bind()
        }

    suspend fun uploadBackupToS3(id: String): Either<MiruError, BackupRecord> =
        either {
            val dir = requireSupportedDir().bind()
            val archivePath = resolveArchivePath(dir, id).bind()
            ensure(Files.isRegularFile(archivePath)) {
                MiruError.NotFound(resource = "Backup", id = id)
            }
            val target =
                resolveActiveS3Target().bind()
                    ?: raise(MiruError.Conflict("S3 backup target is not enabled"))
            val client = s3Client ?: raise(MiruError.InternalError("S3 backup client is not configured"))
            ensure(backupMutex.tryLock()) {
                MiruError.Conflict("A database backup operation is already in progress")
            }
            try {
                val localRecord =
                    hydrateBackupRecord(dir, archivePath)
                        ?: raise(MiruError.NotFound(resource = "Backup", id = id))
                val uploadOutcome =
                    performS3Upload(
                        dir = dir,
                        localArchivePath = archivePath,
                        record = localRecord,
                        target = target,
                        client = client,
                        trigger = BackupTrigger.MANUAL,
                    )
                val uploaded = uploadOutcome.bind()
                refreshStoredInventoryMetrics()
                uploaded
            } finally {
                backupMutex.unlock()
            }
        }

    suspend fun createBackup(
        trigger: BackupTrigger = BackupTrigger.MANUAL,
        note: String? = null,
    ): Either<MiruError, BackupRecord> =
        executeLockedBackup(trigger = trigger, note = note, pruneAfterSuccess = false).map { it.record }

    /**
     * Executes an automatic scheduled backup and, strictly after the new archive passes
     * `PRAGMA quick_check` and is atomically published, prunes eligible older `SCHEDULED` backups
     * according to the effective retention policy (never touching `MANUAL` backups and always
     * keeping at least the newest successful scheduled backup).
     */
    suspend fun runScheduledBackup(): Either<MiruError, String> =
        executeLockedBackup(trigger = BackupTrigger.SCHEDULED, note = null, pruneAfterSuccess = true).map { result ->
            val sizeLabel = formatBytes(result.record.compressedSizeBytes)
            val suffixParts = mutableListOf<String>()
            if (result.record.s3Key != null) {
                suffixParts += if (result.record.encrypted) "uploaded to S3 (encrypted)" else "uploaded to S3"
            } else if (result.record.s3Error != null) {
                suffixParts += "S3 upload failed"
            }
            if (result.localPrunedCount > 0) {
                val noun = if (result.localPrunedCount == 1) "backup" else "backups"
                suffixParts += "pruned ${result.localPrunedCount} old $noun"
            }
            if (result.s3PrunedCount > 0) {
                val noun = if (result.s3PrunedCount == 1) "backup" else "backups"
                suffixParts += "pruned ${result.s3PrunedCount} old S3 $noun"
            }
            val base = "Created ${result.record.filename} ($sizeLabel, verified)"
            if (suffixParts.isEmpty()) base else "$base; ${suffixParts.joinToString("; ")}"
        }

    @Suppress("CyclomaticComplexMethod")
    suspend fun updatePolicy(
        update: BackupPolicyUpdate,
        scheduledJobService: ScheduledJobService? = null,
        actor: String = "admin",
        scheduledJobId: String = DATABASE_BACKUP_JOB_ID,
    ): Either<MiruError, BackupSystemStatus> =
        either {
            requireSupportedDir().map {}.bind()
            val existingSettings = settingsRepository?.get()?.bind()
            val currentSchedule =
                scheduledJobService
                    ?.listJobs()
                    ?.bind()
                    ?.firstOrNull { it.id == scheduledJobId }

            val fieldErrors = linkedMapOf<String, String>()
            if (update.cronExpression != null && update.cronExpression.trim().isNotEmpty()) {
                if (CronExpression.parse(update.cronExpression.trim()).isLeft()) {
                    fieldErrors["cronExpression"] = "must be a valid 5-field UTC cron expression"
                }
            }

            val nextOverrideCount =
                if (update.updateRetentionCount) update.retentionCount else existingSettings?.retentionCount
            val nextOverrideDays =
                if (update.updateRetentionDays) update.retentionDays else existingSettings?.retentionDays

            if (nextOverrideCount != null &&
                nextOverrideCount !in BackupConfig.MIN_RETENTION_COUNT..BackupConfig.MAX_RETENTION_COUNT
            ) {
                fieldErrors["retentionCount"] =
                    "must be between ${BackupConfig.MIN_RETENTION_COUNT} and ${BackupConfig.MAX_RETENTION_COUNT}"
            }
            if (nextOverrideDays != null &&
                nextOverrideDays !in BackupConfig.MIN_RETENTION_DAYS..BackupConfig.MAX_RETENTION_DAYS
            ) {
                fieldErrors["retentionDays"] =
                    "must be between ${BackupConfig.MIN_RETENTION_DAYS} and ${BackupConfig.MAX_RETENTION_DAYS}"
            }

            val effectiveEnabled = update.enabled ?: currentSchedule?.enabled ?: backupConfig.autoEnabled
            val effectiveCount = nextOverrideCount ?: backupConfig.retentionCount
            val effectiveDays = nextOverrideDays ?: backupConfig.retentionDays
            if (effectiveEnabled && effectiveCount == 0 && effectiveDays == 0) {
                fieldErrors["retentionCount"] =
                    "at least one retention limit (count or days) must be >= 1 when automatic backups are enabled"
            }

            ensure(fieldErrors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid backup policy configuration",
                    fieldErrors = fieldErrors,
                )
            }

            if ((update.updateRetentionCount || update.updateRetentionDays) && settingsRepository != null) {
                settingsRepository
                    .upsert(
                        BackupSettingsRecord(
                            retentionCount = nextOverrideCount,
                            retentionDays = nextOverrideDays,
                            updatedAtMs = clock(),
                        ),
                    ).map {}
                    .bind()
            }

            val hasScheduleChanges =
                update.enabled != null || update.cronExpression != null || update.runOnStartup != null
            val updatedSchedule =
                if (scheduledJobService != null && hasScheduleChanges) {
                    scheduledJobService
                        .updateJob(
                            jobId = scheduledJobId,
                            enabled = update.enabled,
                            cronExpression = update.cronExpression,
                            runOnStartup = update.runOnStartup,
                            actor = actor,
                        ).bind()
                } else {
                    currentSchedule
                }

            getOverview(scheduleView = updatedSchedule).bind()
        }

    suspend fun resolveEffectiveRetentionPolicy(): Either<MiruError, BackupRetentionPolicy> =
        either {
            val stored = settingsRepository?.get()?.bind()
            val effectiveCount = stored?.retentionCount ?: backupConfig.retentionCount
            val effectiveDays = stored?.retentionDays ?: backupConfig.retentionDays
            BackupRetentionPolicy(
                retentionCount = effectiveCount,
                defaultRetentionCount = backupConfig.retentionCount,
                retentionDays = effectiveDays,
                defaultRetentionDays = backupConfig.retentionDays,
                countOverridden = stored?.retentionCount != null,
                daysOverridden = stored?.retentionDays != null,
            )
        }

    internal suspend fun pruneScheduledBackups(
        dir: Path,
        nowMs: Long,
        policy: BackupRetentionPolicy,
    ): Int {
        if (policy.retentionCount <= 0 && policy.retentionDays <= 0) return 0
        val backups = listBackupsInternal(dir).getOrNull() ?: return 0
        val scheduledNewestFirst = backups.filter { it.trigger == BackupTrigger.SCHEDULED }
        if (scheduledNewestFirst.size <= 1) return 0

        val maxAgeMs =
            if (policy.retentionDays > 0) {
                policy.retentionDays.toLong() * MILLIS_PER_DAY
            } else {
                null
            }

        var pruned = 0
        // Index 0 is ALWAYS preserved as the safety floor (newest successful scheduled backup).
        for (idx in 1 until scheduledNewestFirst.size) {
            val candidate = scheduledNewestFirst[idx]
            val exceedsCount = policy.retentionCount > 0 && idx >= policy.retentionCount
            val exceedsAge = maxAgeMs != null && (nowMs - candidate.createdAtMs) > maxAgeMs
            if (!exceedsCount && !exceedsAge) continue

            val deleted = deleteBackupBestEffort(dir, candidate.id)
            if (deleted) {
                pruned++
            }
        }
        return pruned
    }

    @Suppress("LongMethod")
    private suspend fun executeLockedBackup(
        trigger: BackupTrigger,
        note: String?,
        pruneAfterSuccess: Boolean,
    ): Either<MiruError, ExecutedBackupResult> =
        either {
            val normalizedNote = validateNote(note).bind()
            val dir = requireSupportedDir().bind()
            ensure(backupMutex.tryLock()) {
                MiruError.Conflict("A database backup is already in progress")
            }
            val startNanos = nanoClock()
            try {
                cleanupOrphanTempFiles(dir)
                val outcome =
                    executeBackupPipeline(
                        dir = dir,
                        trigger = trigger,
                        note = normalizedNote,
                    )
                val localElapsedNanos = (nanoClock() - startNanos).coerceAtLeast(0L)
                val localElapsedMs = localElapsedNanos / NANOS_PER_MILLI
                outcome.fold(
                    ifLeft = { error ->
                        metricsListenerRef.get().onBackupFailed(trigger, localElapsedNanos)
                        emitBackupFailed(trigger, error.message, localElapsedMs)
                        raise(error)
                    },
                    ifRight = { localRecord ->
                        var finalRecord = localRecord
                        var s3UploadedTarget: S3TargetSettings? = null
                        val s3TargetEither = resolveActiveS3Target()
                        val client = s3Client
                        if (client != null) {
                            s3TargetEither.fold(
                                ifLeft = { err ->
                                    val sanitized = WebhookUrlSafety.sanitizeErrorMessage(err.message)
                                    metricsListenerRef.get().onS3UploadFailed(trigger, 0L)
                                    finalRecord = recordS3ErrorOnLocalSidecar(dir, localRecord, sanitized)
                                    emitBackupFailed(trigger, "S3 upload skipped: $sanitized", localElapsedMs)
                                },
                                ifRight = { target ->
                                    if (target != null) {
                                        val localArchive = dir.resolve(localRecord.filename)
                                        val uploadOutcome =
                                            performS3Upload(
                                                dir = dir,
                                                localArchivePath = localArchive,
                                                record = localRecord,
                                                target = target,
                                                client = client,
                                                trigger = trigger,
                                            )
                                        uploadOutcome.fold(
                                            ifLeft = { s3Err ->
                                                val sanitized = WebhookUrlSafety.sanitizeErrorMessage(s3Err.message)
                                                finalRecord = recordS3ErrorOnLocalSidecar(dir, localRecord, sanitized)
                                                val totalMs = ((nanoClock() - startNanos).coerceAtLeast(0L)) / NANOS_PER_MILLI
                                                emitBackupFailed(
                                                    trigger,
                                                    "S3 upload failed (local backup preserved): $sanitized",
                                                    totalMs,
                                                )
                                                if (target.storageMode == BackupS3StorageMode.UPLOAD_ONLY) {
                                                    metricsListenerRef.get().onBackupFailed(
                                                        trigger,
                                                        (nanoClock() - startNanos).coerceAtLeast(0L),
                                                    )
                                                    refreshStoredInventoryMetrics()
                                                    raise(s3Err)
                                                }
                                            },
                                            ifRight = { uploaded ->
                                                finalRecord = uploaded
                                                s3UploadedTarget = target
                                            },
                                        )
                                    }
                                },
                            )
                        }

                        val totalElapsedNanos = (nanoClock() - startNanos).coerceAtLeast(0L)
                        val totalElapsedMs = totalElapsedNanos / NANOS_PER_MILLI
                        val policy = if (pruneAfterSuccess && finalRecord.verified) resolveEffectiveRetentionPolicy().getOrNull() else null
                        val localPrunedCount =
                            if (policy != null && finalRecord.location != BackupLocation.S3) {
                                pruneScheduledBackups(dir = dir, nowMs = finalRecord.createdAtMs, policy = policy)
                            } else {
                                0
                            }
                        if (localPrunedCount > 0) {
                            metricsListenerRef.get().onBackupsPruned(localPrunedCount)
                        }

                        val uploadedTarget = s3UploadedTarget
                        val s3PrunedCount =
                            if (policy != null && uploadedTarget != null && client != null) {
                                pruneS3ScheduledBackups(
                                    target = uploadedTarget,
                                    client = client,
                                    nowMs = finalRecord.createdAtMs,
                                    localPolicy = policy,
                                )
                            } else {
                                0
                            }
                        if (s3PrunedCount > 0) {
                            metricsListenerRef.get().onS3BackupsPruned(s3PrunedCount)
                        }

                        val completedAtSec = finalRecord.createdAtMs / MILLIS_PER_SECOND
                        metricsListenerRef.get().onBackupCompleted(
                            trigger = trigger,
                            durationNanos = totalElapsedNanos,
                            compressedSizeBytes = finalRecord.compressedSizeBytes,
                            completedAtEpochSeconds = completedAtSec,
                        )
                        refreshStoredInventoryMetrics()
                        emitBackupCompleted(
                            record = finalRecord,
                            durationMs = totalElapsedMs,
                            prunedCount = localPrunedCount,
                            s3PrunedCount = if (s3UploadedTarget != null) s3PrunedCount else null,
                        )
                        ExecutedBackupResult(
                            record = finalRecord,
                            localPrunedCount = localPrunedCount,
                            s3PrunedCount = s3PrunedCount,
                        )
                    },
                )
            } finally {
                backupMutex.unlock()
            }
        }

    @Suppress("LongParameterList", "LongMethod")
    private suspend fun performS3Upload(
        dir: Path,
        localArchivePath: Path,
        record: BackupRecord,
        target: S3TargetSettings,
        client: S3BackupClient,
        trigger: BackupTrigger,
    ): Either<MiruError, BackupRecord> {
        val uploadStartNanos = nanoClock()
        val archiveKey = BackupS3Support.archiveKeyForBackup(target.prefix, record.id, target.clientEncryption)
        val sidecarKey = BackupS3Support.sidecarKeyForBackup(target.prefix, record.id)
        val tempEncryptedPath =
            if (target.clientEncryption) {
                dir.resolve("${TEMP_PREFIX}${record.id}-${idGenerator()}$ENCRYPTED_ARCHIVE_SUFFIX")
            } else {
                null
            }

        val result =
            either {
                try {
                    val uploadPath: Path
                    val uploadSha256: String
                    val uploadContentType: String
                    val remoteFilename: String
                    if (tempEncryptedPath != null) {
                        val encStats =
                            BackupArchiveCrypto
                                .encryptFile(
                                    inputPath = localArchivePath,
                                    outputPath = tempEncryptedPath,
                                    masterKey = effectiveArchiveEncryptionKey,
                                ).bind()
                        uploadPath = tempEncryptedPath
                        uploadSha256 = encStats.encryptedSha256
                        uploadContentType = CONTENT_TYPE_OCTET_STREAM
                        remoteFilename = "${record.id}$ENCRYPTED_ARCHIVE_SUFFIX"
                    } else {
                        uploadPath = localArchivePath
                        uploadSha256 = record.sha256.orEmpty()
                        uploadContentType = CONTENT_TYPE_GZIP
                        remoteFilename = "${record.id}$ARCHIVE_SUFFIX"
                    }

                    client
                        .uploadFile(
                            target = target,
                            key = archiveKey,
                            filePath = uploadPath,
                            contentType = uploadContentType,
                            sha256Hex = uploadSha256,
                        ).bind()

                    val updatedSidecar =
                        BackupMetadataSidecar(
                            id = record.id,
                            filename = record.filename,
                            trigger = record.trigger,
                            createdAtMs = record.createdAtMs,
                            compressedSizeBytes = record.compressedSizeBytes,
                            uncompressedSizeBytes = record.uncompressedSizeBytes,
                            sha256 = record.sha256,
                            uncompressedSha256 = record.uncompressedSha256,
                            schemaVersion = record.schemaVersion,
                            appVersion = record.appVersion,
                            verified = record.verified,
                            verifiedAtMs = record.verifiedAtMs,
                            note = record.note,
                            encrypted = target.clientEncryption,
                            s3Key = archiveKey,
                            s3Error = null,
                        )
                    val sidecarBytes =
                        MiruJson
                            .encodeToString(BackupMetadataSidecar.serializer(), updatedSidecar)
                            .toByteArray(StandardCharsets.UTF_8)
                    client.uploadBytes(target, sidecarKey, sidecarBytes, CONTENT_TYPE_JSON).onLeft { err ->
                        logger.warn("Best-effort S3 sidecar upload failed for '{}': {}", sidecarKey, err.message)
                    }

                    if (target.storageMode == BackupS3StorageMode.UPLOAD_ONLY) {
                        deleteBackupBestEffort(dir, record.id)
                        record.copy(
                            filename = remoteFilename,
                            location = BackupLocation.S3,
                            encrypted = target.clientEncryption,
                            s3Key = archiveKey,
                            s3Error = null,
                        )
                    } else {
                        writeSidecarAtomically(dir, record.id, updatedSidecar).onLeft { err ->
                            logger.warn("Failed to update local backup sidecar with S3 key for '{}': {}", record.id, err.message)
                        }
                        record.copy(
                            location = BackupLocation.BOTH,
                            encrypted = target.clientEncryption,
                            s3Key = archiveKey,
                            s3Error = null,
                        )
                    }
                } finally {
                    tempEncryptedPath?.let { deleteQuietly(it) }
                }
            }

        val elapsedNanos = (nanoClock() - uploadStartNanos).coerceAtLeast(0L)
        result.fold(
            ifLeft = { metricsListenerRef.get().onS3UploadFailed(trigger, elapsedNanos) },
            ifRight = { metricsListenerRef.get().onS3UploadCompleted(trigger, elapsedNanos) },
        )
        return result
    }

    private suspend fun recordS3ErrorOnLocalSidecar(
        dir: Path,
        record: BackupRecord,
        sanitizedError: String,
    ): BackupRecord {
        val updatedSidecar =
            BackupMetadataSidecar(
                id = record.id,
                filename = record.filename,
                trigger = record.trigger,
                createdAtMs = record.createdAtMs,
                compressedSizeBytes = record.compressedSizeBytes,
                uncompressedSizeBytes = record.uncompressedSizeBytes,
                sha256 = record.sha256,
                uncompressedSha256 = record.uncompressedSha256,
                schemaVersion = record.schemaVersion,
                appVersion = record.appVersion,
                verified = record.verified,
                verifiedAtMs = record.verifiedAtMs,
                note = record.note,
                encrypted = record.encrypted,
                s3Key = record.s3Key,
                s3Error = sanitizedError,
            )
        writeSidecarAtomically(dir, record.id, updatedSidecar).onLeft { err ->
            logger.warn("Failed to record S3 error on local sidecar for '{}': {}", record.id, err.message)
        }
        return record.copy(s3Error = sanitizedError)
    }

    private suspend fun pruneS3ScheduledBackups(
        target: S3TargetSettings,
        client: S3BackupClient,
        nowMs: Long,
        localPolicy: BackupRetentionPolicy,
    ): Int {
        val retentionCount = target.retentionCount ?: localPolicy.retentionCount
        val retentionDays = target.retentionDays ?: localPolicy.retentionDays
        val listed = client.listBackups(target).getOrNull() ?: return 0
        val candidates = BackupS3Support.selectS3PruneCandidates(listed, nowMs, retentionCount, retentionDays)
        var pruned = 0
        for (candidate in candidates) {
            client.deleteBackup(target, candidate.key).fold(
                ifLeft = { err ->
                    logger.warn("Failed to prune old scheduled S3 backup '{}': {}", candidate.key, err.message)
                },
                ifRight = { pruned += 1 },
            )
        }
        return pruned
    }

    private suspend fun resolveActiveS3Target(): Either<MiruError, S3TargetSettings?> =
        either {
            if (backupConfig.s3.isEnvManaged) {
                return@either BackupS3Support.resolveEnvManagedTarget(backupConfig.s3)
            }
            val stored = s3ConfigRepository?.get()?.bind() ?: return@either null
            if (!stored.enabled) return@either null
            BackupS3Support.decryptStoredTarget(stored, encryptionKey).bind()
        }

    private suspend fun resolveAnyConfiguredS3Target(): Either<MiruError, S3TargetSettings?> =
        either {
            if (backupConfig.s3.isEnvManaged) {
                val s3 = backupConfig.s3
                val endpoint = s3.endpoint?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
                val bucket = s3.bucket?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
                val accessKeyId = s3.accessKeyId?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
                val secretAccessKey = s3.secretAccessKey?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
                return@either S3TargetSettings(
                    enabled = s3.enabled,
                    envManaged = true,
                    endpoint = endpoint,
                    region = s3.region,
                    bucket = bucket,
                    prefix = s3.prefix,
                    accessKeyId = accessKeyId,
                    secretAccessKey = secretAccessKey,
                    forcePathStyle = s3.forcePathStyle,
                    storageMode = s3.storageMode,
                    clientEncryption = s3.clientEncryption,
                    retentionCount = s3.retentionCount,
                    retentionDays = s3.retentionDays,
                )
            }
            val stored = s3ConfigRepository?.get()?.bind() ?: return@either null
            BackupS3Support.decryptStoredTarget(stored, encryptionKey).bind()
        }

    private suspend fun deleteBackupBestEffort(
        dir: Path,
        id: String,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val archivePath = resolveArchivePath(dir, id).getOrNull() ?: return@withContext false
            val sidecarPath = resolveSidecarPath(dir, id).getOrNull()
            Either
                .catch {
                    val deleted = Files.deleteIfExists(archivePath)
                    if (sidecarPath != null && !Files.isSymbolicLink(sidecarPath)) {
                        Files.deleteIfExists(sidecarPath)
                    }
                    deleted
                }.onLeft { ex ->
                    logger.warn("Failed to prune old scheduled backup '{}': {}", id, ex.message)
                }.getOrNull() == true
        }

    suspend fun verifyBackup(id: String): Either<MiruError, BackupVerificationResult> =
        either {
            val dir = requireSupportedDir().bind()
            val archivePath = resolveArchivePath(dir, id).bind()
            ensure(Files.isRegularFile(archivePath)) {
                MiruError.NotFound(resource = "Backup", id = id)
            }
            val sidecarPath = resolveSidecarPath(dir, id).bind()
            val existingSidecar = readSidecarOrNull(sidecarPath)
            val compressedSize =
                Either
                    .catch { Files.size(archivePath) }
                    .mapLeft { ex -> ioError("backup_stat", ex) }
                    .bind()

            val estimatedUncompressed =
                existingSidecar?.uncompressedSizeBytes
                    ?: (compressedSize.coerceAtLeast(1L) * UNCOMPRESSED_ESTIMATE_MULTIPLIER)
            ensureDiskSpace(dir, estimatedUncompressed).bind()

            val startNanos = nanoClock()
            val tempDb = dir.resolve("${TEMP_PREFIX}verify-${idGenerator()}.db")
            try {
                val (computedSha256, uncompressedSha256) = gunzipToTempFile(archivePath, tempDb).bind()
                val snapshotCheck = snapshotPort.verifySnapshot(tempDb).bind()
                val checksumMatched = existingSidecar?.sha256?.let { it.equals(computedSha256, ignoreCase = true) }
                val valid = (checksumMatched != false) && snapshotCheck.quickCheckOk
                val verifiedAtMs = clock()
                val durationMs = ((nanoClock() - startNanos).coerceAtLeast(0L)) / NANOS_PER_MILLI

                val updatedSidecar =
                    BackupMetadataSidecar(
                        id = id,
                        filename = "$id$ARCHIVE_SUFFIX",
                        trigger = existingSidecar?.trigger ?: BackupTrigger.fromFilenameMarker("$id$ARCHIVE_SUFFIX"),
                        createdAtMs = existingSidecar?.createdAtMs ?: readLastModifiedMs(archivePath, verifiedAtMs),
                        compressedSizeBytes = compressedSize,
                        uncompressedSizeBytes = snapshotCheck.uncompressedSizeBytes,
                        sha256 = existingSidecar?.sha256 ?: computedSha256,
                        uncompressedSha256 = existingSidecar?.uncompressedSha256 ?: uncompressedSha256,
                        schemaVersion = snapshotCheck.schemaVersion ?: existingSidecar?.schemaVersion,
                        appVersion = existingSidecar?.appVersion,
                        verified = valid,
                        verifiedAtMs = verifiedAtMs,
                        note = existingSidecar?.note,
                        encrypted = existingSidecar?.encrypted ?: false,
                        s3Key = existingSidecar?.s3Key,
                        s3Error = existingSidecar?.s3Error,
                    )
                writeSidecarAtomically(dir, id, updatedSidecar).bind()

                BackupVerificationResult(
                    id = id,
                    filename = "$id$ARCHIVE_SUFFIX",
                    valid = valid,
                    checksumMatched = checksumMatched,
                    computedSha256 = computedSha256,
                    uncompressedSha256 = uncompressedSha256,
                    quickCheckOk = snapshotCheck.quickCheckOk,
                    quickCheckMessage = snapshotCheck.quickCheckMessage,
                    schemaVersion = snapshotCheck.schemaVersion ?: existingSidecar?.schemaVersion,
                    verifiedAtMs = verifiedAtMs,
                    durationMs = durationMs,
                )
            } finally {
                deleteQuietly(tempDb)
            }
        }

    @Suppress("CyclomaticComplexMethod")
    suspend fun prepareDownload(
        id: String,
        location: String? = null,
    ): Either<MiruError, BackupDownloadHandle> =
        either {
            val dir = requireSupportedDir().bind()
            val normalizedLocation = location?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "auto"
            ensure(normalizedLocation in setOf("auto", "local", "s3")) {
                MiruError.ValidationError(
                    message = "Invalid download location",
                    fieldErrors = mapOf("location" to "must be 'local' or 's3'"),
                )
            }
            val archivePath = resolveArchivePath(dir, id).bind()
            val hasLocal = withContext(Dispatchers.IO) { Files.isRegularFile(archivePath) }

            if (normalizedLocation == "local" || (normalizedLocation == "auto" && hasLocal)) {
                ensure(hasLocal) {
                    MiruError.NotFound(resource = "Backup", id = id)
                }
                val sidecarPath = resolveSidecarPath(dir, id).bind()
                val sidecar = withContext(Dispatchers.IO) { readSidecarOrNull(sidecarPath) }
                val sizeBytes =
                    withContext(Dispatchers.IO) {
                        Either
                            .catch { Files.size(archivePath) }
                            .mapLeft { ex -> ioError("backup_download_stat", ex) }
                    }.bind()
                return@either BackupDownloadHandle.LocalFile(
                    id = id,
                    filename = "$id$ARCHIVE_SUFFIX",
                    path = archivePath,
                    sizeBytes = sizeBytes,
                    sha256 = sidecar?.sha256,
                )
            }

            val target =
                resolveActiveS3Target().bind()
                    ?: raise(MiruError.NotFound(resource = "Backup", id = id))
            val client = s3Client ?: raise(MiruError.NotFound(resource = "Backup", id = id))
            val s3Object =
                findS3ObjectByBackupId(target, client, id).bind()
                    ?: raise(MiruError.NotFound(resource = "Backup", id = id))
            val stream = client.openDownloadStream(target, s3Object.key).bind()
            BackupDownloadHandle.RemoteStream(
                id = id,
                filename = s3Object.filename,
                sizeBytes = stream.sizeBytes ?: s3Object.sizeBytes,
                sha256 = null,
                encrypted = s3Object.encrypted,
                downloadStream = stream,
            )
        }

    @Suppress("CyclomaticComplexMethod")
    suspend fun deleteBackup(
        id: String,
        scope: BackupDeleteScope = BackupDeleteScope.ALL,
    ): Either<MiruError, Unit> =
        either {
            val dir = requireSupportedDir().bind()
            val archivePath = resolveArchivePath(dir, id).bind()
            val sidecarPath = resolveSidecarPath(dir, id).bind()
            val hasLocal = withContext(Dispatchers.IO) { Files.isRegularFile(archivePath) }

            var deletedLocal = false
            var deletedS3 = false

            if (scope == BackupDeleteScope.LOCAL || scope == BackupDeleteScope.ALL) {
                if (hasLocal) {
                    withContext(Dispatchers.IO) {
                        Either
                            .catch {
                                Files.deleteIfExists(archivePath)
                                if (!Files.isSymbolicLink(sidecarPath)) {
                                    Files.deleteIfExists(sidecarPath)
                                }
                                Unit
                            }.mapLeft { ex -> ioError("backup_delete", ex) }
                    }.bind()
                    deletedLocal = true
                } else if (scope == BackupDeleteScope.LOCAL) {
                    raise(MiruError.NotFound(resource = "Backup", id = id))
                }
            }

            if (scope == BackupDeleteScope.S3 || scope == BackupDeleteScope.ALL) {
                val target = resolveActiveS3Target().bind()
                val client = s3Client
                if (target != null && client != null) {
                    val s3Obj = findS3ObjectByBackupId(target, client, id).bind()
                    if (s3Obj != null) {
                        client.deleteBackup(target, s3Obj.key).bind()
                        deletedS3 = true
                        if (scope == BackupDeleteScope.S3 && hasLocal) {
                            clearS3KeyFromLocalSidecar(dir, id)
                        }
                    } else if (scope == BackupDeleteScope.S3) {
                        raise(MiruError.NotFound(resource = "Backup", id = id))
                    }
                } else if (scope == BackupDeleteScope.S3) {
                    raise(MiruError.NotFound(resource = "Backup", id = id))
                }
            }

            ensure(deletedLocal || deletedS3) {
                MiruError.NotFound(resource = "Backup", id = id)
            }
            if (deletedLocal) {
                refreshStoredInventoryMetrics()
            }
        }

    private suspend fun findS3ObjectByBackupId(
        target: S3TargetSettings,
        client: S3BackupClient,
        id: String,
    ): Either<MiruError, app.hononeko.miru.backup.S3BackupObject?> =
        client.listBackups(target).map { objects ->
            objects.firstOrNull { BackupS3Support.backupIdFromS3Filename(it.filename) == id }
        }

    private suspend fun clearS3KeyFromLocalSidecar(
        dir: Path,
        id: String,
    ) {
        val sidecarPath = resolveSidecarPath(dir, id).getOrNull() ?: return
        val existing = withContext(Dispatchers.IO) { readSidecarOrNull(sidecarPath) } ?: return
        writeSidecarAtomically(
            dir,
            id,
            existing.copy(s3Key = null, encrypted = false, s3Error = null),
        ).fold(ifLeft = {}, ifRight = {})
    }

    private suspend fun executeBackupPipeline(
        dir: Path,
        trigger: BackupTrigger,
        note: String?,
    ): Either<MiruError, BackupRecord> =
        either {
            val sourceBytes = snapshotPort.measureDatabaseBytes().bind()
            val requiredBytes = requiredDiskBytesForBackup(sourceBytes)
            ensureDiskSpace(dir, requiredBytes).bind()

            val createdAtMs = clock()
            val timestampPart = UTC_COMPACT_FORMATTER.format(Instant.ofEpochMilli(createdAtMs))
            val backupId = "miru-backup-$timestampPart-${trigger.wireValue}-${idGenerator()}"
            val filename = "$backupId$ARCHIVE_SUFFIX"

            val tmpDb = dir.resolve("$TEMP_PREFIX$backupId.db")
            val tmpGz = dir.resolve("$TEMP_PREFIX$backupId$ARCHIVE_SUFFIX")
            val tmpMeta = dir.resolve("$TEMP_PREFIX$backupId$SIDECAR_SUFFIX")
            val finalGz = dir.resolve(filename)
            val finalMeta = dir.resolve("$backupId$SIDECAR_SUFFIX")

            var published = false
            try {
                val snapshotMeta = snapshotPort.createSnapshot(tmpDb).bind()
                val compressed = gzipSnapshotFile(tmpDb, tmpGz).bind()
                val sidecar =
                    BackupMetadataSidecar(
                        id = backupId,
                        filename = filename,
                        trigger = trigger,
                        createdAtMs = createdAtMs,
                        compressedSizeBytes = compressed.compressedSizeBytes,
                        uncompressedSizeBytes = snapshotMeta.uncompressedSizeBytes,
                        sha256 = compressed.compressedSha256,
                        uncompressedSha256 = compressed.uncompressedSha256,
                        schemaVersion = snapshotMeta.schemaVersion,
                        appVersion = appVersion,
                        verified = snapshotMeta.quickCheckOk,
                        verifiedAtMs = createdAtMs,
                        note = note,
                    )
                writeTextOwnerOnly(tmpMeta, MiruJson.encodeToString(BackupMetadataSidecar.serializer(), sidecar)).bind()
                atomicMove(tmpGz, finalGz).bind()
                atomicMove(tmpMeta, finalMeta).bind()
                published = true

                sidecar.toRecord()
            } finally {
                deleteQuietly(tmpDb)
                if (!published) {
                    deleteQuietly(tmpGz)
                    deleteQuietly(tmpMeta)
                }
            }
        }

    private suspend fun gzipSnapshotFile(
        sourceDb: Path,
        targetGz: Path,
    ): Either<MiruError, CompressedArtifactStats> =
        withContext(Dispatchers.IO) {
            Either
                .catch {
                    val uncompressedDigest = MessageDigest.getInstance("SHA-256")
                    val compressedDigest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(STREAM_BUFFER_SIZE_BYTES)

                    Files.newInputStream(sourceDb, StandardOpenOption.READ).use { rawIn ->
                        DigestInputStream(BufferedInputStream(rawIn, STREAM_BUFFER_SIZE_BYTES), uncompressedDigest).use { digIn ->
                            Files
                                .newOutputStream(
                                    targetGz,
                                    StandardOpenOption.CREATE_NEW,
                                    StandardOpenOption.WRITE,
                                ).use { rawOut ->
                                    DigestOutputStream(
                                        BufferedOutputStream(rawOut, STREAM_BUFFER_SIZE_BYTES),
                                        compressedDigest,
                                    ).use { digOut ->
                                        GZIPOutputStream(digOut, STREAM_BUFFER_SIZE_BYTES).use { gzOut ->
                                            while (true) {
                                                currentCoroutineContext().ensureActive()
                                                val read = digIn.read(buffer)
                                                if (read < 0) break
                                                gzOut.write(buffer, 0, read)
                                            }
                                            gzOut.finish()
                                        }
                                        digOut.flush()
                                    }
                                }
                        }
                    }
                    applyOwnerOnlyPermissions(targetGz)
                    CompressedArtifactStats(
                        compressedSizeBytes = Files.size(targetGz),
                        compressedSha256 = compressedDigest.digest().toHexString(),
                        uncompressedSha256 = uncompressedDigest.digest().toHexString(),
                    )
                }.mapLeft { ex -> ioError("backup_compress", ex) }
        }

    private suspend fun gunzipToTempFile(
        archivePath: Path,
        targetDb: Path,
    ): Either<MiruError, Pair<String, String>> =
        withContext(Dispatchers.IO) {
            Either
                .catch {
                    val compressedDigest = MessageDigest.getInstance("SHA-256")
                    val uncompressedDigest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(STREAM_BUFFER_SIZE_BYTES)

                    Files.newInputStream(archivePath, StandardOpenOption.READ).use { rawIn ->
                        DigestInputStream(BufferedInputStream(rawIn, STREAM_BUFFER_SIZE_BYTES), compressedDigest).use { compIn ->
                            GZIPInputStream(NonClosingInputStream(compIn), STREAM_BUFFER_SIZE_BYTES).use { gzIn ->
                                Files
                                    .newOutputStream(
                                        targetDb,
                                        StandardOpenOption.CREATE_NEW,
                                        StandardOpenOption.WRITE,
                                    ).use { rawOut ->
                                        DigestOutputStream(
                                            BufferedOutputStream(rawOut, STREAM_BUFFER_SIZE_BYTES),
                                            uncompressedDigest,
                                        ).use { uncompOut ->
                                            while (true) {
                                                currentCoroutineContext().ensureActive()
                                                val read = gzIn.read(buffer)
                                                if (read < 0) break
                                                uncompOut.write(buffer, 0, read)
                                            }
                                            uncompOut.flush()
                                        }
                                    }
                            }
                            // Drain any trailing bytes so compressedDigest covers the entire file.
                            while (compIn.read(buffer) >= 0) {
                                currentCoroutineContext().ensureActive()
                            }
                        }
                    }
                    applyOwnerOnlyPermissions(targetDb)
                    compressedDigest.digest().toHexString() to uncompressedDigest.digest().toHexString()
                }.mapLeft { ex ->
                    MiruError.ValidationError(
                        message = "Backup archive could not be decompressed: ${ex.message ?: ex.javaClass.simpleName}",
                    )
                }
        }

    private suspend fun listBackupsInternal(dir: Path): Either<MiruError, List<BackupRecord>> =
        withContext(Dispatchers.IO) {
            Either
                .catch {
                    if (!Files.isDirectory(dir)) {
                        return@catch emptyList()
                    }
                    val canonicalDir = dir.toRealPath()
                    Files.list(dir).use { stream ->
                        stream
                            .filter { path ->
                                val name = path.fileName?.toString().orEmpty()
                                name.endsWith(ARCHIVE_SUFFIX) &&
                                    !name.startsWith(TEMP_PREFIX) &&
                                    !Files.isSymbolicLink(path) &&
                                    Files.isRegularFile(path) &&
                                    path.toRealPath().parent == canonicalDir
                            }.map { archivePath ->
                                hydrateBackupRecord(dir, archivePath)
                            }.toList()
                            .filterNotNull()
                            .sortedWith(compareByDescending<BackupRecord> { it.createdAtMs }.thenByDescending { it.id })
                    }
                }.mapLeft { ex -> ioError("backup_list", ex) }
        }

    private fun hydrateBackupRecord(
        dir: Path,
        archivePath: Path,
    ): BackupRecord? {
        val filename = archivePath.fileName?.toString() ?: return null
        val id = filename.removeSuffix(ARCHIVE_SUFFIX)
        if (!isValidBackupId(id)) return null
        val compressedSize = Either.catch { Files.size(archivePath) }.getOrNull() ?: return null
        val fallbackCreatedMs = readLastModifiedMs(archivePath, clock())
        val sidecarPath = dir.resolve("$id$SIDECAR_SUFFIX")
        val sidecar = if (!Files.isSymbolicLink(sidecarPath)) readSidecarOrNull(sidecarPath) else null
        return if (sidecar != null) {
            sidecar.toRecord().copy(
                id = id,
                filename = filename,
                compressedSizeBytes = compressedSize,
            )
        } else {
            BackupRecord(
                id = id,
                filename = filename,
                trigger = BackupTrigger.fromFilenameMarker(filename),
                createdAtMs = fallbackCreatedMs,
                compressedSizeBytes = compressedSize,
                verified = false,
            )
        }
    }

    private fun readSidecarOrNull(sidecarPath: Path): BackupMetadataSidecar? {
        if (!Files.isRegularFile(sidecarPath) || Files.isSymbolicLink(sidecarPath)) return null
        return Either
            .catch {
                val raw = Files.readString(sidecarPath, StandardCharsets.UTF_8)
                MiruJson.decodeFromString(BackupMetadataSidecar.serializer(), raw)
            }.onLeft { ex ->
                logger.warn("Ignoring malformed backup sidecar '{}': {}", sidecarPath.fileName, ex.message)
            }.getOrNull()
    }

    private suspend fun writeSidecarAtomically(
        dir: Path,
        id: String,
        sidecar: BackupMetadataSidecar,
    ): Either<MiruError, Unit> =
        either {
            val tmpMeta = dir.resolve("${TEMP_PREFIX}meta-${idGenerator()}$SIDECAR_SUFFIX")
            val finalMeta = dir.resolve("$id$SIDECAR_SUFFIX")
            try {
                writeTextOwnerOnly(tmpMeta, MiruJson.encodeToString(BackupMetadataSidecar.serializer(), sidecar)).bind()
                atomicMove(tmpMeta, finalMeta).bind()
            } finally {
                deleteQuietly(tmpMeta)
            }
        }

    private suspend fun writeTextOwnerOnly(
        path: Path,
        content: String,
    ): Either<MiruError, Unit> =
        withContext(Dispatchers.IO) {
            Either
                .catch {
                    Files.writeString(
                        path,
                        content,
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE,
                    )
                    applyOwnerOnlyPermissions(path)
                    Unit
                }.mapLeft { ex -> ioError("backup_write_metadata", ex) }
        }

    private suspend fun atomicMove(
        source: Path,
        target: Path,
    ): Either<MiruError, Unit> =
        withContext(Dispatchers.IO) {
            Either
                .catch {
                    try {
                        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    } catch (_: AtomicMoveNotSupportedException) {
                        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
                    }
                    Unit
                }.mapLeft { ex -> ioError("backup_publish", ex) }
        }

    private fun cleanupOrphanTempFiles(dir: Path) {
        if (!Files.isDirectory(dir)) return
        Either
            .catch {
                Files.list(dir).use { stream ->
                    stream
                        .filter { path ->
                            val name = path.fileName?.toString().orEmpty()
                            name.startsWith(TEMP_PREFIX) && !Files.isSymbolicLink(path) && Files.isRegularFile(path)
                        }.forEach { orphan ->
                            val deleted = Files.deleteIfExists(orphan)
                            if (deleted) {
                                logger.info("Removed orphaned backup temp file '{}'", orphan.fileName)
                            }
                        }
                }
            }.onLeft { ex ->
                logger.warn("Failed to sweep orphan backup temp files in '{}': {}", dir, ex.message)
            }
    }

    private fun refreshStoredInventoryMetrics() {
        val dir = backupDir ?: return
        if (!isSupported || !Files.isDirectory(dir)) return
        Either
            .catch {
                val canonicalDir = dir.toRealPath()
                var count = 0
                var totalBytes = 0L
                Files.list(dir).use { stream ->
                    stream
                        .filter { path ->
                            val name = path.fileName?.toString().orEmpty()
                            name.endsWith(ARCHIVE_SUFFIX) &&
                                !name.startsWith(TEMP_PREFIX) &&
                                !Files.isSymbolicLink(path) &&
                                Files.isRegularFile(path) &&
                                path.toRealPath().parent == canonicalDir
                        }.forEach { path ->
                            count += 1
                            totalBytes += Files.size(path)
                        }
                }
                metricsListenerRef.get().onStoredInventoryUpdated(count, totalBytes)
            }.fold(ifLeft = {}, ifRight = {})
    }

    private fun requireSupportedDir(): Either<MiruError, Path> =
        either {
            val dir = backupDir
            ensure(isSupported && dir != null) {
                MiruError.Conflict(effectiveUnsupportedReason)
            }
            dir
        }

    private fun ensureDiskSpace(
        dir: Path,
        requiredBytes: Long,
    ): Either<MiruError, Unit> =
        either {
            val usable = readUsableSpace(dir).bind()
            ensure(usable >= requiredBytes) {
                MiruError.ServiceUnavailable(
                    message =
                        "Insufficient disk space in backup directory: need at least ${formatBytes(requiredBytes)} free, " +
                            "only ${formatBytes(usable)} available.",
                    retryAfterSeconds = DISK_RETRY_AFTER_SECONDS,
                )
            }
        }

    private fun readUsableSpace(dir: Path): Either<MiruError, Long> =
        Either
            .catch { usableSpaceProvider(dir) }
            .mapLeft { ex -> ioError("backup_disk_space", ex) }

    private fun resolveArchivePath(
        dir: Path,
        id: String,
    ): Either<MiruError, Path> = resolveContainedPath(dir, id, ARCHIVE_SUFFIX)

    private fun resolveSidecarPath(
        dir: Path,
        id: String,
    ): Either<MiruError, Path> = resolveContainedPath(dir, id, SIDECAR_SUFFIX)

    private fun resolveContainedPath(
        dir: Path,
        id: String,
        suffix: String,
    ): Either<MiruError, Path> =
        either {
            ensure(isValidBackupId(id)) {
                MiruError.ValidationError(
                    message = "Invalid backup ID",
                    fieldErrors = mapOf("id" to "must match ^[a-zA-Z0-9._-]+$ without leading dots or path traversal"),
                )
            }
            val normalizedDir = dir.toAbsolutePath().normalize()
            val candidate = normalizedDir.resolve("$id$suffix").normalize()
            ensure(candidate.parent == normalizedDir) {
                MiruError.ValidationError(
                    message = "Invalid backup ID",
                    fieldErrors = mapOf("id" to "resolves outside backup directory"),
                )
            }
            ensure(!Files.isSymbolicLink(candidate)) {
                MiruError.ValidationError(
                    message = "Refusing to access symbolic link inside backup directory",
                    fieldErrors = mapOf("id" to "symbolic links are not permitted"),
                )
            }
            if (Files.exists(candidate)) {
                val realDir =
                    Either
                        .catch { normalizedDir.toRealPath() }
                        .mapLeft { ex -> ioError("backup_realpath_dir", ex) }
                        .bind()
                val realCandidate =
                    Either
                        .catch { candidate.toRealPath() }
                        .mapLeft { ex -> ioError("backup_realpath", ex) }
                        .bind()
                ensure(realCandidate.parent == realDir) {
                    MiruError.ValidationError(
                        message = "Backup path resolves outside canonical backup directory",
                        fieldErrors = mapOf("id" to "resolves outside backup directory"),
                    )
                }
            }
            candidate
        }

    private fun validateNote(rawNote: String?): Either<MiruError.ValidationError, String?> =
        either {
            val trimmed = rawNote?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
            ensure(trimmed.length <= MAX_NOTE_LENGTH) {
                MiruError.ValidationError(
                    message = "Backup note is too long",
                    fieldErrors = mapOf("note" to "must be at most $MAX_NOTE_LENGTH characters"),
                )
            }
            ensure(trimmed.none { it.code < 0x20 || it.code == 0x7F }) {
                MiruError.ValidationError(
                    message = "Backup note contains invalid control characters",
                    fieldErrors = mapOf("note" to "must not contain control characters"),
                )
            }
            trimmed
        }

    private fun emitBackupCompleted(
        record: BackupRecord,
        durationMs: Long,
        prunedCount: Int,
        s3PrunedCount: Int? = null,
    ) {
        val locations =
            when (record.location) {
                BackupLocation.LOCAL -> listOf("local")
                BackupLocation.S3 -> listOf("s3")
                BackupLocation.BOTH -> listOf("local", "s3")
            }
        webhookEmitter.emit(
            WebhookEvent.BackupCompleted(
                backupId = record.id,
                filename = record.filename,
                trigger = record.trigger.wireValue,
                compressedSizeBytes = record.compressedSizeBytes,
                uncompressedSizeBytes = record.uncompressedSizeBytes ?: 0L,
                sha256 = record.sha256.orEmpty(),
                schemaVersion = record.schemaVersion,
                durationMs = durationMs,
                verified = record.verified,
                prunedCount = prunedCount,
                storageLocations = locations,
                s3Key = record.s3Key,
                encrypted = if (record.s3Key != null) record.encrypted else null,
                s3PrunedCount = s3PrunedCount,
                timestampMs = record.createdAtMs,
            ),
        )
    }

    private fun emitBackupFailed(
        trigger: BackupTrigger,
        error: String,
        durationMs: Long,
    ) {
        webhookEmitter.emit(
            WebhookEvent.BackupFailed(
                trigger = trigger.wireValue,
                error = error,
                durationMs = durationMs,
                timestampMs = clock(),
            ),
        )
    }

    private fun applyOwnerOnlyPermissions(path: Path) {
        Either
            .catch {
                Files.setPosixFilePermissions(path, OWNER_ONLY_FILE_PERMS)
            }.fold(ifLeft = {}, ifRight = {})
    }

    private fun deleteQuietly(path: Path) {
        Either
            .catch {
                Files.deleteIfExists(path)
            }.fold(ifLeft = {}, ifRight = {})
    }

    private fun readLastModifiedMs(
        path: Path,
        fallbackMs: Long,
    ): Long = Either.catch { Files.getLastModifiedTime(path).toMillis() }.getOrNull() ?: fallbackMs

    private fun ioError(
        operation: String,
        ex: Throwable,
    ): MiruError.PersistenceError =
        MiruError.PersistenceError(
            operation = operation,
            message = "Backup filesystem operation failed: ${ex.message ?: ex.javaClass.simpleName}",
            cause = ex,
        )

    private data class CompressedArtifactStats(
        val compressedSizeBytes: Long,
        val compressedSha256: String,
        val uncompressedSha256: String,
    )

    private data class ExecutedBackupResult(
        val record: BackupRecord,
        val localPrunedCount: Int,
        val s3PrunedCount: Int,
    )

    companion object {
        const val MAX_NOTE_LENGTH = 200
        const val DATABASE_BACKUP_JOB_ID = "database_backup"

        fun requiredDiskBytesForBackup(sourceBytes: Long): Long =
            ((sourceBytes.coerceAtLeast(0L) * 3L) / 2L) + DISK_HEADROOM_BYTES

        fun isValidBackupId(id: String): Boolean =
            id.isNotEmpty() &&
                !id.startsWith('.') &&
                !id.contains("..") &&
                BACKUP_ID_REGEX.matches(id)
    }
}

private fun BackupMetadataSidecar.toRecord(): BackupRecord =
    BackupRecord(
        id = id,
        filename = filename,
        trigger = trigger,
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
        location = if (!s3Key.isNullOrBlank()) BackupLocation.BOTH else BackupLocation.LOCAL,
        encrypted = encrypted,
        s3Key = s3Key,
        s3Error = s3Error,
    )

private class NonClosingInputStream(
    delegate: InputStream,
) : FilterInputStream(delegate) {
    override fun close() = Unit
}

private fun ByteArray.toHexString(): String = joinToString(separator = "") { byte -> String.format(Locale.US, "%02x", byte) }

private fun formatBytes(bytes: Long): String {
    val mib = bytes.toDouble() / (1024.0 * 1024.0)
    return if (mib >= 1024.0) {
        String.format(Locale.US, "%.1f GiB", mib / 1024.0)
    } else {
        String.format(Locale.US, "%.1f MiB", mib)
    }
}
