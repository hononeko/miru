package app.hononeko.miru.backup.engine

import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.config.BackupConfig
import app.hononeko.miru.config.BackupS3Config
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.BackupS3ConfigRecord
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import app.hononeko.miru.backup.BackupLocation
import app.hononeko.miru.backup.BackupRecord
import app.hononeko.miru.backup.BackupS3ConfigUpdate
import app.hononeko.miru.backup.BackupS3ConfigView
import app.hononeko.miru.backup.BackupS3TestRequest
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.backup.S3BackupObject
import app.hononeko.miru.backup.S3EndpointUrlSafety
import app.hononeko.miru.backup.S3TargetSettings

private const val MILLIS_PER_DAY = 86_400_000L
private val MIRU_S3_BACKUP_ID_REGEX = Regex("""^miru-backup-[a-zA-Z0-9._-]+$""")
private val MIRU_S3_ARCHIVE_FILENAME_REGEX = Regex("""^miru-backup-[a-zA-Z0-9._-]+\.db\.gz(?:\.enc)?$""")

/**
 * Pure domain helpers for S3 backup target resolution, validation, unified inventory merging,
 * and retention candidate selection.
 */
internal object BackupS3Support {
    fun resolveEnvManagedTarget(s3Config: BackupS3Config): S3TargetSettings? {
        if (!s3Config.enabled) return null
        val endpoint = s3Config.endpoint?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val bucket = s3Config.bucket?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val accessKeyId = s3Config.accessKeyId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val secretAccessKey = s3Config.secretAccessKey?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return S3TargetSettings(
            enabled = true,
            envManaged = true,
            endpoint = endpoint,
            region = s3Config.region,
            bucket = bucket,
            prefix = s3Config.prefix,
            accessKeyId = accessKeyId,
            secretAccessKey = secretAccessKey,
            forcePathStyle = s3Config.forcePathStyle,
            storageMode = s3Config.storageMode,
            clientEncryption = s3Config.clientEncryption,
            retentionCount = s3Config.retentionCount,
            retentionDays = s3Config.retentionDays,
        )
    }

    fun decryptStoredTarget(
        record: BackupS3ConfigRecord,
        encryptionKey: String?,
    ): Either<MiruError, S3TargetSettings> =
        either {
            val accessKeyId =
                CredentialCrypto
                    .decrypt(
                        encrypted = record.encryptedAccessKeyId,
                        encryptionKey = encryptionKey,
                        purpose = CredentialPurpose.BACKUP_S3_ACCESS_KEY_ID,
                    ).bind()
            val secretAccessKey =
                CredentialCrypto
                    .decrypt(
                        encrypted = record.encryptedSecretAccessKey,
                        encryptionKey = encryptionKey,
                        purpose = CredentialPurpose.BACKUP_S3_SECRET_ACCESS_KEY,
                    ).bind()
            S3TargetSettings(
                enabled = record.enabled,
                envManaged = false,
                endpoint = record.endpoint,
                region = record.region,
                bucket = record.bucket,
                prefix = record.prefix,
                accessKeyId = accessKeyId,
                secretAccessKey = secretAccessKey,
                forcePathStyle = record.forcePathStyle,
                storageMode = record.storageMode,
                clientEncryption = record.clientEncryption,
                retentionCount = record.retentionCount,
                retentionDays = record.retentionDays,
            )
        }

    fun buildEnvManagedView(
        s3Config: BackupS3Config,
        archiveEncryptionKeyConfigured: Boolean,
    ): BackupS3ConfigView =
        BackupS3ConfigView(
            configured = true,
            enabled = s3Config.enabled,
            envManaged = true,
            endpoint = s3Config.endpoint,
            region = s3Config.region,
            bucket = s3Config.bucket,
            prefix = s3Config.prefix,
            accessKeyIdPreview = S3TargetSettings.maskAccessKeyId(s3Config.accessKeyId),
            hasCredentials = !s3Config.accessKeyId.isNullOrBlank() && !s3Config.secretAccessKey.isNullOrBlank(),
            forcePathStyle = s3Config.forcePathStyle,
            storageMode = s3Config.storageMode,
            clientEncryption = s3Config.clientEncryption,
            encryptionKeyConfigured = archiveEncryptionKeyConfigured,
            retentionCount = s3Config.retentionCount,
            retentionDays = s3Config.retentionDays,
            updatedAtMs = null,
        )

    fun buildStoredView(
        record: BackupS3ConfigRecord?,
        encryptionKey: String?,
        archiveEncryptionKeyConfigured: Boolean,
    ): BackupS3ConfigView {
        if (record == null) {
            return BackupS3ConfigView(
                configured = false,
                enabled = false,
                envManaged = false,
                encryptionKeyConfigured = archiveEncryptionKeyConfigured,
            )
        }
        val preview =
            CredentialCrypto
                .decrypt(
                    encrypted = record.encryptedAccessKeyId,
                    encryptionKey = encryptionKey,
                    purpose = CredentialPurpose.BACKUP_S3_ACCESS_KEY_ID,
                ).getOrNull()
                ?.let { S3TargetSettings.maskAccessKeyId(it) }
        return BackupS3ConfigView(
            configured = true,
            enabled = record.enabled,
            envManaged = false,
            endpoint = record.endpoint,
            region = record.region,
            bucket = record.bucket,
            prefix = record.prefix,
            accessKeyIdPreview = preview,
            hasCredentials = record.encryptedAccessKeyId.isNotBlank() && record.encryptedSecretAccessKey.isNotBlank(),
            forcePathStyle = record.forcePathStyle,
            storageMode = record.storageMode,
            clientEncryption = record.clientEncryption,
            encryptionKeyConfigured = archiveEncryptionKeyConfigured,
            retentionCount = record.retentionCount,
            retentionDays = record.retentionDays,
            updatedAtMs = record.updatedAtMs,
        )
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    fun validateAndEncryptRecord(
        update: BackupS3ConfigUpdate,
        existing: BackupS3ConfigRecord?,
        dbEncryptionKey: String?,
        archiveEncryptionKeyConfigured: Boolean,
        nowMs: Long,
    ): Either<MiruError, BackupS3ConfigRecord> =
        either {
            CredentialCrypto.validateKey(dbEncryptionKey).map {}.bind()
            val fieldErrors = linkedMapOf<String, String>()

            val endpoint =
                S3EndpointUrlSafety.validateEndpoint(update.endpoint).fold(
                    ifLeft = { err ->
                        fieldErrors["endpoint"] = err.fieldErrors["endpoint"] ?: err.message
                        ""
                    },
                    ifRight = { it },
                )
            val region =
                S3EndpointUrlSafety.validateRegion(update.region).fold(
                    ifLeft = { err ->
                        fieldErrors["region"] = err.fieldErrors["region"] ?: err.message
                        ""
                    },
                    ifRight = { it },
                )
            val bucket =
                S3EndpointUrlSafety.validateBucket(update.bucket).fold(
                    ifLeft = { err ->
                        fieldErrors["bucket"] = err.fieldErrors["bucket"] ?: err.message
                        ""
                    },
                    ifRight = { it },
                )
            val prefix =
                S3EndpointUrlSafety.normalizePrefix(update.prefix).fold(
                    ifLeft = { err ->
                        fieldErrors["prefix"] = err.fieldErrors["prefix"] ?: err.message
                        ""
                    },
                    ifRight = { it },
                )

            if (update.retentionCount != null &&
                update.retentionCount !in BackupConfig.MIN_RETENTION_COUNT..BackupConfig.MAX_RETENTION_COUNT
            ) {
                fieldErrors["retentionCount"] =
                    "must be between ${BackupConfig.MIN_RETENTION_COUNT} and ${BackupConfig.MAX_RETENTION_COUNT}"
            }
            if (update.retentionDays != null &&
                update.retentionDays !in BackupConfig.MIN_RETENTION_DAYS..BackupConfig.MAX_RETENTION_DAYS
            ) {
                fieldErrors["retentionDays"] =
                    "must be between ${BackupConfig.MIN_RETENTION_DAYS} and ${BackupConfig.MAX_RETENTION_DAYS}"
            }
            if (update.clientEncryption && !archiveEncryptionKeyConfigured) {
                fieldErrors["clientEncryption"] =
                    "requires BACKUP_S3_ENCRYPTION_KEY or MIRU_ENCRYPTION_KEY (at least ${CredentialCrypto.MIN_KEY_LENGTH} characters)"
            }
            if (endpoint.isNotEmpty()) {
                S3EndpointUrlSafety.validateAddressingStyle(endpoint, update.forcePathStyle).onLeft { err ->
                    fieldErrors["forcePathStyle"] = err.fieldErrors["forcePathStyle"] ?: err.message
                }
            }

            val newAccessKey = update.accessKeyId?.trim()?.takeIf { it.isNotEmpty() }
            val newSecretKey = update.secretAccessKey?.trim()?.takeIf { it.isNotEmpty() }
            if (newAccessKey == null && existing?.encryptedAccessKeyId.isNullOrBlank()) {
                fieldErrors["accessKeyId"] = "is required"
            }
            if (newSecretKey == null && existing?.encryptedSecretAccessKey.isNullOrBlank()) {
                fieldErrors["secretAccessKey"] = "is required"
            }

            ensure(fieldErrors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid S3 backup configuration",
                    fieldErrors = fieldErrors,
                )
            }

            val encryptedAccessKeyId =
                if (newAccessKey != null) {
                    CredentialCrypto
                        .encrypt(
                            plaintext = newAccessKey,
                            encryptionKey = dbEncryptionKey,
                            purpose = CredentialPurpose.BACKUP_S3_ACCESS_KEY_ID,
                        ).bind()
                } else {
                    existing?.encryptedAccessKeyId
                        ?: raise(MiruError.ValidationError("Access Key ID is required"))
                }

            val encryptedSecretAccessKey =
                if (newSecretKey != null) {
                    CredentialCrypto
                        .encrypt(
                            plaintext = newSecretKey,
                            encryptionKey = dbEncryptionKey,
                            purpose = CredentialPurpose.BACKUP_S3_SECRET_ACCESS_KEY,
                        ).bind()
                } else {
                    existing?.encryptedSecretAccessKey
                        ?: raise(MiruError.ValidationError("Secret Access Key is required"))
                }

            BackupS3ConfigRecord(
                enabled = update.enabled,
                endpoint = endpoint,
                region = region,
                bucket = bucket,
                prefix = prefix,
                forcePathStyle = update.forcePathStyle,
                storageMode = update.storageMode,
                clientEncryption = update.clientEncryption,
                encryptedAccessKeyId = encryptedAccessKeyId,
                encryptedSecretAccessKey = encryptedSecretAccessKey,
                retentionCount = update.retentionCount,
                retentionDays = update.retentionDays,
                updatedAtMs = nowMs,
            )
        }

    fun buildTestTarget(
        draft: BackupS3TestRequest?,
        fallback: S3TargetSettings?,
    ): Either<MiruError, S3TargetSettings> =
        either {
            val hasDraft =
                draft != null &&
                    listOf(
                        draft.endpoint,
                        draft.region,
                        draft.bucket,
                        draft.prefix,
                        draft.accessKeyId,
                        draft.secretAccessKey,
                        draft.forcePathStyle,
                    ).any { it != null }
            if (!hasDraft) {
                return@either fallback
                    ?: raise(
                        MiruError.ValidationError(
                            message = "S3 backup target is not configured",
                            fieldErrors = mapOf("endpoint" to "provide S3 settings or save an S3 target first"),
                        ),
                    )
            }

            val rawEndpoint = draft.endpoint?.trim()?.takeIf { it.isNotEmpty() } ?: fallback?.endpoint.orEmpty()
            val rawRegion = draft.region?.trim()?.takeIf { it.isNotEmpty() } ?: fallback?.region ?: BackupS3Config.DEFAULT_REGION
            val rawBucket = draft.bucket?.trim()?.takeIf { it.isNotEmpty() } ?: fallback?.bucket.orEmpty()
            val rawPrefix = draft.prefix ?: fallback?.prefix ?: BackupS3Config.DEFAULT_PREFIX
            val accessKeyId = draft.accessKeyId?.trim()?.takeIf { it.isNotEmpty() } ?: fallback?.accessKeyId.orEmpty()
            val secretAccessKey = draft.secretAccessKey?.trim()?.takeIf { it.isNotEmpty() } ?: fallback?.secretAccessKey.orEmpty()
            val forcePathStyle = draft.forcePathStyle ?: fallback?.forcePathStyle ?: false

            val fieldErrors = linkedMapOf<String, String>()
            val endpoint =
                S3EndpointUrlSafety.validateEndpoint(rawEndpoint).fold(
                    ifLeft = { err ->
                        fieldErrors["endpoint"] = err.fieldErrors["endpoint"] ?: err.message
                        ""
                    },
                    ifRight = { it },
                )
            val region =
                S3EndpointUrlSafety.validateRegion(rawRegion).fold(
                    ifLeft = { err ->
                        fieldErrors["region"] = err.fieldErrors["region"] ?: err.message
                        ""
                    },
                    ifRight = { it },
                )
            val bucket =
                S3EndpointUrlSafety.validateBucket(rawBucket).fold(
                    ifLeft = { err ->
                        fieldErrors["bucket"] = err.fieldErrors["bucket"] ?: err.message
                        ""
                    },
                    ifRight = { it },
                )
            val prefix =
                S3EndpointUrlSafety.normalizePrefix(rawPrefix).fold(
                    ifLeft = { err ->
                        fieldErrors["prefix"] = err.fieldErrors["prefix"] ?: err.message
                        ""
                    },
                    ifRight = { it },
                )
            if (accessKeyId.isBlank()) fieldErrors["accessKeyId"] = "is required"
            if (secretAccessKey.isBlank()) fieldErrors["secretAccessKey"] = "is required"
            if (endpoint.isNotEmpty()) {
                S3EndpointUrlSafety.validateAddressingStyle(endpoint, forcePathStyle).onLeft { err ->
                    fieldErrors["forcePathStyle"] = err.fieldErrors["forcePathStyle"] ?: err.message
                }
            }

            ensure(fieldErrors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid S3 connection test parameters",
                    fieldErrors = fieldErrors,
                )
            }

            S3TargetSettings(
                enabled = true,
                envManaged = fallback?.envManaged ?: false,
                endpoint = endpoint,
                region = region,
                bucket = bucket,
                prefix = prefix,
                accessKeyId = accessKeyId,
                secretAccessKey = secretAccessKey,
                forcePathStyle = forcePathStyle,
            )
        }

    fun mergeInventories(
        localBackups: List<BackupRecord>,
        s3Objects: List<S3BackupObject>,
    ): List<BackupRecord> {
        val byId = linkedMapOf<String, BackupRecord>()
        for (local in localBackups) {
            byId[local.id] = local.copy(location = BackupLocation.LOCAL)
        }
        for (s3Obj in s3Objects) {
            val id = backupIdFromS3Filename(s3Obj.filename) ?: continue
            val existing = byId[id]
            if (existing != null) {
                byId[id] =
                    existing.copy(
                        location = BackupLocation.BOTH,
                        encrypted = existing.encrypted || s3Obj.encrypted,
                        s3Key = s3Obj.key,
                        s3Error = null,
                    )
            } else {
                byId[id] =
                    BackupRecord(
                        id = id,
                        filename = s3Obj.filename,
                        trigger = BackupTrigger.fromFilenameMarker(s3Obj.filename),
                        createdAtMs = s3Obj.lastModifiedMs,
                        compressedSizeBytes = s3Obj.sizeBytes,
                        verified = true,
                        location = BackupLocation.S3,
                        encrypted = s3Obj.encrypted,
                        s3Key = s3Obj.key,
                    )
            }
        }
        return byId.values.sortedWith(compareByDescending<BackupRecord> { it.createdAtMs }.thenByDescending { it.id })
    }

    /**
     * Selects S3 scheduled backup objects eligible for pruning under [retentionCount]/[retentionDays].
     * Always protects manual backups, non-Miru keys, and index 0 (newest scheduled backup safety floor).
     */
    fun selectS3PruneCandidates(
        s3Objects: List<S3BackupObject>,
        nowMs: Long,
        retentionCount: Int,
        retentionDays: Int,
    ): List<S3BackupObject> {
        if (retentionCount <= 0 && retentionDays <= 0) return emptyList()
        val scheduledNewestFirst =
            s3Objects
                .filter { BackupTrigger.fromFilenameMarker(it.filename) == BackupTrigger.SCHEDULED }
                .sortedWith(compareByDescending<S3BackupObject> { it.lastModifiedMs }.thenByDescending { it.key })
        if (scheduledNewestFirst.size <= 1) return emptyList()

        val maxAgeMs = if (retentionDays > 0) retentionDays.toLong() * MILLIS_PER_DAY else null
        val candidates = mutableListOf<S3BackupObject>()
        // Index 0 is ALWAYS preserved as the safety floor (newest scheduled backup in S3).
        for (idx in 1 until scheduledNewestFirst.size) {
            val candidate = scheduledNewestFirst[idx]
            val exceedsCount = retentionCount > 0 && idx >= retentionCount
            val exceedsAge = maxAgeMs != null && (nowMs - candidate.lastModifiedMs) > maxAgeMs
            if (exceedsCount || exceedsAge) {
                candidates += candidate
            }
        }
        return candidates
    }

    fun isValidMiruS3BackupId(id: String): Boolean =
        !id.contains("..") && MIRU_S3_BACKUP_ID_REGEX.matches(id)

    fun isMiruS3ArchiveFilename(filename: String): Boolean =
        !filename.contains("..") && MIRU_S3_ARCHIVE_FILENAME_REGEX.matches(filename)

    fun backupIdFromS3Filename(filename: String): String? =
        when {
            filename.endsWith(".db.gz.enc") -> filename.removeSuffix(".db.gz.enc").takeIf { it.isNotEmpty() }
            filename.endsWith(".db.gz") -> filename.removeSuffix(".db.gz").takeIf { it.isNotEmpty() }
            else -> null
        }

    fun archiveKeyForBackup(
        prefix: String,
        backupId: String,
        encrypted: Boolean,
    ): String {
        val ext = if (encrypted) ".db.gz.enc" else ".db.gz"
        return "$prefix$backupId$ext"
    }

    fun sidecarKeyForBackup(
        prefix: String,
        backupId: String,
    ): String = "$prefix$backupId.meta.json"
}
