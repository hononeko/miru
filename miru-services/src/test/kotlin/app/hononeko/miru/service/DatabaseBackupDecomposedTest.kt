package app.hononeko.miru.service

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.backup.BackupDeleteScope
import app.hononeko.miru.backup.BackupLocation
import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.backup.BackupRetentionPolicy
import app.hononeko.miru.backup.BackupS3ConfigUpdate
import app.hononeko.miru.backup.BackupS3TestRequest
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
import app.hononeko.miru.domain.error.UpstreamFailureReason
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
    var testConnectionCalls = 0
    var lastTestedTarget: S3TargetSettings? = null
    val headRequestedKeys = mutableListOf<String>()
    var missingHeadError: MiruError? = null

    override suspend fun testConnection(target: S3TargetSettings): Either<MiruError, S3ConnectionTestResult> {
        testConnectionCalls++
        lastTestedTarget = target
        return S3ConnectionTestResult(ok = true, latencyMs = 5L, message = "ok").right()
    }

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
        val entry = objects[key] ?: return missingHeadError?.left() ?: null.right()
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

            // Env-managed config rejects UI writes/deletes and non-empty test overrides with 409 Conflict.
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

            // Empty / null test payloads test the declared env-managed target cleanly.
            s3Client.testConnectionCalls = 0
            envConfigService.testS3Connection(null).shouldBeRight().ok shouldBe true
            envConfigService.testS3Connection(BackupS3TestRequest()).shouldBeRight().ok shouldBe true
            assertSoftly {
                s3Client.testConnectionCalls shouldBe 2
                s3Client.lastTestedTarget?.endpoint shouldBe "https://env-s3.example.test"
                s3Client.lastTestedTarget?.bucket shouldBe "env-bucket"
            }

            // Any override field fails closed with 409 Conflict without contacting S3.
            val overrideRequests =
                listOf(
                    BackupS3TestRequest(endpoint = "https://other.example.test"),
                    BackupS3TestRequest(region = "eu-west-1"),
                    BackupS3TestRequest(bucket = "other-bucket"),
                    BackupS3TestRequest(prefix = "other/"),
                    BackupS3TestRequest(prefix = ""),
                    BackupS3TestRequest(accessKeyId = TestCredentials.token("override-ak")),
                    BackupS3TestRequest(secretAccessKey = TestCredentials.token("override-sk")),
                    BackupS3TestRequest(forcePathStyle = true),
                )
            for (override in overrideRequests) {
                envConfigService.testS3Connection(override).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            }
            s3Client.testConnectionCalls shouldBe 2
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

        test("DatabaseBackupService.deleteBackup(ALL) deletes old-prefix S3 object after prefix is cleared to empty") {
            val dir = Files.createTempDirectory("miru-s3-old-prefix-delete-")
            try {
                val encKey = TestCredentials.encryptionKey()
                val accessKey = TestCredentials.token("s3-ak")
                val secretKey = TestCredentials.token("s3-sk")
                val s3Client = DirectHeadTrackingS3Client()
                val s3Repo = MemoryS3ConfigRepo()
                val service =
                    DatabaseBackupService(
                        snapshotPort = StubSnapshotPort(),
                        backupDir = dir,
                        s3ConfigRepository = s3Repo,
                        s3Client = s3Client,
                        encryptionKey = encKey,
                        usableSpaceProvider = { 512L * 1024L * 1024L },
                        idGenerator = { "prefix01" },
                    )

                // Upload backup under old-prefix/
                service
                    .saveS3Config(
                        BackupS3ConfigUpdate(
                            enabled = true,
                            endpoint = "https://s3.example.test",
                            region = "us-east-1",
                            bucket = "miru-bkt",
                            prefix = "old-prefix/",
                            accessKeyId = accessKey,
                            secretAccessKey = secretKey,
                            forcePathStyle = true,
                            storageMode = BackupS3StorageMode.MIRROR,
                            clientEncryption = false,
                        ),
                    ).shouldBeRight()
                val created = service.createBackup(BackupTrigger.MANUAL).shouldBeRight()
                val oldPrefixKey = "old-prefix/${created.id}.db.gz"
                created.s3Key shouldBe oldPrefixKey
                s3Client.objects.containsKey(oldPrefixKey) shouldBe true

                // Clear S3 prefix to empty string ""
                service
                    .saveS3Config(
                        BackupS3ConfigUpdate(
                            enabled = true,
                            endpoint = "https://s3.example.test",
                            region = "us-east-1",
                            bucket = "miru-bkt",
                            prefix = "",
                            accessKeyId = accessKey,
                            secretAccessKey = secretKey,
                            forcePathStyle = true,
                            storageMode = BackupS3StorageMode.MIRROR,
                            clientEncryption = false,
                        ),
                    ).shouldBeRight()

                // deleteBackup(ALL) must capture sidecar.s3Key BEFORE deleting local .meta.json and remove old-prefix object on S3
                s3Client.headRequestedKeys.clear()
                service.deleteBackup(created.id, BackupDeleteScope.ALL).shouldBeRight()

                assertSoftly {
                    Files.exists(dir.resolve("${created.id}.db.gz")) shouldBe false
                    Files.exists(dir.resolve("${created.id}.meta.json")) shouldBe false
                    s3Client.objects.containsKey(oldPrefixKey) shouldBe false
                    s3Client.headRequestedKeys.first() shouldBe oldPrefixKey
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("S3BackupSyncCoordinator enforces strict Miru filename scope and handles HTTP 403 missing-object HEAD semantics") {
            val dir = Files.createTempDirectory("miru-s3-403-scope-test-")
            try {
                val encKey = TestCredentials.encryptionKey()
                val accessKey = TestCredentials.token("s3-ak")
                val secretKey = TestCredentials.token("s3-sk")
                val s3Client = DirectHeadTrackingS3Client()
                val s3Repo = MemoryS3ConfigRepo()
                val service =
                    DatabaseBackupService(
                        snapshotPort = StubSnapshotPort(),
                        backupDir = dir,
                        s3ConfigRepository = s3Repo,
                        s3Client = s3Client,
                        encryptionKey = encKey,
                        usableSpaceProvider = { 512L * 1024L * 1024L },
                        idGenerator = { "local001" },
                    )
                // Create a local-only backup before enabling S3 (sidecar has s3Key = null)
                val localOnly = service.createBackup(BackupTrigger.MANUAL).shouldBeRight()
                localOnly.s3Key.shouldBeNull()

                service
                    .saveS3Config(
                        BackupS3ConfigUpdate(
                            enabled = true,
                            endpoint = "https://s3.example.test",
                            region = "us-east-1",
                            bucket = "miru-bkt",
                            prefix = "prod/",
                            accessKeyId = accessKey,
                            secretAccessKey = secretKey,
                            forcePathStyle = true,
                            storageMode = BackupS3StorageMode.MIRROR,
                            clientEncryption = false,
                        ),
                    ).shouldBeRight()

                // 1. Strict Miru filename scope: arbitrary non-Miru .db.gz objects in the same prefix cannot be downloaded or deleted
                s3Client.objects["prod/other-app-dump.db.gz"] = "secret-other-app".toByteArray() to 1_700_000_000_000L
                s3Client.headRequestedKeys.clear()
                service.prepareDownload("other-app-dump", location = "s3").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                service.deleteBackup("other-app-dump", BackupDeleteScope.S3).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                assertSoftly {
                    s3Client.headRequestedKeys shouldHaveSize 0
                    s3Client.objects.containsKey("prod/other-app-dump.db.gz") shouldBe true
                }

                // 2. HTTP 403 on missing .db.gz continues probing .db.gz.enc and succeeds when encrypted object exists
                val forbiddenErr =
                    MiruError.UpstreamUnavailable(
                        provider = "s3",
                        message = "S3 HeadObject failed (HTTP 403 - AccessDenied)",
                        reason = UpstreamFailureReason.CLIENT_ERROR,
                        httpStatusCode = 403,
                    )
                s3Client.missingHeadError = forbiddenErr
                val remoteEncId = "miru-backup-20261225T010000Z-manual-enc40301"
                val remoteEncKey = "prod/$remoteEncId.db.gz.enc"
                s3Client.objects[remoteEncKey] = "enc-payload".toByteArray() to 1_700_000_000_000L
                s3Client.headRequestedKeys.clear()

                val dl = service.prepareDownload(remoteEncId, location = "s3").shouldBeRight()
                (dl as app.hononeko.miru.backup.BackupDownloadHandle.RemoteStream).downloadStream.close()
                assertSoftly {
                    dl.encrypted shouldBe true
                    s3Client.headRequestedKeys shouldBe listOf("prod/$remoteEncId.db.gz", remoteEncKey)
                }

                // 3. Real HTTP 500 error fails fast without probing remaining candidates
                val serverErr =
                    MiruError.UpstreamUnavailable(
                        provider = "s3",
                        message = "S3 HeadObject failed (HTTP 500 - InternalError)",
                        reason = UpstreamFailureReason.SERVER_ERROR,
                        httpStatusCode = 500,
                    )
                s3Client.missingHeadError = serverErr
                s3Client.headRequestedKeys.clear()
                service
                    .prepareDownload(remoteEncId, location = "s3")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    .httpStatusCode shouldBe 500
                s3Client.headRequestedKeys shouldBe listOf("prod/$remoteEncId.db.gz")

                // 4. Restore 403 missing semantics: missing S3-only download & explicit S3 delete still surface 403
                s3Client.missingHeadError = forbiddenErr
                val missingId = "miru-backup-20261225T020000Z-manual-miss0001"
                service
                    .prepareDownload(missingId, location = "s3")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    .httpStatusCode shouldBe 403
                service
                    .deleteBackup(missingId, BackupDeleteScope.S3)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    .httpStatusCode shouldBe 403

                // 5. Deleting an unrecorded local-only backup with scope=ALL succeeds despite 403 HEAD on missing S3 keys
                s3Client.headRequestedKeys.clear()
                service.deleteBackup(localOnly.id, BackupDeleteScope.ALL).shouldBeRight()
                Files.exists(dir.resolve("${localOnly.id}.db.gz")) shouldBe false
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
