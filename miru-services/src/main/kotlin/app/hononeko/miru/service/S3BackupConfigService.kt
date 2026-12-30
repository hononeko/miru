package app.hononeko.miru.service

import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.backup.BackupS3ConfigUpdate
import app.hononeko.miru.backup.BackupS3ConfigView
import app.hononeko.miru.backup.engine.BackupS3Support
import app.hononeko.miru.backup.BackupS3TestRequest
import app.hononeko.miru.backup.S3BackupClient
import app.hononeko.miru.backup.S3ConnectionTestResult
import app.hononeko.miru.backup.S3TargetSettings
import app.hononeko.miru.config.BackupConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.repository.BackupS3ConfigRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure

/**
 * Resolves, validates, encrypts, and tests S3 off-site backup target configurations across
 * environment-managed and Admin-UI-stored settings.
 */
class S3BackupConfigService(
    private val backupConfig: BackupConfig = BackupConfig(),
    private val s3ConfigRepository: BackupS3ConfigRepository? = null,
    private val s3Client: S3BackupClient? = null,
    private val encryptionKey: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val effectiveArchiveEncryptionKey: String?
        get() =
            backupConfig.s3.encryptionKey?.trim()?.takeIf { it.isNotEmpty() }
                ?: encryptionKey?.trim()?.takeIf { it.isNotEmpty() }

    val isArchiveEncryptionKeyConfigured: Boolean
        get() = (effectiveArchiveEncryptionKey?.length ?: 0) >= CredentialCrypto.MIN_KEY_LENGTH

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
            ensure(!backupConfig.s3.isEnvManaged) {
                MiruError.Conflict(
                    "S3 backup target is managed via environment variables and cannot be removed from the Admin UI",
                )
            }
            s3ConfigRepository?.delete()?.map {}?.bind() ?: Unit
        }

    suspend fun testS3Connection(draft: BackupS3TestRequest? = null): Either<MiruError, S3ConnectionTestResult> =
        either {
            val envManaged = backupConfig.s3.isEnvManaged
            if (envManaged) {
                ensure(draft == null || !draft.hasOverrideFields()) {
                    MiruError.Conflict(
                        "S3 backup target is managed via environment variables; connection tests cannot override S3 settings",
                    )
                }
            }
            val client = s3Client ?: raise(MiruError.InternalError("S3 backup client is not configured"))
            val fallback = resolveAnyConfiguredS3Target().getOrNull()
            val effectiveDraft = if (envManaged) null else draft
            val target = BackupS3Support.buildTestTarget(effectiveDraft, fallback).bind()
            client.testConnection(target).bind()
        }

    suspend fun resolveActiveS3Target(): Either<MiruError, S3TargetSettings?> =
        either {
            if (backupConfig.s3.isEnvManaged) {
                return@either BackupS3Support.resolveEnvManagedTarget(backupConfig.s3)
            }
            val stored = s3ConfigRepository?.get()?.bind() ?: return@either null
            if (!stored.enabled) return@either null
            BackupS3Support.decryptStoredTarget(stored, encryptionKey).bind()
        }

    suspend fun resolveAnyConfiguredS3Target(): Either<MiruError, S3TargetSettings?> =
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

    private fun BackupS3TestRequest.hasOverrideFields(): Boolean =
        !endpoint.isNullOrBlank() ||
            !region.isNullOrBlank() ||
            !bucket.isNullOrBlank() ||
            prefix != null ||
            !accessKeyId.isNullOrBlank() ||
            !secretAccessKey.isNullOrBlank() ||
            forcePathStyle != null
}
