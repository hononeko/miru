package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.auth.Argon2Params
import app.hononeko.miru.auth.Argon2idPasswordHasher
import app.hononeko.miru.auth.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.backup.UnsupportedDatabaseBackupSnapshotPort
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.createDatabaseBackupService
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseDialect
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.repository.ExposedApiKeyRepository
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.service.DatabaseBackupService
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
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

private class BackupRoutesHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val authService: AuthService,
    val backupService: DatabaseBackupService,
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
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createBackupRoutesHarness(
    supported: Boolean = true,
    isLeader: Boolean = true,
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
    return BackupRoutesHarness(
        tempDir = dir,
        dbHandle = handle,
        authService = authService,
        backupService = backupService,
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
                            authService = harness.authService,
                            databaseBackupService = harness.backupService,
                            leadershipState = harness.leadershipState,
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
                            authService = harness.authService,
                            databaseBackupService = harness.backupService,
                            leadershipState = harness.leadershipState,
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
    })
