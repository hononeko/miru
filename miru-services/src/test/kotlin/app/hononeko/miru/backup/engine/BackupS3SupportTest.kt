package app.hononeko.miru.backup.engine

import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.config.BackupConfig
import app.hononeko.miru.config.BackupS3Config
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.BackupS3ConfigRecord
import app.hononeko.miru.persistence.model.BackupS3StorageMode
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import app.hononeko.miru.backup.BackupLocation
import app.hononeko.miru.backup.BackupRecord
import app.hononeko.miru.backup.BackupS3ConfigUpdate
import app.hononeko.miru.backup.BackupS3TestRequest
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.backup.S3BackupObject
import app.hononeko.miru.backup.S3TargetSettings

private const val TEST_ENCRYPTION_KEY = "test-miru-encryption-key-0123456789abcdef"
private const val WRONG_ENCRYPTION_KEY = "wrong-miru-encryption-key-0123456789abcdef"
private const val MILLIS_PER_DAY = 86_400_000L

class BackupS3SupportTest :
    FunSpec({
        context("resolveEnvManagedTarget") {
            test("returns null when disabled or any required field is missing or blank") {
                BackupS3Support.resolveEnvManagedTarget(BackupS3Config(enabled = false)).shouldBeNull()
                BackupS3Support
                    .resolveEnvManagedTarget(
                        BackupS3Config(
                            enabled = true,
                            endpoint = "   ",
                            bucket = "backups",
                            accessKeyId = "AKIA12345678",
                            secretAccessKey = "secret-key",
                        ),
                    ).shouldBeNull()
                BackupS3Support
                    .resolveEnvManagedTarget(
                        BackupS3Config(
                            enabled = true,
                            endpoint = "https://s3.example.com",
                            bucket = "",
                            accessKeyId = "AKIA12345678",
                            secretAccessKey = "secret-key",
                        ),
                    ).shouldBeNull()
                BackupS3Support
                    .resolveEnvManagedTarget(
                        BackupS3Config(
                            enabled = true,
                            endpoint = "https://s3.example.com",
                            bucket = "backups",
                            accessKeyId = null,
                            secretAccessKey = "secret-key",
                        ),
                    ).shouldBeNull()
                BackupS3Support
                    .resolveEnvManagedTarget(
                        BackupS3Config(
                            enabled = true,
                            endpoint = "https://s3.example.com",
                            bucket = "backups",
                            accessKeyId = "AKIA12345678",
                            secretAccessKey = "  ",
                        ),
                    ).shouldBeNull()
            }

            test("returns trimmed env-managed target when all required settings are configured") {
                val target =
                    BackupS3Support
                        .resolveEnvManagedTarget(
                            BackupS3Config(
                                enabled = true,
                                endpoint = " https://s3.example.com ",
                                region = "eu-central-1",
                                bucket = " miru-backups ",
                                prefix = "prod/",
                                accessKeyId = " AKIA12345678 ",
                                secretAccessKey = " super-secret ",
                                forcePathStyle = true,
                                storageMode = BackupS3StorageMode.UPLOAD_ONLY,
                                clientEncryption = true,
                                retentionCount = 14,
                                retentionDays = 30,
                            ),
                        ).shouldNotBeNull()

                target.enabled shouldBe true
                target.envManaged shouldBe true
                target.endpoint shouldBe "https://s3.example.com"
                target.region shouldBe "eu-central-1"
                target.bucket shouldBe "miru-backups"
                target.prefix shouldBe "prod/"
                target.accessKeyId shouldBe "AKIA12345678"
                target.secretAccessKey shouldBe "super-secret"
                target.forcePathStyle shouldBe true
                target.storageMode shouldBe BackupS3StorageMode.UPLOAD_ONLY
                target.clientEncryption shouldBe true
                target.retentionCount shouldBe 14
                target.retentionDays shouldBe 30
            }
        }

        context("decryptStoredTarget and views") {
            val encAccess =
                CredentialCrypto
                    .encrypt("AKIAIOSFODNN7EXAMPLE", TEST_ENCRYPTION_KEY, purpose = CredentialPurpose.BACKUP_S3_ACCESS_KEY_ID)
                    .shouldBeRight()
            val encSecret =
                CredentialCrypto
                    .encrypt(
                        "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
                        TEST_ENCRYPTION_KEY,
                        purpose = CredentialPurpose.BACKUP_S3_SECRET_ACCESS_KEY,
                    ).shouldBeRight()
            val storedRecord =
                BackupS3ConfigRecord(
                    enabled = true,
                    endpoint = "https://s3.example.com",
                    region = "us-east-1",
                    bucket = "miru-bucket",
                    prefix = "miru/",
                    forcePathStyle = true,
                    storageMode = BackupS3StorageMode.MIRROR,
                    clientEncryption = true,
                    encryptedAccessKeyId = encAccess,
                    encryptedSecretAccessKey = encSecret,
                    retentionCount = 7,
                    retentionDays = 14,
                    updatedAtMs = 1_700_000_000_000L,
                )

            test("decryptStoredTarget decrypts valid credentials and fails cleanly on bad key or ciphertext") {
                val target = BackupS3Support.decryptStoredTarget(storedRecord, TEST_ENCRYPTION_KEY).shouldBeRight()
                target.envManaged shouldBe false
                target.accessKeyId shouldBe "AKIAIOSFODNN7EXAMPLE"
                target.secretAccessKey shouldBe "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"

                BackupS3Support.decryptStoredTarget(storedRecord, WRONG_ENCRYPTION_KEY).shouldBeLeft()
                BackupS3Support
                    .decryptStoredTarget(storedRecord.copy(encryptedSecretAccessKey = "corrupt"), TEST_ENCRYPTION_KEY)
                    .shouldBeLeft()
            }

            test("buildEnvManagedView reflects credential presence and masked preview") {
                val configuredView =
                    BackupS3Support.buildEnvManagedView(
                        BackupS3Config(
                            enabled = true,
                            endpoint = "https://s3.example.com",
                            bucket = "miru-bucket",
                            accessKeyId = "AKIAIOSFODNN7EXAMPLE",
                            secretAccessKey = "secret",
                        ),
                        archiveEncryptionKeyConfigured = true,
                    )
                configuredView.configured shouldBe true
                configuredView.envManaged shouldBe true
                configuredView.hasCredentials shouldBe true
                configuredView.accessKeyIdPreview.shouldNotBeNull()
                configuredView.encryptionKeyConfigured shouldBe true

                val partialView =
                    BackupS3Support.buildEnvManagedView(
                        BackupS3Config(enabled = false, accessKeyId = "AKIA12345678", secretAccessKey = ""),
                        archiveEncryptionKeyConfigured = false,
                    )
                partialView.hasCredentials shouldBe false
                partialView.encryptionKeyConfigured shouldBe false
            }

            test("buildStoredView handles null record, valid decryption, and undecryptable keys") {
                val empty = BackupS3Support.buildStoredView(null, TEST_ENCRYPTION_KEY, archiveEncryptionKeyConfigured = true)
                empty.configured shouldBe false
                empty.enabled shouldBe false
                empty.encryptionKeyConfigured shouldBe true

                val valid = BackupS3Support.buildStoredView(storedRecord, TEST_ENCRYPTION_KEY, archiveEncryptionKeyConfigured = true)
                valid.configured shouldBe true
                valid.hasCredentials shouldBe true
                valid.accessKeyIdPreview.shouldNotBeNull()
                valid.updatedAtMs shouldBe 1_700_000_000_000L

                val badKey = BackupS3Support.buildStoredView(storedRecord, WRONG_ENCRYPTION_KEY, archiveEncryptionKeyConfigured = false)
                badKey.accessKeyIdPreview.shouldBeNull()
                badKey.hasCredentials shouldBe true

                val missingCreds =
                    BackupS3Support.buildStoredView(
                        storedRecord.copy(encryptedAccessKeyId = "", encryptedSecretAccessKey = ""),
                        TEST_ENCRYPTION_KEY,
                        archiveEncryptionKeyConfigured = false,
                    )
                missingCreds.hasCredentials shouldBe false
            }
        }

        context("validateAndEncryptRecord") {
            test("collects all field validation errors when fields are invalid") {
                val err =
                    BackupS3Support
                        .validateAndEncryptRecord(
                            update =
                                BackupS3ConfigUpdate(
                                    enabled = true,
                                    endpoint = "ftp://invalid",
                                    region = "bad region!",
                                    bucket = "INVALID_BUCKET",
                                    prefix = "../escape",
                                    forcePathStyle = false,
                                    storageMode = BackupS3StorageMode.MIRROR,
                                    clientEncryption = true,
                                    accessKeyId = "  ",
                                    secretAccessKey = null,
                                    retentionCount = BackupConfig.MAX_RETENTION_COUNT + 1,
                                    retentionDays = BackupConfig.MAX_RETENTION_DAYS + 1,
                                ),
                            existing = null,
                            dbEncryptionKey = TEST_ENCRYPTION_KEY,
                            archiveEncryptionKeyConfigured = false,
                            nowMs = 1000L,
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()

                err.fieldErrors shouldContainKey "endpoint"
                err.fieldErrors shouldContainKey "region"
                err.fieldErrors shouldContainKey "bucket"
                err.fieldErrors shouldContainKey "prefix"
                err.fieldErrors shouldContainKey "retentionCount"
                err.fieldErrors shouldContainKey "retentionDays"
                err.fieldErrors shouldContainKey "clientEncryption"
                err.fieldErrors shouldContainKey "accessKeyId"
                err.fieldErrors shouldContainKey "secretAccessKey"
            }

            test("rejects missing encryption key and IP-literal endpoint without forcePathStyle") {
                BackupS3Support
                    .validateAndEncryptRecord(
                        update =
                            BackupS3ConfigUpdate(
                                enabled = true,
                                endpoint = "https://s3.example.com",
                                region = "us-east-1",
                                bucket = "miru-backups",
                                prefix = "miru/",
                                forcePathStyle = true,
                                storageMode = BackupS3StorageMode.MIRROR,
                                clientEncryption = false,
                                accessKeyId = "AKIA12345678",
                                secretAccessKey = "secret-value",
                            ),
                        existing = null,
                        dbEncryptionKey = "too-short",
                        archiveEncryptionKeyConfigured = false,
                        nowMs = 1000L,
                    ).shouldBeLeft()

                val ipErr =
                    BackupS3Support
                        .validateAndEncryptRecord(
                            update =
                                BackupS3ConfigUpdate(
                                    enabled = true,
                                    endpoint = "http://192.168.1.50:9000",
                                    region = "us-east-1",
                                    bucket = "miru-backups",
                                    prefix = "miru/",
                                    forcePathStyle = false,
                                    storageMode = BackupS3StorageMode.MIRROR,
                                    clientEncryption = false,
                                    accessKeyId = "AKIA12345678",
                                    secretAccessKey = "secret-value",
                                    retentionCount = -1,
                                    retentionDays = -1,
                                ),
                            existing = null,
                            dbEncryptionKey = TEST_ENCRYPTION_KEY,
                            archiveEncryptionKeyConfigured = false,
                            nowMs = 1000L,
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()

                ipErr.fieldErrors shouldContainKey "forcePathStyle"
                ipErr.fieldErrors shouldContainKey "retentionCount"
                ipErr.fieldErrors shouldContainKey "retentionDays"
            }

            test("encrypts fresh credentials and preserves existing encrypted credentials when omitted") {
                val created =
                    BackupS3Support
                        .validateAndEncryptRecord(
                            update =
                                BackupS3ConfigUpdate(
                                    enabled = true,
                                    endpoint = "https://s3.example.com",
                                    region = "us-east-1",
                                    bucket = "miru-backups",
                                    prefix = "backups",
                                    forcePathStyle = true,
                                    storageMode = BackupS3StorageMode.UPLOAD_ONLY,
                                    clientEncryption = true,
                                    accessKeyId = "AKIA_INITIAL",
                                    secretAccessKey = "SECRET_INITIAL",
                                    retentionCount = 5,
                                    retentionDays = 30,
                                ),
                            existing = null,
                            dbEncryptionKey = TEST_ENCRYPTION_KEY,
                            archiveEncryptionKeyConfigured = true,
                            nowMs = 2000L,
                        ).shouldBeRight()

                val updated =
                    BackupS3Support
                        .validateAndEncryptRecord(
                            update =
                                BackupS3ConfigUpdate(
                                    enabled = false,
                                    endpoint = "https://s3.example.com",
                                    region = "eu-west-1",
                                    bucket = "miru-backups",
                                    prefix = "backups",
                                    forcePathStyle = true,
                                    storageMode = BackupS3StorageMode.MIRROR,
                                    clientEncryption = false,
                                    accessKeyId = null,
                                    secretAccessKey = "  ",
                                    retentionCount = null,
                                    retentionDays = null,
                                ),
                            existing = created,
                            dbEncryptionKey = TEST_ENCRYPTION_KEY,
                            archiveEncryptionKeyConfigured = false,
                            nowMs = 3000L,
                        ).shouldBeRight()

                updated.encryptedAccessKeyId shouldBe created.encryptedAccessKeyId
                updated.encryptedSecretAccessKey shouldBe created.encryptedSecretAccessKey
                updated.region shouldBe "eu-west-1"
                updated.updatedAtMs shouldBe 3000L
            }
        }

        context("buildTestTarget") {
            val fallback =
                S3TargetSettings(
                    enabled = true,
                    envManaged = true,
                    endpoint = "https://s3.example.com",
                    region = "us-east-1",
                    bucket = "miru-backups",
                    prefix = "miru/",
                    accessKeyId = "AKIA_FALLBACK",
                    secretAccessKey = "SECRET_FALLBACK",
                    forcePathStyle = true,
                )

            test("returns fallback or ValidationError when draft has no fields") {
                BackupS3Support.buildTestTarget(null, null).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                BackupS3Support
                    .buildTestTarget(BackupS3TestRequest(), null)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                BackupS3Support.buildTestTarget(null, fallback).shouldBeRight() shouldBe fallback
                BackupS3Support.buildTestTarget(BackupS3TestRequest(), fallback).shouldBeRight() shouldBe fallback
            }

            test("merges partial draft over fallback and validates all draft fields") {
                val merged =
                    BackupS3Support
                        .buildTestTarget(
                            draft = BackupS3TestRequest(region = "ap-northeast-1", bucket = "other-bucket"),
                            fallback = fallback,
                        ).shouldBeRight()
                merged.endpoint shouldBe fallback.endpoint
                merged.region shouldBe "ap-northeast-1"
                merged.bucket shouldBe "other-bucket"
                merged.accessKeyId shouldBe fallback.accessKeyId
                merged.secretAccessKey shouldBe fallback.secretAccessKey
                merged.forcePathStyle shouldBe true
                merged.envManaged shouldBe true

                val fullDraft =
                    BackupS3Support
                        .buildTestTarget(
                            draft =
                                BackupS3TestRequest(
                                    endpoint = "https://r2.example.com",
                                    region = "auto",
                                    bucket = "r2-backups",
                                    prefix = "nightly",
                                    accessKeyId = "AKIA_DRAFT",
                                    secretAccessKey = "SECRET_DRAFT",
                                    forcePathStyle = false,
                                ),
                            fallback = null,
                        ).shouldBeRight()
                fullDraft.envManaged shouldBe false
                fullDraft.endpoint shouldBe "https://r2.example.com"
                fullDraft.prefix shouldBe "nightly/"

                val invalid =
                    BackupS3Support
                        .buildTestTarget(
                            draft =
                                BackupS3TestRequest(
                                    endpoint = "http://10.0.0.10:9000",
                                    region = "bad region!",
                                    bucket = "BAD",
                                    prefix = "../bad",
                                    accessKeyId = " ",
                                    secretAccessKey = " ",
                                    forcePathStyle = false,
                                ),
                            fallback = null,
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()
                invalid.fieldErrors shouldContainKey "region"
                invalid.fieldErrors shouldContainKey "bucket"
                invalid.fieldErrors shouldContainKey "prefix"
                invalid.fieldErrors shouldContainKey "accessKeyId"
                invalid.fieldErrors shouldContainKey "secretAccessKey"
                invalid.fieldErrors shouldContainKey "forcePathStyle"

                val badEndpoint =
                    BackupS3Support
                        .buildTestTarget(
                            draft = BackupS3TestRequest(endpoint = "ftp://bad"),
                            fallback = null,
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()
                badEndpoint.fieldErrors shouldContainKey "endpoint"
            }
        }

        context("mergeInventories, selectS3PruneCandidates, and key helpers") {
            test("mergeInventories combines local and S3 backups, skips non-archive names, and sorts newest first") {
                val localOnly =
                    BackupRecord(
                        id = "miru-backup-20260101-010000-manual",
                        filename = "miru-backup-20260101-010000-manual.db.gz",
                        trigger = BackupTrigger.MANUAL,
                        createdAtMs = 1_000L,
                        compressedSizeBytes = 100L,
                        verified = true,
                        s3Error = "prior upload failed",
                    )
                val sharedLocal =
                    BackupRecord(
                        id = "miru-backup-20260102-010000-scheduled",
                        filename = "miru-backup-20260102-010000-scheduled.db.gz",
                        trigger = BackupTrigger.SCHEDULED,
                        createdAtMs = 2_000L,
                        compressedSizeBytes = 200L,
                        verified = true,
                        encrypted = false,
                        s3Error = "stale error",
                    )

                val s3Objects =
                    listOf(
                        S3BackupObject(
                            key = "miru/miru-backup-20260102-010000-scheduled.db.gz.enc",
                            filename = "miru-backup-20260102-010000-scheduled.db.gz.enc",
                            sizeBytes = 250L,
                            lastModifiedMs = 2_500L,
                            encrypted = true,
                        ),
                        S3BackupObject(
                            key = "miru/miru-backup-20260103-010000-manual.db.gz",
                            filename = "miru-backup-20260103-010000-manual.db.gz",
                            sizeBytes = 300L,
                            lastModifiedMs = 3_000L,
                            encrypted = false,
                        ),
                        S3BackupObject(
                            key = "miru/notes.txt",
                            filename = "notes.txt",
                            sizeBytes = 10L,
                            lastModifiedMs = 4_000L,
                            encrypted = false,
                        ),
                    )

                val merged = BackupS3Support.mergeInventories(listOf(localOnly, sharedLocal), s3Objects)
                merged.map { it.id } shouldContainExactly
                    listOf(
                        "miru-backup-20260103-010000-manual",
                        "miru-backup-20260102-010000-scheduled",
                        "miru-backup-20260101-010000-manual",
                    )

                val remoteOnly = merged[0]
                remoteOnly.location shouldBe BackupLocation.S3
                remoteOnly.trigger shouldBe BackupTrigger.MANUAL

                val both = merged[1]
                both.location shouldBe BackupLocation.BOTH
                both.encrypted shouldBe true
                both.s3Error.shouldBeNull()
                both.s3Key shouldBe "miru/miru-backup-20260102-010000-scheduled.db.gz.enc"

                merged[2].location shouldBe BackupLocation.LOCAL
            }

            test("selectS3PruneCandidates respects safety floor, manual protection, count, and age") {
                val now = 100L * MILLIS_PER_DAY
                val s1 =
                    S3BackupObject(
                        "p/miru-backup-20260103T030000Z-scheduled-11111111.db.gz",
                        "miru-backup-20260103T030000Z-scheduled-11111111.db.gz",
                        10L,
                        now - 1L * MILLIS_PER_DAY,
                        encrypted = false,
                    )
                val s2 =
                    S3BackupObject(
                        "p/miru-backup-20260102T030000Z-scheduled-22222222.db.gz",
                        "miru-backup-20260102T030000Z-scheduled-22222222.db.gz",
                        10L,
                        now - 5L * MILLIS_PER_DAY,
                        encrypted = false,
                    )
                val s3 =
                    S3BackupObject(
                        "p/miru-backup-20260101T030000Z-scheduled-33333333.db.gz",
                        "miru-backup-20260101T030000Z-scheduled-33333333.db.gz",
                        10L,
                        now - 20L * MILLIS_PER_DAY,
                        encrypted = false,
                    )
                val manual =
                    S3BackupObject(
                        "p/miru-backup-20260101T010000Z-manual-44444444.db.gz",
                        "miru-backup-20260101T010000Z-manual-44444444.db.gz",
                        10L,
                        now - 50L * MILLIS_PER_DAY,
                        encrypted = false,
                    )

                BackupS3Support.selectS3PruneCandidates(listOf(s1, s2, s3, manual), now, 0, 0).shouldBeEmpty()
                BackupS3Support.selectS3PruneCandidates(listOf(s1, manual), now, 1, 1).shouldBeEmpty()

                val byCount =
                    BackupS3Support.selectS3PruneCandidates(
                        listOf(s1, s2, s3, manual),
                        now,
                        retentionCount = 2,
                        retentionDays = 0,
                    )
                byCount shouldContainExactly listOf(s3)

                val byAge = BackupS3Support.selectS3PruneCandidates(listOf(s1, s2, s3, manual), now, retentionCount = 0, retentionDays = 3)
                byAge shouldContainExactly listOf(s2, s3)

                // Even if newest scheduled backup is older than retentionDays, index 0 is never pruned.
                val allOld = listOf(s3)
                BackupS3Support.selectS3PruneCandidates(allOld, now, retentionCount = 1, retentionDays = 1).shouldBeEmpty()
            }

            test("backupIdFromS3Filename and key helpers format encrypted and plain keys") {
                BackupS3Support.backupIdFromS3Filename("abc.db.gz.enc") shouldBe "abc"
                BackupS3Support.backupIdFromS3Filename("abc.db.gz") shouldBe "abc"
                BackupS3Support.backupIdFromS3Filename(".db.gz.enc").shouldBeNull()
                BackupS3Support.backupIdFromS3Filename(".db.gz").shouldBeNull()
                BackupS3Support.backupIdFromS3Filename("abc.meta.json").shouldBeNull()

                BackupS3Support.archiveKeyForBackup("miru/", "b1", encrypted = true) shouldBe "miru/b1.db.gz.enc"
                BackupS3Support.archiveKeyForBackup("miru/", "b1", encrypted = false) shouldBe "miru/b1.db.gz"
                BackupS3Support.sidecarKeyForBackup("miru/", "b1") shouldBe "miru/b1.meta.json"
            }
        }
    })
