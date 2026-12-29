package app.hononeko.miru.service

import app.hononeko.miru.backup.engine.BackupArchiveCrypto
import app.hononeko.miru.backup.BackupDeleteScope
import app.hononeko.miru.backup.BackupDownloadHandle
import app.hononeko.miru.backup.BackupLocation
import app.hononeko.miru.backup.BackupMetadataSidecar
import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.backup.BackupRecord
import app.hononeko.miru.backup.BackupRetentionPolicy
import app.hononeko.miru.backup.engine.BackupS3Support
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.backup.S3BackupClient
import app.hononeko.miru.backup.S3BackupObject
import app.hononeko.miru.backup.S3TargetSettings
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.BackupS3StorageMode
import arrow.core.Either
import arrow.core.raise.either
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.nio.file.Path

private const val CONTENT_TYPE_GZIP = "application/gzip"
private const val CONTENT_TYPE_OCTET_STREAM = "application/octet-stream"
private const val CONTENT_TYPE_JSON = "application/json"
private const val HTTP_FORBIDDEN = 403

data class S3InventoryMergeResult(
    val backups: List<BackupRecord>,
    val s3Enabled: Boolean,
    val s3DegradedReason: String?,
)

/**
 * Coordinates off-site S3 backup synchronization: archive upload (optional client-side encryption),
 * inventory merging, retention pruning, and O(1) direct deterministic key lookup for downloads and
 * deletions (avoiding paginated `ListObjectsV2` scans).
 */
class S3BackupSyncCoordinator(
    private val localStore: LocalBackupArchiveStore,
    private val s3ConfigService: S3BackupConfigService,
    private val s3Client: S3BackupClient? = null,
    private val nanoClock: () -> Long = System::nanoTime,
) {
    private val logger = LoggerFactory.getLogger(S3BackupSyncCoordinator::class.java)

    suspend fun listAndMergeWithLocal(localBackups: List<BackupRecord>): S3InventoryMergeResult {
        val activeS3Target = s3ConfigService.resolveActiveS3Target()
        val client = s3Client
        return activeS3Target.fold(
            ifLeft = { err ->
                S3InventoryMergeResult(
                    backups = localBackups,
                    s3Enabled = true,
                    s3DegradedReason = UrlRedactor.sanitizeErrorMessage(err.message, fallback = "Unknown S3 backup error"),
                )
            },
            ifRight = { target ->
                if (target != null && client != null) {
                    client.listBackups(target).fold(
                        ifLeft = { err ->
                            val reason = UrlRedactor.sanitizeErrorMessage(err.message, fallback = "Unknown S3 backup error")
                            logger.warn("Failed to list S3 backups (serving local inventory): {}", reason)
                            S3InventoryMergeResult(
                                backups = localBackups,
                                s3Enabled = true,
                                s3DegradedReason = reason,
                            )
                        },
                        ifRight = { s3Objects ->
                            S3InventoryMergeResult(
                                backups = BackupS3Support.mergeInventories(localBackups, s3Objects),
                                s3Enabled = true,
                                s3DegradedReason = null,
                            )
                        },
                    )
                } else {
                    S3InventoryMergeResult(
                        backups = localBackups,
                        s3Enabled = false,
                        s3DegradedReason = null,
                    )
                }
            },
        )
    }

    suspend fun performS3Upload(
        dir: Path,
        localArchivePath: Path,
        record: BackupRecord,
        target: S3TargetSettings,
        trigger: BackupTrigger,
        metricsListener: BackupMetricsListener,
    ): Either<MiruError, BackupRecord> {
        val client = s3Client ?: return Either.Left(MiruError.InternalError("S3 backup client is not configured"))
        val uploadStartNanos = nanoClock()
        val archiveKey = BackupS3Support.archiveKeyForBackup(target.prefix, record.id, target.clientEncryption)
        val sidecarKey = BackupS3Support.sidecarKeyForBackup(target.prefix, record.id)
        val tempEncryptedPath =
            if (target.clientEncryption) {
                dir.resolve("${BACKUP_TEMP_PREFIX}${record.id}-${localStore.nextTempId()}$BACKUP_ENCRYPTED_ARCHIVE_SUFFIX")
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
                                    masterKey = s3ConfigService.effectiveArchiveEncryptionKey,
                                ).bind()
                        uploadPath = tempEncryptedPath
                        uploadSha256 = encStats.encryptedSha256
                        uploadContentType = CONTENT_TYPE_OCTET_STREAM
                        remoteFilename = "${record.id}$BACKUP_ENCRYPTED_ARCHIVE_SUFFIX"
                    } else {
                        uploadPath = localArchivePath
                        uploadSha256 = record.sha256.orEmpty()
                        uploadContentType = CONTENT_TYPE_GZIP
                        remoteFilename = "${record.id}$BACKUP_ARCHIVE_SUFFIX"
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
                        localStore.deleteBackupBestEffort(dir, record.id)
                        record.copy(
                            filename = remoteFilename,
                            location = BackupLocation.S3,
                            encrypted = target.clientEncryption,
                            s3Key = archiveKey,
                            s3Error = null,
                        )
                    } else {
                        localStore.writeSidecarAtomically(dir, record.id, updatedSidecar).onLeft { err ->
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
                    tempEncryptedPath?.let { localStore.deleteQuietly(it) }
                }
            }

        val elapsedNanos = (nanoClock() - uploadStartNanos).coerceAtLeast(0L)
        result.fold(
            ifLeft = { metricsListener.onS3UploadFailed(trigger, elapsedNanos) },
            ifRight = { metricsListener.onS3UploadCompleted(trigger, elapsedNanos) },
        )
        return result
    }

    suspend fun pruneS3ScheduledBackups(
        target: S3TargetSettings,
        nowMs: Long,
        localPolicy: BackupRetentionPolicy,
    ): Int {
        val client = s3Client ?: return 0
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

    /**
     * Resolves an S3 backup object directly via deterministic archive keys (`HEAD` requests)
     * without scanning the bucket via `ListObjectsV2`. Enforces strict Miru backup filename
     * scoping, checks any valid recorded sidecar `s3Key` first, then probes `<prefix><id>.db.gz.enc`
     * and `<prefix><id>.db.gz` in preference order of `target.clientEncryption`.
     *
     * When S3 IAM lacks `s3:ListBucket`, missing keys return HTTP 403 rather than 404; this method
     * continues probing remaining deterministic candidates on 403 and only surfaces the 403 error
     * if no candidate succeeds. Non-403 failures (network/5xx) still abort immediately.
     */
    suspend fun resolveS3ObjectDirect(
        target: S3TargetSettings,
        id: String,
        dir: Path? = null,
        recordedS3Key: String? = null,
    ): Either<MiruError, S3BackupObject?> =
        either {
            val client = s3Client ?: return@either null
            val candidateKeys = buildDeterministicCandidateKeys(target, id, dir, recordedS3Key)
            var firstForbiddenError: MiruError? = null
            for (candidateKey in candidateKeys) {
                when (val result = client.headBackup(target, candidateKey)) {
                    is Either.Right -> {
                        val found = result.value
                        if (found != null) {
                            return@either found
                        }
                    }
                    is Either.Left -> {
                        if (isHeadForbiddenError(result.value)) {
                            if (firstForbiddenError == null) {
                                firstForbiddenError = result.value
                            }
                        } else {
                            raise(result.value)
                        }
                    }
                }
            }
            if (firstForbiddenError != null) {
                raise(firstForbiddenError)
            }
            null
        }

    suspend fun prepareS3Download(
        id: String,
        dir: Path,
    ): Either<MiruError, BackupDownloadHandle.RemoteStream> =
        either {
            val target =
                s3ConfigService.resolveActiveS3Target().bind()
                    ?: raise(MiruError.NotFound(resource = "Backup", id = id))
            val client = s3Client ?: raise(MiruError.NotFound(resource = "Backup", id = id))
            val s3Object =
                resolveS3ObjectDirect(target, id, dir).bind()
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

    suspend fun deleteS3Backup(
        id: String,
        dir: Path,
        hasLocal: Boolean,
        scope: BackupDeleteScope,
        recordedS3Key: String? = null,
    ): Either<MiruError, Boolean> =
        either {
            val target = s3ConfigService.resolveActiveS3Target().bind()
            val client = s3Client
            if (target == null || client == null) {
                if (scope == BackupDeleteScope.S3) {
                    raise(MiruError.NotFound(resource = "Backup", id = id))
                }
                return@either false
            }
            val effectiveRecordedS3Key = recordedS3Key ?: localStore.readSidecarForIdOrNull(dir, id)?.s3Key
            val s3Obj =
                resolveS3ObjectDirect(target, id, dir, effectiveRecordedS3Key).fold(
                    ifLeft = { err ->
                        val isUnrecordedLocalAllDelete =
                            scope == BackupDeleteScope.ALL && hasLocal && effectiveRecordedS3Key.isNullOrBlank()
                        if (isUnrecordedLocalAllDelete && isHeadForbiddenError(err)) {
                            logger.warn(
                                "S3 HEAD returned HTTP 403 while probing local-only backup '{}' during ALL delete; " +
                                    "treating as absent from S3: {}",
                                id,
                                UrlRedactor.sanitizeErrorMessage(err.message, fallback = "Unknown S3 backup error"),
                            )
                            null
                        } else {
                            raise(err)
                        }
                    },
                    ifRight = { it },
                )
            if (s3Obj == null) {
                if (scope == BackupDeleteScope.S3) {
                    raise(MiruError.NotFound(resource = "Backup", id = id))
                }
                return@either false
            }
            client.deleteBackup(target, s3Obj.key).bind()
            if (scope == BackupDeleteScope.S3 && hasLocal) {
                localStore.clearS3KeyFromSidecar(dir, id)
            }
            true
        }

    private suspend fun buildDeterministicCandidateKeys(
        target: S3TargetSettings,
        id: String,
        dir: Path?,
        recordedS3Key: String? = null,
    ): List<String> {
        if (!BackupS3Support.isValidMiruS3BackupId(id)) {
            return emptyList()
        }
        val candidates = linkedSetOf<String>()
        val rawSidecarKey = recordedS3Key ?: dir?.let { localStore.readSidecarForIdOrNull(it, id)?.s3Key }
        val sidecarKey =
            rawSidecarKey
                ?.trim()
                ?.takeIf { key ->
                    val filename = key.substringAfterLast('/')
                    key.isNotEmpty() &&
                        !key.startsWith('/') &&
                        !key.endsWith('/') &&
                        key.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
                        (target.prefix.isEmpty() || key.startsWith(target.prefix)) &&
                        BackupS3Support.isMiruS3ArchiveFilename(filename) &&
                        BackupS3Support.backupIdFromS3Filename(filename) == id
                }
        if (sidecarKey != null) {
            candidates += sidecarKey
        }
        candidates += BackupS3Support.archiveKeyForBackup(target.prefix, id, encrypted = target.clientEncryption)
        candidates += BackupS3Support.archiveKeyForBackup(target.prefix, id, encrypted = !target.clientEncryption)
        return candidates.toList()
    }

    private fun isHeadForbiddenError(error: MiruError): Boolean =
        error is MiruError.Forbidden ||
            (error is MiruError.UpstreamUnavailable && error.httpStatusCode == HTTP_FORBIDDEN)
}
