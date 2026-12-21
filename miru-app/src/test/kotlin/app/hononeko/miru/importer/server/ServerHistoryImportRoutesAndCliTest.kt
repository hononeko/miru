package app.hononeko.miru.importer.server

import app.hononeko.miru.ImportCli
import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerHistoryEntry
import app.hononeko.miru.adapter.MediaServerHistoryPage
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.auth.Argon2Params
import app.hononeko.miru.auth.Argon2idPasswordHasher
import app.hononeko.miru.auth.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseAndSessionConfig
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.ExposedApiKeyRepository
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.repository.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.io.path.absolutePathString
import kotlin.time.Duration.Companion.seconds

class ServerHistoryImportRoutesAndCliTest :
    FunSpec({
        test("Admin server history import routes enforce RBAC, leaderOnly, preflight, and async job lifecycle") {
            val dir = Files.createTempDirectory("miru-server-hist-routes-test-")
            val dbPath = dir.resolve("miru.db").absolutePathString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = "super-secret-session-signing-key-32-chars")
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val authService =
                AuthService(
                    accountRepository = ExposedAuthAccountRepository(handle),
                    sessionRepository = ExposedAuthSessionRepository(handle),
                    apiKeyRepository = ExposedApiKeyRepository(handle),
                    userRepository = userRepo,
                    passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                    authConfig = authConfig,
                )
            val appConfig =
                AppConfig(
                    server = ServerConfig(host = "127.0.0.1", port = 8080),
                    database = DatabaseConfig.Sqlite(dbPath),
                    session = SessionConfig(),
                    auth = authConfig,
                )

            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = "srv-plex",
                        slug = "main-plex",
                        name = "Main Plex",
                        serverType = "plex",
                        machineId = "mid-p",
                        baseUrl = "http://plex:32400",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ).shouldBeRight()

            val stubAdapter =
                StubHistoryAdapter(
                    "plex",
                    MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.PER_PLAY_LOG),
                ) { _, _, _, _ ->
                    MediaServerHistoryPage(
                        items =
                            listOf(
                                MediaServerHistoryEntry(
                                    sourcePlayId = "play-1",
                                    userExternalId = "1001",
                                    userName = "alice",
                                    media = StreamMedia("rk-1", MediaType.MOVIE, "Interstellar", librarySectionId = "1"),
                                    startedAtMs = 1_750_000_000_000L,
                                    stoppedAtMs = 1_750_010_000_000L,
                                    watchedDurationSec = 10_000,
                                    reportedWatched = true,
                                ),
                            ),
                        totalEstimated = 1,
                    ).right()
                }
            val jobManager =
                MediaServerHistoryImportJobManager(
                    importerService = createServerHistoryTestService(handle, mapOf("srv-plex" to stubAdapter)),
                )
            val isLeaderFlow = MutableStateFlow(true)
            val leadership =
                object : LeadershipState {
                    override val isLeader: Boolean get() = isLeaderFlow.value
                    override val state: StateFlow<Boolean> = isLeaderFlow
                }

            try {
                val adminToken = authService.setupInitialAdmin("admin", "AdminPass123!").shouldBeRight().signedToken
                authService.createAccount("viewer", "ViewerPass123!", role = MiruRole.USER).shouldBeRight()
                val viewerToken = authService.login("viewer", "ViewerPass123!").shouldBeRight().signedToken

                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            authService = authService,
                            serverHistoryImportJobManager = jobManager,
                            leadershipState = leadership,
                        )
                    }

                    // 401 unauthenticated & 403 non-admin
                    client.get("/api/v1/admin/imports/servers/main-plex/preflight").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/admin/imports/servers/main-plex/preflight") {
                        cookie(SESSION_COOKIE_NAME, viewerToken)
                    }.status shouldBe HttpStatusCode.Forbidden

                    // 200 preflight as admin
                    val preflightResp =
                        client.get("/api/v1/admin/imports/servers/main-plex/preflight") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }
                    preflightResp.status shouldBe HttpStatusCode.OK
                    val preflight = MiruJson.decodeFromString<ServerHistoryPreflightResponse>(preflightResp.bodyAsText())
                    preflight.serverId shouldBe "srv-plex"
                    preflight.historyExportMode shouldBe "PER_PLAY_LOG"

                    // Follower returns 503 on leaderOnly job endpoints, while preflight still returns 200
                    isLeaderFlow.value = false
                    client.post("/api/v1/admin/imports/servers/main-plex/jobs") {
                        cookie(SESSION_COOKIE_NAME, adminToken)
                        contentType(ContentType.Application.Json)
                        setBody("""{"dryRun":true}""")
                    }.status shouldBe HttpStatusCode.ServiceUnavailable
                    client.get("/api/v1/admin/imports/servers/main-plex/preflight") {
                        cookie(SESSION_COOKIE_NAME, adminToken)
                    }.status shouldBe HttpStatusCode.OK
                    isLeaderFlow.value = true

                    // Start -> poll -> delete flow
                    val startResp =
                        client.post("/api/v1/admin/imports/servers/main-plex/jobs") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"dryRun":false,"deduplicateCrossServer":true}""")
                        }
                    startResp.status shouldBe HttpStatusCode.Accepted
                    val started = MiruJson.decodeFromString<ServerHistoryImportJobResponse>(startResp.bodyAsText())

                    eventually(5.seconds) {
                        val pollResp =
                            client.get("/api/v1/admin/imports/servers/main-plex/jobs/${started.jobId}") {
                                cookie(SESSION_COOKIE_NAME, adminToken)
                            }
                        pollResp.status shouldBe HttpStatusCode.OK
                        val polled = MiruJson.decodeFromString<ServerHistoryImportJobResponse>(pollResp.bodyAsText())
                        polled.status shouldBe ServerHistoryImportJobStatus.COMPLETED
                        polled.report?.playsImported shouldBe 1
                    }

                    val deleteResp =
                        client.delete("/api/v1/admin/imports/servers/main-plex/jobs/${started.jobId}") {
                            cookie(SESSION_COOKIE_NAME, adminToken)
                        }
                    deleteResp.status shouldBe HttpStatusCode.NoContent

                    client.get("/api/v1/admin/imports/servers/main-plex/jobs/${started.jobId}") {
                        cookie(SESSION_COOKIE_NAME, adminToken)
                    }.status shouldBe HttpStatusCode.NotFound
                }
            } finally {
                jobManager.stop()
                handle.close()
            }
        }

        test("ServerHistoryCli and ImportCli support --help, validation errors, --dry-run, and real import") {
            val dir = Files.createTempDirectory("miru-server-hist-cli-test-")
            val dbPath = dir.resolve("miru.db").absolutePathString()
            val env = mapOf("SQLITE_PATH" to dbPath)

            val helpOut = ByteArrayOutputStream()
            val helpErr = ByteArrayOutputStream()
            ImportCli.run(listOf("server", "--help"), out = PrintStream(helpOut), err = PrintStream(helpErr)) shouldBe 0
            helpOut.toString() shouldContain "Usage: import server --server"

            val errBuf = ByteArrayOutputStream()
            ServerHistoryCli.run(listOf("--dry-run"), err = PrintStream(errBuf), env = env, hocon = null) shouldBe 1
            errBuf.toString() shouldContain "--server"

            val badSinceErr = ByteArrayOutputStream()
            ServerHistoryCli.run(
                args = listOf("--server", "plex", "--since", "not-a-date"),
                err = PrintStream(badSinceErr),
                env = env,
                hocon = null,
            ) shouldBe 1
            badSinceErr.toString() shouldContain "Invalid --since"

            DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight().use { handle ->
                ExposedMediaServerRepository(handle)
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            slug = "main-plex",
                            name = "Main Plex",
                            serverType = "plex",
                            machineId = "mid-p",
                            baseUrl = "http://plex:32400",
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                    ).shouldBeRight()
            }

            val adapter =
                StubHistoryAdapter(
                    "plex",
                    MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.PER_PLAY_LOG),
                ) { _, _, _, _ ->
                    MediaServerHistoryPage(
                        items =
                            listOf(
                                MediaServerHistoryEntry(
                                    sourcePlayId = "cli-play-1",
                                    userExternalId = "u-1",
                                    userName = "alice",
                                    media = StreamMedia("rk-1", MediaType.MOVIE, "Blade Runner 2049", librarySectionId = "1"),
                                    startedAtMs = 1_750_000_000_000L,
                                    stoppedAtMs = 1_750_009_000_000L,
                                    watchedDurationSec = 9_000,
                                    reportedWatched = true,
                                ),
                            ),
                    ).right()
                }
            val opener: (
                DatabaseAndSessionConfig,
                MediaServerRecord,
            ) -> Either<app.hononeko.miru.domain.error.MiruError, ServerHistoryCli.OpenedCliAdapter> =
                { _, rec ->
                    Either.Right(ServerHistoryCli.OpenedCliAdapter(ServerAdapterResolver.single(adapter, serverId = rec.id)))
                }

            val dryOut = ByteArrayOutputStream()
            val dryCode =
                ServerHistoryCli.run(
                    args =
                        listOf(
                            "--server",
                            "main-plex",
                            "--since=2025-01-01T00:00:00Z",
                            "--user",
                            "u-1",
                            "--dry-run",
                            "--no-cross-server-dedup",
                        ),
                    out = PrintStream(dryOut),
                    env = env,
                    hocon = null,
                    adapterOpener = opener,
                )
            dryCode shouldBe 0
            dryOut.toString() shouldContain "DRY RUN"
            dryOut.toString() shouldContain "Plays imported:             1"

            val realOut = ByteArrayOutputStream()
            val realCode =
                ServerHistoryCli.run(
                    args = listOf("--server=srv-plex", "--min-duration=60"),
                    out = PrintStream(realOut),
                    env = env,
                    hocon = null,
                    adapterOpener = opener,
                )
            realCode shouldBe 0
            realOut.toString() shouldContain "IMPORT"

            val badMinErr = ByteArrayOutputStream()
            ServerHistoryCli.run(
                args = listOf("--server=srv-plex", "--min-duration", "-5"),
                err = PrintStream(badMinErr),
                env = env,
                hocon = null,
                adapterOpener = opener,
            ) shouldBe 1
            badMinErr.toString() shouldContain "Invalid --min-duration"

            DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight().use { handle ->
                ExposedHistoryReadRepository(handle)
                    .query(HistoryFilter(serverId = "srv-plex"))
                    .shouldBeRight()
                    .totalCount shouldBe 1L
            }
        }
    })
