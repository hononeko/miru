package app.hononeko.miru.service

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.backup.BackupDeleteScope
import app.hononeko.miru.backup.BackupLocation
import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.backup.BackupRetentionPolicy
import app.hononeko.miru.backup.BackupS3ConfigUpdate
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.backup.DatabaseBackupSnapshotPort
import app.hononeko.miru.backup.S3BackupClient
import app.hononeko.miru.backup.S3BackupObject
import app.hononeko.miru.backup.S3ConnectionTestResult
import app.hononeko.miru.backup.S3DownloadStream
import app.hononeko.miru.backup.S3TargetSettings
import app.hononeko.miru.backup.SnapshotMetadata
import app.hononeko.miru.backup.SnapshotVerification
import app.hononeko.miru.config.BackupConfig
import app.hononeko.miru.config.BackupS3Config
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.BackupS3ConfigRecord
import app.hononeko.miru.persistence.model.BackupS3StorageMode
import app.hononeko.miru.persistence.port.DatabaseDialect
import app.hononeko.miru.persistence.repository.BackupS3ConfigRepository
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

private class DirectHeadTrackingS3Client(
    private val clock: () -> Long = System::currentTimeMillis,
) : S3BackupClient {
    val objects = linkedMapOf<String, Pair<ByteArray, Long>>()
    var listBackupsCalls = 0
    val headRequestedKeys = mutableListOf<String>()

    override suspend fun testConnection(target: S3TargetSettings): Either<MiruError, S3ConnectionTestResult> =
        S3ConnectionTestResult(ok = true, latencyMs = 5L, message = "ok").right()

    override suspend fun uploadFile(
        target: S3TargetSettings,
        key: String,
        filePath: Path,
        contentType: String,
        sha256Hex: String,
    ): Either<MiruError, Unit> {
        objects[key] = Files.readAllBytes(filePath) to clock()
        return Unit.right()
    }

    override suspend fun uploadBytes(
        target: S3TargetSettings,
        key: String,
        bytes: ByteArray,
        contentType: String,
    ): Either<MiruError, Unit> {
        objects[key] = bytes.copyOf() to clock()
        return Unit.right()
    }

    override suspend fun downloadBytes(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, ByteArray?> = objects[key]?.first?.copyOf().right()

    override suspend fun listBackups(target: S3TargetSettings): Either<MiruError, List<S3BackupObject>> {
        listBackupsCalls++
        return objects.entries
            .mapNotNull { (key, entry) ->
                if (!key.startsWith(target.prefix)) return@mapNotNull null
                val rel = key.removePrefix(target.prefix)
                if (!rel.endsWith(".db.gz") && !rel.endsWith(".db.gz.enc")) return@mapNotNull null
                S3BackupObject(
                    key = key,
                    filename = rel,
                    sizeBytes = entry.first.size.toLong(),
                    lastModifiedMs = entry.second,
                    etag = "etag",
                    encrypted = rel.endsWith(".db.gz.enc"),
                )
            }.right()
    }

    override suspend fun headBackup(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, S3BackupObject?> {
        headRequestedKeys += key
        val entry = objects[key] ?: return null.right()
        val rel = if (target.prefix.isNotEmpty()) key.removePrefix(target.prefix) else key.substringAfterLast('/')
        return S3BackupObject(
            key = key,
            filename = rel,
            sizeBytes = entry.first.size.toLong(),
            lastModifiedMs = entry.second,
            etag = "etag",
            encrypted = rel.endsWith(".db.gz.enc"),
        ).right()
    }

    override suspend fun openDownloadStream(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, S3DownloadStream> {
        val entry = objects[key] ?: return MiruError.NotFound("S3Backup", key).left()
        return S3DownloadStream(
            sizeBytes = entry.first.size.toLong(),
            contentType = if (key.endsWith(".enc")) "application/octet-stream" else "application/gzip",
            etag = "etag",
            stream = ByteArrayInputStream(entry.first),
        ).right()
    }

    override suspend fun deleteBackup(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, Unit> {
        objects.remove(key)
        return Unit.right()
    }
}

private class StubSnapshotPort : DatabaseBackupSnapshotPort {
    override val dialect: DatabaseDialect = DatabaseDialect.SQLITE
    override val supported: Boolean = true
    override val unsupportedReason: String? = null
    private val payload = "SQLite format 3\u0000decomposed-test-body".toByteArray(StandardCharsets.UTF_8)

    override suspend fun createSnapshot(targetPath: Path): Either<MiruError, SnapshotMetadata> {
        Files.write(targetPath, payload)
        return SnapshotMetadata(payload.size.toLong(), "64", true, "ok").right()
    }

    override suspend fun verifySnapshot(snapshotPath: Path): Either<MiruError, SnapshotVerification> =
        SnapshotVerification(true, "ok", "64", Files.size(snapshotPath)).right()

    override suspend fun measureDatabaseBytes(): Either<MiruError, Long> = (32L * 1024L).right()
}

private class MemoryS3ConfigRepo : BackupS3ConfigRepository {
    var stored: BackupS3ConfigRecord? = null

    override suspend fun get(): Either<MiruError.PersistenceError, BackupS3ConfigRecord?> = stored.right()

    override suspend fun upsert(record: BackupS3ConfigRecord): Either<MiruError.PersistenceError, BackupS3ConfigRecord> {
        stored = record
        return record.right()
    }

    override suspend fun delete(): Either<MiruError.PersistenceError, Boolean> {
        val existed = stored != null
        stored = null
        return existed.right()
    }
}

class DatabaseBackupDecomposedTest :
    FunSpec({
        test("LocalBackupArchiveStore validates containment, creates, verifies, downloads, and prunes backups") {
            val dir = Files.createTempDirectory("miru-local-store-test-")
            try {
                var nowMs = 1_700_000_000_000L
                var seq = 0
                val store =
                    LocalBackupArchiveStore(
                        snapshotPort = StubSnapshotPort(),
                        backupDir = dir,
                        clock = { nowMs },
                        usableSpaceProvider = { 512L * 1024L * 1024L },
                        idGenerator = { "id00000${++seq}" },
                    )

                // Reject traversal and leading dot IDs.
                store.resolveArchivePath(dir, "../escape").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                store.resolveArchivePath(dir, ".hidden").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

                // Sweeps orphan temp files.
                val orphan = dir.resolve(".tmp-crash.db")
                Files.writeString(orphan, "orphan")
                store.cleanupOrphanTempFiles(dir)
                Files.exists(orphan) shouldBe false

                // Creates two scheduled backups and one manual backup, verifies, and prunes older scheduled only.
                val sched1 = store.createCompressedBackup(dir, BackupTrigger.SCHEDULED, note = null).shouldBeRight()
                nowMs += 86_400_000L
                val manual = store.createCompressedBackup(dir, BackupTrigger.MANUAL, note = "keep me").shouldBeRight()
                nowMs += 86_400_000L
                val sched2 = store.createCompressedBackup(dir, BackupTrigger.SCHEDULED, note = null).shouldBeRight()

                val verify = store.verifyBackup(dir, sched2.id).shouldBeRight()
                verify.valid shouldBe true
                verify.checksumMatched shouldBe true

                val download = store.prepareLocalDownload(dir, manual.id).shouldBeRight()
                download.id shouldBe manual.id

                val pruned =
                    store.pruneScheduledBackups(
                        dir = dir,
                        nowMs = nowMs,
                        policy =
                            BackupRetentionPolicy(
                                retentionCount = 1,
                                defaultRetentionCount = 7,
                                retentionDays = 0,
                                defaultRetentionDays = 30,
                                countOverridden = true,
                                daysOverridden = false,
                            ),
                    )
                pruned shouldBe 1
                store.listBackups(dir).shouldBeRight().map { it.id }.toSet() shouldBe setOf(manual.id, sched2.id)
                store.hasLocalArchive(dir, sched1.id).shouldBeRight() shouldBe false
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("S3BackupConfigService encrypts UI-stored credentials and blocks edits when env-managed") {
            val encKey = TestCredentials.encryptionKey()
            val repo = MemoryS3ConfigRepo()
            val s3Client = DirectHeadTrackingS3Client()
            val accessKey = TestCredentials.token("s3-access")
            val secretKey = TestCredentials.token("s3-secret")

            val uiConfigService =
                S3BackupConfigService(
                    backupConfig = BackupConfig(),
                    s3ConfigRepository = repo,
                    s3Client = s3Client,
                    encryptionKey = encKey,
                )

            val saved =
                uiConfigService
                    .saveS3Config(
                        BackupS3ConfigUpdate(
                            enabled = true,
                            endpoint = "https://s3.example.test",
                            region = "us-east-1",
                            bucket = "miru-backups",
                            prefix = "nightly/",
                            accessKeyId = accessKey,
                            secretAccessKey = secretKey,
                            forcePathStyle = true,
                            storageMode = BackupS3StorageMode.MIRROR,
                            clientEncryption = true,
                        ),
                    ).shouldBeRight()

            assertSoftly(saved) {
                configured shouldBe true
                enabled shouldBe true
                hasCredentials shouldBe true
                clientEncryption shouldBe true
            }
            val resolved = uiConfigService.resolveActiveS3Target().shouldBeRight().shouldNotBeNull()
            resolved.accessKeyId shouldBe accessKey
            resolved.secretAccessKey shouldBe secretKey
            uiConfigService.testS3Connection().shouldBeRight().ok shouldBe true

            // Env-managed config rejects UI writes/deletes with 409 Conflict.
            val envConfigService =
                S3BackupConfigService(
                    backupConfig =
                        BackupConfig(
                            s3 =
                                BackupS3Config(
                                    enabled = true,
                                    endpoint = "https://env-s3.example.test",
                                    bucket = "env-bucket",
                                    accessKeyId = accessKey,
                                    secretAccessKey = secretKey,
                                ),
                        ),
                    s3ConfigRepository = repo,
                    s3Client = s3Client,
                    encryptionKey = encKey,
                )
            envConfigService.getS3Config().shouldBeRight().envManaged shouldBe true
            envConfigService.deleteS3Config().shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
        }

        test("S3BackupSyncCoordinator resolves downloads and deletes directly via HEAD with zero listBackups scans") {
            val dir = Files.createTempDirectory("miru-s3-sync-test-")
            try {
                val encKey = TestCredentials.encryptionKey()
                val accessKey = TestCredentials.token("s3-ak")
                val secretKey = TestCredentials.token("s3-sk")
                val s3Client = DirectHeadTrackingS3Client()
                val localStore =
                    LocalBackupArchiveStore(
                        snapshotPort = StubSnapshotPort(),
                        backupDir = dir,
                        usableSpaceProvider = { 512L * 1024L * 1024L },
                        idGenerator = { "direct01" },
                    )
                val configService =
                    S3BackupConfigService(
                        backupConfig =
                            BackupConfig(
                                s3 =
                                    BackupS3Config(
                                        enabled = true,
                                        endpoint = "https://s3.example.test",
                                        bucket = "miru-bkt",
                                        prefix = "prod/",
                                        accessKeyId = accessKey,
                                        secretAccessKey = secretKey,
                                        clientEncryption = false,
                                        storageMode = BackupS3StorageMode.MIRROR,
                                    ),
                            ),
                        s3Client = s3Client,
                        encryptionKey = encKey,
                    )
                val coordinator =
                    S3BackupSyncCoordinator(
                        localStore = localStore,
                        s3ConfigService = configService,
                        s3Client = s3Client,
                    )

                val localRecord = localStore.createCompressedBackup(dir, BackupTrigger.MANUAL, note = null).shouldBeRight()
                val target = configService.resolveActiveS3Target().shouldBeRight().shouldNotBeNull()
                val uploaded =
                    coordinator
                        .performS3Upload(
                            dir = dir,
                            localArchivePath = dir.resolve(localRecord.filename),
                            record = localRecord,
                            target = target,
                            trigger = BackupTrigger.MANUAL,
                            metricsListener = BackupMetricsListener.Noop,
                        ).shouldBeRight()
                uploaded.location shouldBe BackupLocation.BOTH
                uploaded.s3Key shouldBe "prod/${localRecord.id}.db.gz"

                // Reset counters and verify download resolves directly via HEAD (ZERO listBackups calls!).
                s3Client.listBackupsCalls = 0
                s3Client.headRequestedKeys.clear()
                val remoteHandle = coordinator.prepareS3Download(localRecord.id, dir).shouldBeRight()
                remoteHandle.downloadStream.use { it.stream.readAllBytes().isNotEmpty() shouldBe true }
                assertSoftly {
                    s3Client.listBackupsCalls shouldBe 0
                    s3Client.headRequestedKeys shouldHaveSize 1
                    s3Client.headRequestedKeys.first() shouldBe "prod/${localRecord.id}.db.gz"
                }

                // Verify S3-only delete also uses direct HEAD lookup (ZERO listBackups calls!) and clears local sidecar s3Key.
                s3Client.headRequestedKeys.clear()
                val deleted =
                    coordinator
                        .deleteS3Backup(
                            id = localRecord.id,
                            dir = dir,
                            hasLocal = true,
                            scope = BackupDeleteScope.S3,
                        ).shouldBeRight()
                assertSoftly {
                    deleted shouldBe true
                    s3Client.listBackupsCalls shouldBe 0
                    s3Client.headRequestedKeys shouldHaveSize 1
                    localStore.readSidecarForIdOrNull(dir, localRecord.id)?.s3Key.shouldBeNull()
                }

                // Verify S3-only encrypted archive (no local sidecar, clientEncryption currently false) is still found
                // by deterministic fallback probe (.db.gz -> .db.gz.enc) without calling listBackups.
                val remoteOnlyId = "miru-backup-20261225T000000Z-manual-enc00001"
                val encKeyPath = "prod/$remoteOnlyId.db.gz.enc"
                s3Client.objects[encKeyPath] = "encrypted-bytes".toByteArray() to 1_700_000_000_000L
                s3Client.headRequestedKeys.clear()
                val fallbackHandle = coordinator.prepareS3Download(remoteOnlyId, dir).shouldBeRight()
                fallbackHandle.downloadStream.close()
                assertSoftly {
                    fallbackHandle.encrypted shouldBe true
                    s3Client.listBackupsCalls shouldBe 0
                    s3Client.headRequestedKeys shouldBe listOf("prod/$remoteOnlyId.db.gz", encKeyPath)
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
