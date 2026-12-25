package app.hononeko.miru.service

import app.hononeko.miru.backup.BackupDeleteScope
import app.hononeko.miru.backup.BackupDownloadHandle
import app.hononeko.miru.backup.BackupLocation
import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.backup.BackupPolicyUpdate
import app.hononeko.miru.backup.BackupRecord
import app.hononeko.miru.backup.BackupRetentionPolicy
import app.hononeko.miru.backup.BackupS3ConfigUpdate
import app.hononeko.miru.backup.BackupS3ConfigView
import app.hononeko.miru.backup.BackupS3TestRequest
import app.hononeko.miru.backup.BackupSystemStatus
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.backup.BackupVerificationResult
import app.hononeko.miru.backup.DatabaseBackupSnapshotPort
import app.hononeko.miru.backup.S3BackupClient
import app.hononeko.miru.backup.S3ConnectionTestResult
import app.hononeko.miru.backup.S3TargetSettings
import app.hononeko.miru.config.BackupConfig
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
import kotlinx.coroutines.sync.Mutex
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

private const val NANOS_PER_MILLI = 1_000_000L
private const val MILLIS_PER_SECOND = 1_000L
private const val SHORT_ID_LENGTH = 8

/**
 * Thin orchestrating facade for hot SQLite database backups. Coordinates single-flight execution
 * across [LocalBackupArchiveStore], [S3BackupConfigService], and [S3BackupSyncCoordinator],
 * plus retention policy updates, webhook emission, and Prometheus metrics updates.
 */
@Suppress("LongParameterList")
class DatabaseBackupService(
    private val snapshotPort: DatabaseBackupSnapshotPort,
    private val backupDir: Path?,
    unsupportedReason: String? = snapshotPort.unsupportedReason,
    appVersion: String = "dev",
    private val backupConfig: BackupConfig = BackupConfig(),
    private val settingsRepository: BackupSettingsRepository? = null,
    s3ConfigRepository: BackupS3ConfigRepository? = null,
    private val s3Client: S3BackupClient? = null,
    encryptionKey: String? = null,
    private val webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    metricsListener: BackupMetricsListener = BackupMetricsListener.Noop,
    private val clock: () -> Long = System::currentTimeMillis,
    private val nanoClock: () -> Long = System::nanoTime,
    usableSpaceProvider: (Path) -> Long = { dir -> Files.getFileStore(dir).usableSpace },
    idGenerator: () -> String = { UUID.randomUUID().toString().replace("-", "").take(SHORT_ID_LENGTH) },
) {
    private val backupMutex = Mutex()
    private val metricsListenerRef = AtomicReference(metricsListener)

    internal val localStore =
        LocalBackupArchiveStore(
            snapshotPort = snapshotPort,
            backupDir = backupDir,
            unsupportedReason = unsupportedReason,
            appVersion = appVersion,
            clock = clock,
            nanoClock = nanoClock,
            usableSpaceProvider = usableSpaceProvider,
            idGenerator = idGenerator,
        )

    internal val s3ConfigService =
        S3BackupConfigService(
            backupConfig = backupConfig,
            s3ConfigRepository = s3ConfigRepository,
            s3Client = s3Client,
            encryptionKey = encryptionKey,
            clock = clock,
        )

    internal val s3SyncCoordinator =
        S3BackupSyncCoordinator(
            localStore = localStore,
            s3ConfigService = s3ConfigService,
            s3Client = s3Client,
            nanoClock = nanoClock,
        )

    val isSupported: Boolean
        get() = localStore.isSupported

    val effectiveUnsupportedReason: String
        get() = localStore.effectiveUnsupportedReason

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
        localStore.cleanupOrphanTempFiles(dir)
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
            val localBackups = localStore.listBackups(dir).bind()
            val dbSize = snapshotPort.measureDatabaseBytes().getOrNull()
            val usableSpace = localStore.readUsableSpace(dir).getOrNull()
            val localTotalBytes = localBackups.sumOf { it.compressedSizeBytes }
            val retention = resolveEffectiveRetentionPolicy().bind()
            metricsListenerRef.get().onStoredInventoryUpdated(localBackups.size, localTotalBytes)

            val merged = s3SyncCoordinator.listAndMergeWithLocal(localBackups)

            BackupSystemStatus(
                supported = true,
                dialect = snapshotPort.dialect,
                unsupportedReason = null,
                backupDir = dir.toAbsolutePath().normalize().toString(),
                usableSpaceBytes = usableSpace,
                databaseSizeBytes = dbSize,
                totalBackupBytes = localTotalBytes,
                backupInProgress = backupMutex.isLocked,
                backups = merged.backups,
                schedule = scheduleView,
                retention = retention,
                s3Enabled = merged.s3Enabled,
                s3DegradedReason = merged.s3DegradedReason,
            )
        }

    suspend fun getS3Config(): Either<MiruError, BackupS3ConfigView> = s3ConfigService.getS3Config()

    suspend fun saveS3Config(update: BackupS3ConfigUpdate): Either<MiruError, BackupS3ConfigView> =
        either {
            localStore.requireSupportedDir().bind()
            s3ConfigService.saveS3Config(update).bind()
        }

    suspend fun deleteS3Config(): Either<MiruError, Unit> =
        either {
            localStore.requireSupportedDir().bind()
            s3ConfigService.deleteS3Config().bind()
        }

    suspend fun testS3Connection(draft: BackupS3TestRequest? = null): Either<MiruError, S3ConnectionTestResult> =
        either {
            localStore.requireSupportedDir().bind()
            s3ConfigService.testS3Connection(draft).bind()
        }

    suspend fun uploadBackupToS3(id: String): Either<MiruError, BackupRecord> =
        either {
            val dir = localStore.requireSupportedDir().bind()
            val archivePath = localStore.resolveArchivePath(dir, id).bind()
            ensure(Files.isRegularFile(archivePath)) {
                MiruError.NotFound(resource = "Backup", id = id)
            }
            val target =
                s3ConfigService.resolveActiveS3Target().bind()
                    ?: raise(MiruError.Conflict("S3 backup target is not enabled"))
            ensure(s3Client != null) {
                MiruError.InternalError("S3 backup client is not configured")
            }
            ensure(backupMutex.tryLock()) {
                MiruError.Conflict("A database backup operation is already in progress")
            }
            try {
                val localRecord =
                    localStore.hydrateBackupRecord(dir, archivePath)
                        ?: raise(MiruError.NotFound(resource = "Backup", id = id))
                val uploaded =
                    s3SyncCoordinator
                        .performS3Upload(
                            dir = dir,
                            localArchivePath = archivePath,
                            record = localRecord,
                            target = target,
                            trigger = BackupTrigger.MANUAL,
                            metricsListener = metricsListenerRef.get(),
                        ).bind()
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
            val sizeLabel = formatBackupBytes(result.record.compressedSizeBytes)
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
            localStore.requireSupportedDir().bind()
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
                    ).bind()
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
    ): Int = localStore.pruneScheduledBackups(dir, nowMs, policy)

    suspend fun verifyBackup(id: String): Either<MiruError, BackupVerificationResult> =
        either {
            val dir = localStore.requireSupportedDir().bind()
            localStore.verifyBackup(dir, id).bind()
        }

    suspend fun prepareDownload(
        id: String,
        location: String? = null,
    ): Either<MiruError, BackupDownloadHandle> =
        either {
            val dir = localStore.requireSupportedDir().bind()
            val normalizedLocation = location?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "auto"
            ensure(normalizedLocation in setOf("auto", "local", "s3")) {
                MiruError.ValidationError(
                    message = "Invalid download location",
                    fieldErrors = mapOf("location" to "must be 'local' or 's3'"),
                )
            }
            val hasLocal = localStore.hasLocalArchive(dir, id).bind()
            if (normalizedLocation == "local" || (normalizedLocation == "auto" && hasLocal)) {
                return@either localStore.prepareLocalDownload(dir, id).bind()
            }
            s3SyncCoordinator.prepareS3Download(id, dir).bind()
        }

    suspend fun deleteBackup(
        id: String,
        scope: BackupDeleteScope = BackupDeleteScope.ALL,
    ): Either<MiruError, Unit> =
        either {
            val dir = localStore.requireSupportedDir().bind()
            val hasLocal = localStore.hasLocalArchive(dir, id).bind()

            var deletedLocal = false
            if (scope == BackupDeleteScope.LOCAL || scope == BackupDeleteScope.ALL) {
                deletedLocal = localStore.deleteLocalBackup(dir, id).bind()
                if (!deletedLocal && scope == BackupDeleteScope.LOCAL) {
                    raise(MiruError.NotFound(resource = "Backup", id = id))
                }
            }

            var deletedS3 = false
            if (scope == BackupDeleteScope.S3 || scope == BackupDeleteScope.ALL) {
                deletedS3 = s3SyncCoordinator.deleteS3Backup(id, dir, hasLocal, scope).bind()
            }

            ensure(deletedLocal || deletedS3) {
                MiruError.NotFound(resource = "Backup", id = id)
            }
            if (deletedLocal) {
                refreshStoredInventoryMetrics()
            }
        }

    private suspend fun executeLockedBackup(
        trigger: BackupTrigger,
        note: String?,
        pruneAfterSuccess: Boolean,
    ): Either<MiruError, ExecutedBackupResult> =
        either {
            val normalizedNote = validateNote(note).bind()
            val dir = localStore.requireSupportedDir().bind()
            ensure(backupMutex.tryLock()) {
                MiruError.Conflict("A database backup is already in progress")
            }
            val startNanos = nanoClock()
            try {
                localStore.cleanupOrphanTempFiles(dir)
                val outcome = localStore.createCompressedBackup(dir = dir, trigger = trigger, note = normalizedNote)
                val localElapsedNanos = (nanoClock() - startNanos).coerceAtLeast(0L)
                val localElapsedMs = localElapsedNanos / NANOS_PER_MILLI
                outcome.fold(
                    ifLeft = { error ->
                        metricsListenerRef.get().onBackupFailed(trigger, localElapsedNanos)
                        emitBackupFailed(trigger, error.message, localElapsedMs)
                        raise(error)
                    },
                    ifRight = { localRecord ->
                        val (finalRecord, s3UploadedTarget) =
                            syncCreatedBackupToS3(
                                dir = dir,
                                localRecord = localRecord,
                                trigger = trigger,
                                startNanos = startNanos,
                                localElapsedMs = localElapsedMs,
                            ).bind()

                        finalizeCompletedBackup(
                            dir = dir,
                            finalRecord = finalRecord,
                            s3UploadedTarget = s3UploadedTarget,
                            trigger = trigger,
                            startNanos = startNanos,
                            pruneAfterSuccess = pruneAfterSuccess,
                        )
                    },
                )
            } finally {
                backupMutex.unlock()
            }
        }

    private suspend fun syncCreatedBackupToS3(
        dir: Path,
        localRecord: BackupRecord,
        trigger: BackupTrigger,
        startNanos: Long,
        localElapsedMs: Long,
    ): Either<MiruError, Pair<BackupRecord, S3TargetSettings?>> =
        either {
            if (s3Client == null) return@either localRecord to null
            var finalRecord = localRecord
            var s3UploadedTarget: S3TargetSettings? = null
            s3ConfigService.resolveActiveS3Target().fold(
                ifLeft = { err ->
                    val sanitized = WebhookUrlSafety.sanitizeErrorMessage(err.message)
                    metricsListenerRef.get().onS3UploadFailed(trigger, 0L)
                    finalRecord = localStore.recordS3ErrorOnSidecar(dir, localRecord, sanitized)
                    emitBackupFailed(trigger, "S3 upload skipped: $sanitized", localElapsedMs)
                },
                ifRight = { target ->
                    if (target != null) {
                        val localArchive = dir.resolve(localRecord.filename)
                        s3SyncCoordinator
                            .performS3Upload(
                                dir = dir,
                                localArchivePath = localArchive,
                                record = localRecord,
                                target = target,
                                trigger = trigger,
                                metricsListener = metricsListenerRef.get(),
                            ).fold(
                                ifLeft = { s3Err ->
                                    val sanitized = WebhookUrlSafety.sanitizeErrorMessage(s3Err.message)
                                    finalRecord = localStore.recordS3ErrorOnSidecar(dir, localRecord, sanitized)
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
            finalRecord to s3UploadedTarget
        }

    private suspend fun finalizeCompletedBackup(
        dir: Path,
        finalRecord: BackupRecord,
        s3UploadedTarget: S3TargetSettings?,
        trigger: BackupTrigger,
        startNanos: Long,
        pruneAfterSuccess: Boolean,
    ): ExecutedBackupResult {
        val totalElapsedNanos = (nanoClock() - startNanos).coerceAtLeast(0L)
        val totalElapsedMs = totalElapsedNanos / NANOS_PER_MILLI
        val policy = if (pruneAfterSuccess && finalRecord.verified) resolveEffectiveRetentionPolicy().getOrNull() else null
        val localPrunedCount =
            if (policy != null && finalRecord.location != BackupLocation.S3) {
                localStore.pruneScheduledBackups(dir = dir, nowMs = finalRecord.createdAtMs, policy = policy)
            } else {
                0
            }
        if (localPrunedCount > 0) {
            metricsListenerRef.get().onBackupsPruned(localPrunedCount)
        }

        val s3PrunedCount =
            if (policy != null && s3UploadedTarget != null && s3Client != null) {
                s3SyncCoordinator.pruneS3ScheduledBackups(
                    target = s3UploadedTarget,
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
        return ExecutedBackupResult(
            record = finalRecord,
            localPrunedCount = localPrunedCount,
            s3PrunedCount = s3PrunedCount,
        )
    }

    private fun refreshStoredInventoryMetrics() {
        val (count, totalBytes) = localStore.measureStoredInventory() ?: return
        metricsListenerRef.get().onStoredInventoryUpdated(count, totalBytes)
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

    private data class ExecutedBackupResult(
        val record: BackupRecord,
        val localPrunedCount: Int,
        val s3PrunedCount: Int,
    )

    companion object {
        const val MAX_NOTE_LENGTH = 200
        const val DATABASE_BACKUP_JOB_ID = "database_backup"

        fun requiredDiskBytesForBackup(sourceBytes: Long): Long = LocalBackupArchiveStore.requiredDiskBytesForBackup(sourceBytes)

        fun isValidBackupId(id: String): Boolean = LocalBackupArchiveStore.isValidBackupId(id)
    }
}
