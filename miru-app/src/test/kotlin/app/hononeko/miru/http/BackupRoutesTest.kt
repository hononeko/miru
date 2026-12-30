package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.backup.S3BackupClient
import app.hononeko.miru.backup.S3BackupObject
import app.hononeko.miru.backup.S3ConnectionTestResult
import app.hononeko.miru.backup.S3DownloadStream
import app.hononeko.miru.backup.S3TargetSettings
import app.hononeko.miru.backup.UnsupportedDatabaseBackupSnapshotPort
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.BackupConfig
import app.hononeko.miru.config.BackupS3Config
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.createDatabaseBackupService
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.port.DatabaseDialect
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedScheduledJobRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.scheduler.builtin.BuiltInScheduledJobs
import app.hononeko.miru.scheduler.engine.ScheduledJobService
import app.hononeko.miru.scheduler.builtin.createBuiltInScheduledJobDefinitions
import app.hononeko.miru.service.DatabaseBackupService
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.OperationsRouteDeps

private class BackupRoutesHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val scope: CoroutineScope,
    val authService: AuthService,
    val backupService: DatabaseBackupService,
    val scheduledJobService: ScheduledJobService,
    val appConfig: AppConfig,
    val leadershipFlow: MutableStateFlow<Boolean>,
) : AutoCloseable {
    val leadershipState: LeadershipState =
        object : LeadershipState {
            override val isLeader: Boolean
                get() = leadershipFlow.value
            override val state: StateFlow<Boolean> = leadershipFlow.asStateFlow()
        }

    override fun close() {
        scope.cancel()
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private class InMemoryRoutesS3Client : S3BackupClient {
    val objects = linkedMapOf<String, ByteArray>()

    override suspend fun testConnection(target: S3TargetSettings): Either<MiruError, S3ConnectionTestResult> =
        Either.Right(S3ConnectionTestResult(ok = true, latencyMs = 9L, message = "Connected to ${target.bucket}"))

    override suspend fun uploadFile(
        target: S3TargetSettings,
        key: String,
        filePath: Path,
        contentType: String,
        sha256Hex: String,
    ): Either<MiruError, Unit> {
        objects[key] = Files.readAllBytes(filePath)
        return Either.Right(Unit)
    }

    override suspend fun uploadBytes(
        target: S3TargetSettings,
        key: String,
        bytes: ByteArray,
        contentType: String,
    ): Either<MiruError, Unit> {
        objects[key] = bytes.copyOf()
        return Either.Right(Unit)
    }

    override suspend fun downloadBytes(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, ByteArray?> = Either.Right(objects[key]?.copyOf())

    override suspend fun listBackups(target: S3TargetSettings): Either<MiruError, List<S3BackupObject>> =
        Either.Right(
            objects.entries.mapNotNull { (key, bytes) ->
                if (!key.startsWith(target.prefix)) return@mapNotNull null
                val rel = key.removePrefix(target.prefix)
                if (!rel.startsWith("miru-backup-") || (!rel.endsWith(".db.gz") && !rel.endsWith(".db.gz.enc"))) {
                    return@mapNotNull null
                }
                S3BackupObject(
                    key = key,
                    filename = rel,
                    sizeBytes = bytes.size.toLong(),
                    lastModifiedMs = System.currentTimeMillis(),
                    encrypted = rel.endsWith(".db.gz.enc"),
                )
            },
        )

    override suspend fun headBackup(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, S3BackupObject?> {
        val bytes = objects[key] ?: return Either.Right(null)
        val rel = if (target.prefix.isNotEmpty()) key.removePrefix(target.prefix) else key.substringAfterLast('/')
        return Either.Right(
            S3BackupObject(
                key = key,
                filename = rel,
                sizeBytes = bytes.size.toLong(),
                lastModifiedMs = System.currentTimeMillis(),
                encrypted = rel.endsWith(".db.gz.enc"),
            ),
        )
    }

    override suspend fun openDownloadStream(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, S3DownloadStream> {
        val bytes = objects[key] ?: return Either.Left(MiruError.NotFound("S3Backup", key))
        return Either.Right(
            S3DownloadStream(
                sizeBytes = bytes.size.toLong(),
                contentType = if (key.endsWith(".enc")) "application/octet-stream" else "application/gzip",
                etag = "etag",
                stream = ByteArrayInputStream(bytes),
            ),
        )
    }

    override suspend fun deleteBackup(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, Unit> {
        objects.remove(key)
        return Either.Right(Unit)
    }
}

private fun createBackupRoutesHarness(
    supported: Boolean = true,
    isLeader: Boolean = true,
    s3Client: S3BackupClient? = null,
    backupConfig: BackupConfig = BackupConfig(),
): BackupRoutesHarness {
    val buildTmp = Path.of("build/tmp").toAbsolutePath().normalize()
    Files.createDirectories(buildTmp)
    val dir = Files.createTempDirectory(buildTmp, "miru-backup-routes-test-")
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val authConfig =
        AuthConfig(
            mode = AuthMode.LOCAL,
            sessionSecret = "0123456789abcdef0123456789abcdef",
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth = authConfig,
            security = SecurityConfig(encryptionKey = "0123456789abcdef0123456789abcdef0123456789"),
            backup = backupConfig,
        )
    val authService =
        AuthService(
            accountRepository = ExposedAuthAccountRepository(handle),
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = ExposedUserRepository(handle),
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1_024, iterations = 1, parallelism = 1)),
            authConfig = authConfig,
        )
    val backupService =
        if (supported) {
            createDatabaseBackupService(
                appConfig = appConfig,
                appVersion = "2.1.0-test",
                databaseHandle = handle,
                s3Client = s3Client,
            )
        } else {
            DatabaseBackupService(
                snapshotPort =
                    UnsupportedDatabaseBackupSnapshotPort(
                        dialect = DatabaseDialect.POSTGRES,
                        unsupportedReason = "Built-in backups are only available for file-backed SQLite databases.",
                    ),
                backupDir = null,
                appVersion = "2.1.0-test",
            )
        }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val scheduledJobService =
        ScheduledJobService(
            repository = ExposedScheduledJobRepository(handle),
            definitions =
                createBuiltInScheduledJobDefinitions(
                    sessionCleanupService = null,
                    mediaServerRegistry = null,
                    databaseBackupService = backupService,
                    backupConfig = appConfig.backup,
                ),
            scope = scope,
        )
    return BackupRoutesHarness(
        tempDir = dir,
        dbHandle = handle,
        scope = scope,
        authService = authService,
        backupService = backupService,
        scheduledJobService = scheduledJobService,
        appConfig = appConfig,
        leadershipFlow = MutableStateFlow(isLeader),
    )
}

class BackupRoutesTest :
    FunSpec({
        test("enforces admin RBAC and executes full SQLite backup create, list, streaming download, verify & delete flow") {
            createBackupRoutesHarness().use { harness ->
                val adminToken = harness.authService.setupInitialAdmin("admin", "AdminPass1234!").shouldBeRight().signedToken
                harness.authService
                    .createAccount(username = "viewer", password = "ViewerPass1234!", role = MiruRole.USER)
                    .shouldBeRight()
                val userToken = harness.authService.login("viewer", "ViewerPass1234!").shouldBeRight().signedToken

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            serverOptions = HttpServerOptions(leadershipState = harness.leadershipState),
                            auth = AuthRouteDeps(authService = harness.authService),
                            operations =
                                OperationsRouteDeps(
                                scheduledJobService = harness.scheduledJobService,
                                databaseBackupService = harness.backupService,
                                ),
                        )
                    }

                    // Unauthenticated -> 401
                    client.get("/api/v1/admin/backups").status shouldBe HttpStatusCode.Unauthorized
                    // Non-admin USER -> 403
                    client
                        .get("/api/v1/admin/backups") {
                            cookie(SESSION_COOKIE_NAME, userToken)
                        }.status shouldBe HttpStatusCode.Forbidden

                    // Initial overview -> supported = true, 0 backups
                    val initialResp =
                        client.get("/api/v1/admin/backups") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }
                    initialResp.status shouldBe HttpStatusCode.OK
                    val initial = MiruJson.decodeFromString<BackupOverviewResponse>(initialResp.bodyAsText())
                    initial.supported shouldBe true
                    initial.dialect shouldBe "sqlite"
                    initial.backups.shouldBeEmpty()

                    // POST create backup with note -> 201 Created
                    val createResp =
                        client.post("/api/v1/admin/backups") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"note":"Before update"}""")
                        }
                    createResp.status shouldBe HttpStatusCode.Created
                    val created = MiruJson.decodeFromString<BackupRecordDto>(createResp.bodyAsText())
                    created.trigger shouldBe "manual"
                    created.verified shouldBe true
                    created.note shouldBe "Before update"
                    created.sha256.shouldNotBeNull()

                    // POST create backup with empty body also works
                    val emptyBodyResp =
                        client.post("/api/v1/admin/backups") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }
                    emptyBodyResp.status shouldBe HttpStatusCode.Created
                    val second = MiruJson.decodeFromString<BackupRecordDto>(emptyBodyResp.bodyAsText())

                    // GET download streams raw .db.gz without double-compression even with Accept-Encoding: gzip
                    val downloadResp =
                        client.get("/api/v1/admin/backups/${created.id}/download") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                            header(HttpHeaders.AcceptEncoding, "gzip")
                        }
                    downloadResp.status shouldBe HttpStatusCode.OK
                    downloadResp.headers[HttpHeaders.ContentEncoding].shouldBeNull()
                    downloadResp.headers[HttpHeaders.ContentType] shouldContain "application/gzip"
                    downloadResp.headers[HttpHeaders.ContentDisposition] shouldContain created.filename
                    downloadResp.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    downloadResp.headers["X-Content-Type-Options"] shouldBe "nosniff"
                    downloadResp.headers[HttpHeaders.ETag] shouldBe "\"${created.sha256}\""
                    downloadResp.headers["X-Miru-Backup-Sha256"] shouldBe created.sha256

                    val bytes = downloadResp.bodyAsBytes()
                    val digestHex =
                        MessageDigest
                            .getInstance("SHA-256")
                            .digest(bytes)
                            .joinToString("") { "%02x".format(it) }
                    digestHex shouldBe created.sha256
                    val header =
                        GZIPInputStream(ByteArrayInputStream(bytes)).use { gz ->
                            val buf = ByteArray(16)
                            gz.read(buf)
                            String(buf)
                        }
                    header shouldContain "SQLite format 3"

                    // POST verify -> 200 OK
                    val verifyResp =
                        client.post("/api/v1/admin/backups/${created.id}/verify") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }
                    verifyResp.status shouldBe HttpStatusCode.OK
                    val verification = MiruJson.decodeFromString<BackupVerificationResponse>(verifyResp.bodyAsText())
                    verification.valid shouldBe true
                    verification.checksumMatched shouldBe true
                    verification.quickCheckOk shouldBe true

                    // Invalid backup ID -> 400 Problem Details
                    val badIdResp =
                        client.get("/api/v1/admin/backups/.tmp-sneaky/download") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }
                    badIdResp.status shouldBe HttpStatusCode.BadRequest
                    badIdResp.headers[HttpHeaders.ContentType] shouldContain "application/problem+json"

                    // DELETE -> 204 No Content
                    val deleteResp =
                        client.delete("/api/v1/admin/backups/${created.id}") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }
                    deleteResp.status shouldBe HttpStatusCode.NoContent

                    // Overview now shows only the second backup
                    val afterDelete =
                        MiruJson.decodeFromString<BackupOverviewResponse>(
                            client
                                .get("/api/v1/admin/backups") {
                                    cookie(SESSION_COOKIE_NAME, adminToken)
                                }.bodyAsText(),
                        )
                    afterDelete.backups shouldHaveSize 1
                    afterDelete.backups.single().id shouldBe second.id

                    // Built-in database_backup job is registered and reflected in overview + PATCH /policy
                    afterDelete.schedule.shouldNotBeNull().cronExpression shouldBe "0 3 * * *"
                    afterDelete.retention.shouldNotBeNull().retentionCount shouldBe 7

                    val patchResp =
                        client.patch("/api/v1/admin/backups/policy") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                """{"enabled":true,"cronExpression":"0 */12 * * *","runOnStartup":true,""" +
                                    """"retentionCount":14,"retentionDays":60}""",
                            )
                        }
                    patchResp.status shouldBe HttpStatusCode.OK
                    val patched = MiruJson.decodeFromString<BackupOverviewResponse>(patchResp.bodyAsText())
                    patched.schedule.shouldNotBeNull().cronExpression shouldBe "0 */12 * * *"
                    patched.schedule.shouldNotBeNull().runOnStartup shouldBe true
                    patched.retention.shouldNotBeNull().retentionCount shouldBe 14
                    patched.retention.shouldNotBeNull().countOverridden shouldBe true
                    patched.retention.shouldNotBeNull().retentionDays shouldBe 60

                    // Reset retentionCount back to default via explicit null
                    val resetResp =
                        client.patch("/api/v1/admin/backups/policy") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"retentionCount":null}""")
                        }
                    resetResp.status shouldBe HttpStatusCode.OK
                    val resetOverview = MiruJson.decodeFromString<BackupOverviewResponse>(resetResp.bodyAsText())
                    resetOverview.retention.shouldNotBeNull().retentionCount shouldBe 7
                    resetOverview.retention.shouldNotBeNull().countOverridden shouldBe false
                    resetOverview.retention.shouldNotBeNull().retentionDays shouldBe 60

                    // database_backup job is also visible in GET /api/v1/admin/jobs
                    val jobsResp =
                        client.get("/api/v1/admin/jobs") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }
                    jobsResp.status shouldBe HttpStatusCode.OK
                    jobsResp.bodyAsText() shouldContain BuiltInScheduledJobs.DATABASE_BACKUP
                }
            }
        }

        test("enforces leaderOnly on mutations and returns clean unsupported status on PostgreSQL") {
            createBackupRoutesHarness(supported = false, isLeader = false).use { harness ->
                val adminToken = harness.authService.setupInitialAdmin("admin", "AdminPass1234!").shouldBeRight().signedToken
                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            serverOptions = HttpServerOptions(leadershipState = harness.leadershipState),
                            auth = AuthRouteDeps(authService = harness.authService),
                            operations =
                                OperationsRouteDeps(
                                scheduledJobService = harness.scheduledJobService,
                                databaseBackupService = harness.backupService,
                                ),
                        )
                    }

                    // Overview works even on follower & PostgreSQL
                    val overviewResp =
                        client.get("/api/v1/admin/backups") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }
                    overviewResp.status shouldBe HttpStatusCode.OK
                    val overview = MiruJson.decodeFromString<BackupOverviewResponse>(overviewResp.bodyAsText())
                    overview.supported shouldBe false
                    overview.dialect shouldBe "postgres"
                    overview.unsupportedReason.shouldNotBeNull() shouldContain "SQLite"
                    overview.schedule.shouldBeNull()

                    // database_backup job must NOT be registered on PostgreSQL
                    val jobsOnPg =
                        client.get("/api/v1/admin/jobs") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }
                    jobsOnPg.status shouldBe HttpStatusCode.OK
                    jobsOnPg.bodyAsText().contains(BuiltInScheduledJobs.DATABASE_BACKUP) shouldBe false

                    // Follower rejects mutations with 503 + Retry-After
                    val followerCreate =
                        client.post("/api/v1/admin/backups") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }
                    followerCreate.status shouldBe HttpStatusCode.ServiceUnavailable
                    followerCreate.headers[HttpHeaders.RetryAfter].shouldNotBeNull()

                    // Become leader -> PostgreSQL rejects create/download/verify/delete with 409 Conflict
                    harness.leadershipFlow.value = true
                    client
                        .post("/api/v1/admin/backups") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }.status shouldBe HttpStatusCode.Conflict
                    client
                        .get("/api/v1/admin/backups/some-id/download") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }.status shouldBe HttpStatusCode.Conflict
                    client
                        .post("/api/v1/admin/backups/some-id/verify") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }.status shouldBe HttpStatusCode.Conflict
                    client
                        .delete("/api/v1/admin/backups/some-id") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }.status shouldBe HttpStatusCode.Conflict
                }
            }
        }

        test("manages S3 target CRUD, connection test rate limit, on-demand upload-s3, S3 streaming download, and scoped delete") {
            val fakeS3 = InMemoryRoutesS3Client()
            createBackupRoutesHarness(supported = true, isLeader = true, s3Client = fakeS3).use { harness ->
                val adminToken = harness.authService.setupInitialAdmin("admin", "AdminPass1234!").shouldBeRight().signedToken
                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            serverOptions = HttpServerOptions(leadershipState = harness.leadershipState),
                            auth = AuthRouteDeps(authService = harness.authService),
                            operations =
                                OperationsRouteDeps(
                                scheduledJobService = harness.scheduledJobService,
                                databaseBackupService = harness.backupService,
                                ),
                        )
                    }

                    // Initial GET /s3 -> not configured
                    val initialS3 =
                        MiruJson.decodeFromString<BackupS3ConfigResponse>(
                            client
                                .get("/api/v1/admin/backups/s3") {
                                    cookie(SESSION_COOKIE_NAME, adminToken)
                                }.bodyAsText(),
                        )
                    initialS3.configured shouldBe false
                    initialS3.encryptionKeyConfigured shouldBe true

                    // Create a local backup before S3 is configured
                    val localCreated =
                        MiruJson.decodeFromString<BackupRecordDto>(
                            client
                                .post("/api/v1/admin/backups") {
                                    cookie(SESSION_COOKIE_NAME, adminToken)
                                }.bodyAsText(),
                        )
                    localCreated.location shouldBe "local"

                    // PUT /s3 -> configure MIRROR + clientEncryption
                    val putResp =
                        client.put("/api/v1/admin/backups/s3") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                """{"enabled":true,"endpoint":"https://s3.us-east-1.amazonaws.com","region":"us-east-1",""" +
                                    """"bucket":"miru-backups","prefix":"miru/backups/","accessKeyId":"AKIA12345678",""" +
                                    """"secretAccessKey":"top-secret-key","storageMode":"mirror","clientEncryption":true}""",
                            )
                        }
                    putResp.status shouldBe HttpStatusCode.OK
                    val putBody = putResp.bodyAsText()
                    putBody.contains("top-secret-key") shouldBe false
                    val savedS3 = MiruJson.decodeFromString<BackupS3ConfigResponse>(putBody)
                    savedS3.configured shouldBe true
                    savedS3.enabled shouldBe true
                    savedS3.accessKeyIdPreview shouldBe "AKIA…78"

                    // POST /s3/test -> 200 OK
                    val testResp =
                        client.post("/api/v1/admin/backups/s3/test") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }
                    testResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<BackupS3TestResponse>(testResp.bodyAsText()).ok shouldBe true

                    // POST /{id}/upload-s3 -> pushes existing local backup to S3
                    val uploadResp =
                        client.post("/api/v1/admin/backups/${localCreated.id}/upload-s3") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }
                    uploadResp.status shouldBe HttpStatusCode.OK
                    val uploaded = MiruJson.decodeFromString<BackupRecordDto>(uploadResp.bodyAsText())
                    uploaded.location shouldBe "both"
                    uploaded.encrypted shouldBe true

                    // Delete local copy only -> S3 copy remains downloadable via ?location=s3
                    client
                        .delete("/api/v1/admin/backups/${localCreated.id}?location=local") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }.status shouldBe HttpStatusCode.NoContent

                    val s3Download =
                        client.get("/api/v1/admin/backups/${localCreated.id}/download?location=s3") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }
                    s3Download.status shouldBe HttpStatusCode.OK
                    s3Download.headers[HttpHeaders.ContentType] shouldContain "application/octet-stream"
                    s3Download.headers[HttpHeaders.ContentDisposition] shouldContain ".db.gz.enc"
                    s3Download.bodyAsBytes().isNotEmpty() shouldBe true

                    // Delete S3 copy -> 204 No Content
                    client
                        .delete("/api/v1/admin/backups/${localCreated.id}?location=s3") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }.status shouldBe HttpStatusCode.NoContent

                    // Rate limit on POST /s3/test kicks in after 10 calls -> 429 Too Many Requests
                    var hitRateLimit = false
                    repeat(12) {
                        val r =
                            client.post("/api/v1/admin/backups/s3/test") {
                                cookie(SESSION_COOKIE_NAME, adminToken)
                            }
                        if (r.status == HttpStatusCode.TooManyRequests) {
                            hitRateLimit = true
                        }
                    }
                    hitRateLimit shouldBe true

                    // DELETE /s3 -> 204 No Content
                    client
                        .delete("/api/v1/admin/backups/s3") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }.status shouldBe HttpStatusCode.NoContent

                    // Malformed JSON payloads & invalid enum wire values return 400 Bad Request
                    client
                        .patch("/api/v1/admin/backups/policy") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                            contentType(ContentType.Application.Json)
                            setBody("{bad-json")
                        }.status shouldBe HttpStatusCode.BadRequest

                    val nonObjResp =
                        client.patch("/api/v1/admin/backups/policy") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                            contentType(ContentType.Application.Json)
                            setBody("[1,2,3]")
                        }
                    nonObjResp.shouldBeProblem(HttpStatusCode.BadRequest).detail shouldBe "Request body must be a JSON object"

                    val stringObjResp =
                        client.patch("/api/v1/admin/backups/policy") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                            contentType(ContentType.Application.Json)
                            setBody("\"str\"")
                        }
                    stringObjResp.shouldBeProblem(HttpStatusCode.BadRequest).detail shouldBe "Request body must be a JSON object"

                    client
                        .patch("/api/v1/admin/backups/policy") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"retentionCount":"not-a-number"}""")
                        }.status shouldBe HttpStatusCode.BadRequest

                    client
                        .put("/api/v1/admin/backups/s3") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                            contentType(ContentType.Application.Json)
                            setBody("{bad-json")
                        }.status shouldBe HttpStatusCode.BadRequest

                    client
                        .put("/api/v1/admin/backups/s3") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"enabled":true,"endpoint":"https://s3.example.com","bucket":"b","storageMode":"invalid_mode"}""")
                        }.status shouldBe HttpStatusCode.BadRequest

                    client
                        .delete("/api/v1/admin/backups/miru-backup-1?location=bogus") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                }
            }
        }

        test("POST /api/v1/admin/backups/s3/test allows empty payloads and rejects overrides with RFC 7807 409 when env-managed") {
            val fakeS3 = InMemoryRoutesS3Client()
            val envBackupConfig =
                BackupConfig(
                    s3 =
                        BackupS3Config(
                            enabled = true,
                            endpoint = "https://s3.us-east-1.amazonaws.com",
                            region = "us-east-1",
                            bucket = "env-backups",
                            prefix = "miru/prod/",
                            accessKeyId = TestCredentials.s3AccessKeyId(seed = "env-ak"),
                            secretAccessKey = TestCredentials.s3SecretKey(seed = "env-sk"),
                        ),
                )
            createBackupRoutesHarness(
                supported = true,
                isLeader = true,
                s3Client = fakeS3,
                backupConfig = envBackupConfig,
            ).use { harness ->
                val adminPassword = TestCredentials.password(seed = "admin")
                val adminToken = harness.authService.setupInitialAdmin("admin", adminPassword).shouldBeRight().signedToken
                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            serverOptions = HttpServerOptions(leadershipState = harness.leadershipState),
                            auth = AuthRouteDeps(authService = harness.authService),
                            operations =
                                OperationsRouteDeps(
                                    scheduledJobService = harness.scheduledJobService,
                                    databaseBackupService = harness.backupService,
                                ),
                        )
                    }

                    // Empty body and {} both test the declared env-managed S3 target cleanly.
                    val emptyResp =
                        client.post("/api/v1/admin/backups/s3/test") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }
                    emptyResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<BackupS3TestResponse>(emptyResp.bodyAsText()).message shouldContain "env-backups"

                    val emptyJsonResp =
                        client.post("/api/v1/admin/backups/s3/test") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                            contentType(ContentType.Application.Json)
                            setBody("{}")
                        }
                    emptyJsonResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<BackupS3TestResponse>(emptyJsonResp.bodyAsText()).ok shouldBe true

                    // Any non-empty override field fails closed with RFC 7807 409 Conflict.
                    val endpointOverrideResp =
                        client.post("/api/v1/admin/backups/s3/test") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"endpoint":"https://evil.example.test"}""")
                        }
                    endpointOverrideResp.shouldBeProblem(HttpStatusCode.Conflict).detail shouldContain "environment variables"

                    val flagOverrideResp =
                        client.post("/api/v1/admin/backups/s3/test") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"forcePathStyle":true}""")
                        }
                    flagOverrideResp.shouldBeProblem(HttpStatusCode.Conflict)
                }
            }
        }
    })
