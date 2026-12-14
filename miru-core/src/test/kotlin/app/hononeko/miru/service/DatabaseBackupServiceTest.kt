package app.hononeko.miru.service

import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.backup.BackupPolicyUpdate
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.backup.DatabaseBackupSnapshotPort
import app.hononeko.miru.backup.SnapshotMetadata
import app.hononeko.miru.backup.SnapshotVerification
import app.hononeko.miru.backup.UnsupportedDatabaseBackupSnapshotPort
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.BackupConfig
import app.hononeko.miru.config.BackupDirResolution
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.resolveBackupDir
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseDialect
import app.hononeko.miru.persistence.model.BackupSettingsRecord
import app.hononeko.miru.persistence.repository.BackupSettingsRepository
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private class FakeSnapshotPort(
    override val dialect: DatabaseDialect = DatabaseDialect.SQLITE,
    override val supported: Boolean = true,
    override val unsupportedReason: String? = null,
    var databaseBytes: Long = 64L * 1024L,
    var schemaVersion: String? = "64",
    var quickCheckOk: Boolean = true,
    var quickCheckMessage: String = "ok",
    var payloadBytes: ByteArray = "SQLite format 3\u0000miru-snapshot-body".toByteArray(StandardCharsets.UTF_8),
    var failCreateError: MiruError? = null,
    var onCreateHook: (suspend () -> Unit)? = null,
) : DatabaseBackupSnapshotPort {
    override suspend fun createSnapshot(targetPath: Path): Either<MiruError, SnapshotMetadata> {
        onCreateHook?.invoke()
        failCreateError?.let { return it.left() }
        Files.write(targetPath, payloadBytes)
        return SnapshotMetadata(
            uncompressedSizeBytes = payloadBytes.size.toLong(),
            schemaVersion = schemaVersion,
            quickCheckOk = quickCheckOk,
            quickCheckMessage = quickCheckMessage,
        ).right()
    }

    override suspend fun verifySnapshot(snapshotPath: Path): Either<MiruError, SnapshotVerification> =
        SnapshotVerification(
            quickCheckOk = quickCheckOk,
            quickCheckMessage = quickCheckMessage,
            schemaVersion = schemaVersion,
            uncompressedSizeBytes = Files.size(snapshotPath),
        ).right()

    override suspend fun measureDatabaseBytes(): Either<MiruError, Long> = databaseBytes.right()
}

private class RecordingBackupMetrics : BackupMetricsListener {
    var completedCount = 0
    var failedCount = 0
    var prunedTotal = 0
    var lastTrigger: BackupTrigger? = null
    var lastSizeBytes: Long? = null
    var lastStoredCount: Int? = null
    var lastStoredBytes: Long? = null

    override fun onBackupCompleted(
        trigger: BackupTrigger,
        durationNanos: Long,
        compressedSizeBytes: Long,
        completedAtEpochSeconds: Long,
    ) {
        completedCount++
        lastTrigger = trigger
        lastSizeBytes = compressedSizeBytes
    }

    override fun onBackupFailed(
        trigger: BackupTrigger,
        durationNanos: Long,
    ) {
        failedCount++
        lastTrigger = trigger
    }

    override fun onStoredInventoryUpdated(
        storedCount: Int,
        storedBytes: Long,
    ) {
        lastStoredCount = storedCount
        lastStoredBytes = storedBytes
    }

    override fun onBackupsPruned(count: Int) {
        prunedTotal += count
    }
}

private class InMemoryBackupSettingsRepo(
    var current: BackupSettingsRecord? = null,
) : BackupSettingsRepository {
    override suspend fun get(): Either<MiruError.PersistenceError, BackupSettingsRecord?> = current.right()

    override suspend fun upsert(record: BackupSettingsRecord): Either<MiruError.PersistenceError, BackupSettingsRecord> {
        current = record
        return record.right()
    }
}

class DatabaseBackupServiceTest :
    FunSpec({
        fun testAppConfig(
            database: DatabaseConfig,
            backupDir: String? = null,
        ): AppConfig =
            AppConfig(
                server = ServerConfig(host = "127.0.0.1", port = 8080),
                database = database,
                session = SessionConfig(),
                auth = AuthConfig(mode = AuthMode.NONE),
                backup = BackupConfig(dir = backupDir),
            )

        test("resolveBackupDir returns Unsupported for PostgreSQL and in-memory or URI SQLite") {
            val pg =
                resolveBackupDir(
                    testAppConfig(DatabaseConfig.Postgres("jdbc:postgresql://localhost:5432/miru", "miru", "pw")),
                )
            pg.shouldBeInstanceOf<BackupDirResolution.Unsupported>().dialect shouldBe "postgres"

            val mem = resolveBackupDir(testAppConfig(DatabaseConfig.Sqlite(":memory:")))
            mem.shouldBeInstanceOf<BackupDirResolution.Unsupported>().dialect shouldBe "sqlite"

            val uri = resolveBackupDir(testAppConfig(DatabaseConfig.Sqlite("file:miru?mode=memory&cache=shared")))
            uri.shouldBeInstanceOf<BackupDirResolution.Unsupported>().dialect shouldBe "sqlite"
        }

        test("resolveBackupDir defaults to <sqliteParent>/backups, creates 0700 dir, respects BACKUP_DIR, and rejects tmpfs") {
            val root = Files.createTempDirectory("miru-backup-resolve-")
            try {
                val sqlitePath = root.resolve("miru.db")
                val defaultRes =
                    resolveBackupDir(
                        config = testAppConfig(DatabaseConfig.Sqlite(sqlitePath.toString())),
                        fileStoreTypeResolver = { "ext4" },
                    ).shouldBeInstanceOf<BackupDirResolution.Available>()
                defaultRes.directory shouldBe root.resolve("backups").toAbsolutePath().normalize()
                Files.isDirectory(defaultRes.directory) shouldBe true
                PosixFilePermissions.toString(Files.getPosixFilePermissions(defaultRes.directory)) shouldBe "rwx------"

                val customDir = root.resolve("custom-backups")
                val customRes =
                    resolveBackupDir(
                        config = testAppConfig(DatabaseConfig.Sqlite(sqlitePath.toString()), backupDir = customDir.toString()),
                        fileStoreTypeResolver = { "ext4" },
                    ).shouldBeInstanceOf<BackupDirResolution.Available>()
                customRes.directory shouldBe customDir.toAbsolutePath().normalize()

                val tmpfsRes =
                    resolveBackupDir(
                        config = testAppConfig(DatabaseConfig.Sqlite(sqlitePath.toString()), backupDir = customDir.toString()),
                        fileStoreTypeResolver = { "tmpfs" },
                    ).shouldBeInstanceOf<BackupDirResolution.Unavailable>()
                tmpfsRes.reason shouldContain "tmpfs"
            } finally {
                root.toFile().deleteRecursively()
            }
        }

        test("AppConfigLoader parses BACKUP_DIR and rejects control characters") {
            val valid =
                AppConfigLoader
                    .load(env = mapOf("AUTH_MODE" to "none", "BACKUP_DIR" to "/data/custom-backups"))
                    .shouldBeRight()
            valid.backup.dir shouldBe "/data/custom-backups"

            val invalid =
                AppConfigLoader
                    .load(env = mapOf("AUTH_MODE" to "none", "BACKUP_DIR" to "/data/bad\npath"))
                    .shouldBeLeft()
            invalid.fieldErrors.containsKey("BACKUP_DIR") shouldBe true
        }

        test("creates verified gzip backup with 0600 permissions, sidecar metadata, webhook, metrics, download, verify & delete") {
            val dir = Files.createTempDirectory("miru-backup-svc-")
            try {
                val port = FakeSnapshotPort()
                val emitted = mutableListOf<WebhookEvent>()
                val metrics = RecordingBackupMetrics()
                var nowMs = 1_765_700_000_000L
                val service =
                    DatabaseBackupService(
                        snapshotPort = port,
                        backupDir = dir,
                        appVersion = "2.1.0",
                        webhookEmitter = WebhookEmitter { event -> emitted.add(event) },
                        metricsListener = metrics,
                        clock = { nowMs },
                        usableSpaceProvider = { 512L * 1024L * 1024L },
                        idGenerator = { "abcd1234" },
                    )

                // Plant an orphan temp file to confirm startup cleanup removes it
                val orphan = dir.resolve(".tmp-stale.db")
                Files.writeString(orphan, "stale")
                service.initializeOnStartup()
                Files.exists(orphan) shouldBe false

                val created = service.createBackup(BackupTrigger.MANUAL, note = "  Pre-upgrade snapshot  ").shouldBeRight()
                created.id shouldBe "miru-backup-20251214T081320Z-manual-abcd1234"
                created.filename shouldBe "${created.id}.db.gz"
                created.trigger shouldBe BackupTrigger.MANUAL
                created.verified shouldBe true
                created.schemaVersion shouldBe "64"
                created.appVersion shouldBe "2.1.0"
                created.note shouldBe "Pre-upgrade snapshot"
                created.sha256.shouldNotBeNull().length shouldBe 64
                created.uncompressedSha256.shouldNotBeNull().length shouldBe 64
                created.compressedSizeBytes shouldBeGreaterThan 0L
                created.uncompressedSizeBytes shouldBe port.payloadBytes.size.toLong()

                val archivePath = dir.resolve(created.filename)
                val sidecarPath = dir.resolve("${created.id}.meta.json")
                Files.exists(archivePath) shouldBe true
                Files.exists(sidecarPath) shouldBe true
                PosixFilePermissions.toString(Files.getPosixFilePermissions(archivePath)) shouldBe "rw-------"
                PosixFilePermissions.toString(Files.getPosixFilePermissions(sidecarPath)) shouldBe "rw-------"

                // Gzip content matches original payload
                val gunzipped = GZIPInputStream(Files.newInputStream(archivePath)).use { it.readBytes() }
                gunzipped shouldBe port.payloadBytes

                // Webhook & metrics fired
                emitted shouldHaveSize 1
                val completedEvent = emitted.single().shouldBeInstanceOf<WebhookEvent.BackupCompleted>()
                completedEvent.backupId shouldBe created.id
                completedEvent.trigger shouldBe "manual"
                metrics.completedCount shouldBe 1
                metrics.lastStoredCount shouldBe 1

                // Overview lists the backup
                val overview = service.getOverview().shouldBeRight()
                overview.supported shouldBe true
                overview.backups shouldHaveSize 1
                overview.totalBackupBytes shouldBe created.compressedSizeBytes

                // Prepare download succeeds
                val download = service.prepareDownload(created.id).shouldBeRight()
                download.filename shouldBe created.filename
                download.sha256 shouldBe created.sha256
                download.sizeBytes shouldBe created.compressedSizeBytes

                // Re-verify succeeds
                nowMs += 5_000L
                val verified = service.verifyBackup(created.id).shouldBeRight()
                verified.valid shouldBe true
                verified.checksumMatched shouldBe true
                verified.quickCheckOk shouldBe true
                verified.computedSha256 shouldBe created.sha256

                // Delete removes both archive and sidecar
                service.deleteBackup(created.id).shouldBeRight()
                Files.exists(archivePath) shouldBe false
                Files.exists(sidecarPath) shouldBe false
                service.getOverview().shouldBeRight().backups.shouldBeEmpty()
                metrics.lastStoredCount shouldBe 0
                metrics.lastStoredBytes shouldBe 0L

                // Deleting again returns NotFound
                service.deleteBackup(created.id).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("enforces single-flight mutex (409 Conflict) and pre-flight disk-space check (503 ServiceUnavailable)") {
            val dir = Files.createTempDirectory("miru-backup-guard-")
            try {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val port =
                    FakeSnapshotPort(
                        onCreateHook = {
                            entered.complete(Unit)
                            release.await()
                        },
                    )
                val service =
                    DatabaseBackupService(
                        snapshotPort = port,
                        backupDir = dir,
                        usableSpaceProvider = { 512L * 1024L * 1024L },
                    )

                val firstJob = async { service.createBackup(BackupTrigger.MANUAL) }
                entered.await()

                service.getOverview().shouldBeRight().backupInProgress shouldBe true
                val conflict = service.createBackup(BackupTrigger.MANUAL).shouldBeLeft()
                conflict.shouldBeInstanceOf<MiruError.Conflict>()
                conflict.message shouldContain "already in progress"

                release.complete(Unit)
                firstJob.await().shouldBeRight()
                service.getOverview().shouldBeRight().backupInProgress shouldBe false

                // Insufficient disk space triggers ServiceUnavailable + backup.failed webhook + failure metric
                val emitted = mutableListOf<WebhookEvent>()
                val metrics = RecordingBackupMetrics()
                val lowDiskService =
                    DatabaseBackupService(
                        snapshotPort = FakeSnapshotPort(databaseBytes = 100L * 1024L * 1024L),
                        backupDir = dir,
                        webhookEmitter = WebhookEmitter { emitted.add(it) },
                        metricsListener = metrics,
                        usableSpaceProvider = { 10L * 1024L * 1024L },
                    )
                val diskErr = lowDiskService.createBackup(BackupTrigger.MANUAL).shouldBeLeft()
                diskErr.shouldBeInstanceOf<MiruError.ServiceUnavailable>()
                diskErr.message shouldContain "Insufficient disk space"
                emitted.single().shouldBeInstanceOf<WebhookEvent.BackupFailed>()
                metrics.failedCount shouldBe 1
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("detects tampered archives on verify, rejects invalid IDs and symlinks, and handles bare .db.gz files") {
            val dir = Files.createTempDirectory("miru-backup-verify-")
            val outside = Files.createTempDirectory("miru-backup-outside-")
            try {
                val port = FakeSnapshotPort()
                val service =
                    DatabaseBackupService(
                        snapshotPort = port,
                        backupDir = dir,
                        usableSpaceProvider = { 512L * 1024L * 1024L },
                        idGenerator = { "11223344" },
                    )
                val created = service.createBackup(BackupTrigger.MANUAL).shouldBeRight()

                // Tamper the archive with different valid gzip bytes -> checksum mismatch
                val tamperedBytes =
                    ByteArrayOutputStream().use { baos ->
                        GZIPOutputStream(baos).use { it.write("tampered-db".toByteArray()) }
                        baos.toByteArray()
                    }
                Files.write(dir.resolve(created.filename), tamperedBytes)
                val mismatch = service.verifyBackup(created.id).shouldBeRight()
                mismatch.checksumMatched shouldBe false
                mismatch.valid shouldBe false

                // Bare .db.gz without sidecar still lists and verifies
                val bareFile = dir.resolve("bare-snapshot.db.gz")
                Files.write(bareFile, tamperedBytes)
                val listedIds = service.getOverview().shouldBeRight().backups.map { it.id }
                listedIds.contains("bare-snapshot") shouldBe true
                val bareVerify = service.verifyBackup("bare-snapshot").shouldBeRight()
                bareVerify.checksumMatched shouldBe null
                bareVerify.valid shouldBe true

                // Symlink inside backupDir is ignored in listing and rejected on download/delete
                val secretFile = outside.resolve("secret.db.gz")
                Files.write(secretFile, tamperedBytes)
                Files.createSymbolicLink(dir.resolve("sneaky-link.db.gz"), secretFile)
                service.getOverview().shouldBeRight().backups.map { it.id }.contains("sneaky-link") shouldBe false
                service.prepareDownload("sneaky-link").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                service.deleteBackup("sneaky-link").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

                // Path traversal & invalid IDs rejected
                for (badId in listOf("../secret", ".tmp-abc", "a/b", "bad id", "")) {
                    service.prepareDownload(badId).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                    service.verifyBackup(badId).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                    service.deleteBackup(badId).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                }

                // Note validation rejects > 200 chars and control chars
                service.createBackup(note = "a".repeat(201)).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                service.createBackup(note = "bad\nnote").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            } finally {
                dir.toFile().deleteRecursively()
                outside.toFile().deleteRecursively()
            }
        }

        test("cleans up temp files when snapshot creation fails and reports unsupported state on PostgreSQL") {
            val dir = Files.createTempDirectory("miru-backup-fail-")
            try {
                val failingPort =
                    FakeSnapshotPort(
                        failCreateError = MiruError.PersistenceError("sqlite_vacuum_into", "simulated failure"),
                    )
                val service =
                    DatabaseBackupService(
                        snapshotPort = failingPort,
                        backupDir = dir,
                        usableSpaceProvider = { 512L * 1024L * 1024L },
                    )
                service.createBackup(BackupTrigger.MANUAL).shouldBeLeft()
                Files.list(dir).use { it.toList() }.shouldBeEmpty()

                val pgService =
                    DatabaseBackupService(
                        snapshotPort = UnsupportedDatabaseBackupSnapshotPort(DatabaseDialect.POSTGRES, "PostgreSQL unsupported"),
                        backupDir = null,
                    )
                val overview = pgService.getOverview().shouldBeRight()
                overview.supported shouldBe false
                overview.dialect shouldBe DatabaseDialect.POSTGRES
                overview.unsupportedReason shouldContain "PostgreSQL"
                pgService.createBackup().shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                pgService.prepareDownload("any-id").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                pgService.verifyBackup("any-id").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                pgService.deleteBackup("any-id").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                yield()
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("AppConfigLoader validates automatic backup schedule and retention bounds") {
            val valid =
                AppConfigLoader
                    .load(
                        env =
                            mapOf(
                                "AUTH_MODE" to "none",
                                "BACKUP_AUTO_ENABLED" to "true",
                                "BACKUP_SCHEDULE_CRON" to "0 */12 * * *",
                                "BACKUP_RETENTION_COUNT" to "14",
                                "BACKUP_RETENTION_DAYS" to "0",
                            ),
                    ).shouldBeRight()
            valid.backup.autoEnabled shouldBe true
            valid.backup.scheduleCron shouldBe "0 */12 * * *"
            valid.backup.retentionCount shouldBe 14
            valid.backup.retentionDays shouldBe 0

            // Unbounded retention rejected when autoEnabled=true
            val unbounded =
                AppConfigLoader
                    .load(
                        env =
                            mapOf(
                                "AUTH_MODE" to "none",
                                "BACKUP_AUTO_ENABLED" to "true",
                                "BACKUP_RETENTION_COUNT" to "0",
                                "BACKUP_RETENTION_DAYS" to "0",
                            ),
                    ).shouldBeLeft()
            unbounded.fieldErrors.containsKey("BACKUP_RETENTION_COUNT") shouldBe true

            // Invalid cron rejected
            val badCron =
                AppConfigLoader
                    .load(
                        env = mapOf("AUTH_MODE" to "none", "BACKUP_SCHEDULE_CRON" to "not-a-cron"),
                    ).shouldBeLeft()
            badCron.fieldErrors.containsKey("BACKUP_SCHEDULE_CRON") shouldBe true
        }

        test("runScheduledBackup prunes only SCHEDULED backups by count and age, protects MANUAL backups, and enforces 1-backup floor") {
            val dir = Files.createTempDirectory("miru-backup-prune-")
            try {
                val dayMs = 86_400_000L
                var nowMs = 1_765_000_000_000L
                var seq = 0
                val port = FakeSnapshotPort()
                val emitted = mutableListOf<WebhookEvent>()
                val metrics = RecordingBackupMetrics()
                val settingsRepo =
                    InMemoryBackupSettingsRepo(
                        BackupSettingsRecord(retentionCount = 2, retentionDays = 10, updatedAtMs = nowMs),
                    )
                val service =
                    DatabaseBackupService(
                        snapshotPort = port,
                        backupDir = dir,
                        backupConfig = BackupConfig(retentionCount = 7, retentionDays = 30),
                        settingsRepository = settingsRepo,
                        webhookEmitter = WebhookEmitter { emitted.add(it) },
                        metricsListener = metrics,
                        clock = { nowMs },
                        usableSpaceProvider = { 512L * 1024L * 1024L },
                        idGenerator = { "id${(++seq).toString().padStart(6, '0')}" },
                    )

                // Create an old MANUAL backup (30 days ago) — must NEVER be pruned
                val manual = service.createBackup(BackupTrigger.MANUAL, note = "keep forever").shouldBeRight()

                // Create 3 scheduled backups spread over days
                nowMs += 1 * dayMs
                service.runScheduledBackup().shouldBeRight() // sched #1 (day 1)
                nowMs += 1 * dayMs
                service.runScheduledBackup().shouldBeRight() // sched #2 (day 2)
                nowMs += 1 * dayMs
                val thirdSummary = service.runScheduledBackup().shouldBeRight() // sched #3 (day 3) -> count cap 2 prunes #1
                thirdSummary shouldContain "pruned 1 old backup"
                metrics.prunedTotal shouldBe 1

                val remainingAfterCount = service.getOverview().shouldBeRight().backups
                remainingAfterCount.any { it.id == manual.id } shouldBe true
                remainingAfterCount.count { it.trigger == BackupTrigger.SCHEDULED } shouldBe 2

                // Jump forward 25 days (> retentionDays=10) -> newest sched #4 is kept (safety floor), #2 and #3 pruned!
                nowMs += 25 * dayMs
                val fourthSummary = service.runScheduledBackup().shouldBeRight()
                fourthSummary shouldContain "pruned 2 old backups"
                metrics.prunedTotal shouldBe 3

                val remainingAfterAge = service.getOverview().shouldBeRight().backups
                remainingAfterAge.any { it.id == manual.id } shouldBe true
                remainingAfterAge.count { it.trigger == BackupTrigger.SCHEDULED } shouldBe 1

                // Failure skips pruning completely
                port.failCreateError = MiruError.PersistenceError("sqlite_vacuum_into", "disk io err")
                nowMs += 20 * dayMs
                service.runScheduledBackup().shouldBeLeft()
                service.getOverview().shouldBeRight().backups shouldHaveSize remainingAfterAge.size

                // Verify latest BackupCompleted webhook included prunedCount = 2
                val lastCompleted = emitted.filterIsInstance<WebhookEvent.BackupCompleted>().last()
                lastCompleted.prunedCount shouldBe 2
                lastCompleted.trigger shouldBe "scheduled"

                // updatePolicy validates bounds and resets to defaults on null
                service
                    .updatePolicy(
                        BackupPolicyUpdate(
                            enabled = true,
                            updateRetentionCount = true,
                            retentionCount = 0,
                            updateRetentionDays = true,
                            retentionDays = 0,
                        ),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()

                val updated =
                    service
                        .updatePolicy(
                            BackupPolicyUpdate(
                                updateRetentionCount = true,
                                retentionCount = null,
                                updateRetentionDays = true,
                                retentionDays = 15,
                            ),
                        ).shouldBeRight()
                updated.retention.shouldNotBeNull().retentionCount shouldBe 7
                updated.retention.shouldNotBeNull().countOverridden shouldBe false
                updated.retention.shouldNotBeNull().retentionDays shouldBe 15
                updated.retention.shouldNotBeNull().daysOverridden shouldBe true
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
