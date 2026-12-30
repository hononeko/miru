package app.hononeko.miru.importer.tracearr

import app.hononeko.miru.MiruJson
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.ImportCli
import app.hononeko.miru.importer.cli.TracearrCli
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.port.InspectTracearrRequest
import app.hononeko.miru.importer.port.InspectTracearrResponse
import app.hononeko.miru.importer.port.StartTracearrImportRequest
import app.hononeko.miru.importer.port.TracearrImportJobResponse
import app.hononeko.miru.importer.port.TracearrImportJobStatus
import app.hononeko.miru.importer.port.TracearrServerMappingRequest
import app.hononeko.miru.importer.port.TracearrServerTargetMode
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import arrow.core.Either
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
import kotlin.time.Duration.Companion.seconds
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.OperationsRouteDeps

class TracearrImportRoutesAndCliTest :
    FunSpec({
        fun fakeDataSource(): TracearrDataSource =
            object : TracearrDataSource {
                override suspend fun inspect(): Either<MiruError, TracearrInspectSnapshot> =
                    Either.Right(
                        TracearrInspectSnapshot(
                            tracearrVersion = "2.5.0",
                            servers = listOf(TracearrSourceServer("tsrv-1", "Main Plex", "plex", historical = false)),
                        ),
                    )

                override suspend fun fetchUsers(
                    onRateLimitWait: (Long) -> Unit,
                ): Either<MiruError, List<TracearrSourceUserIdentity>> = Either.Right(emptyList())

                override suspend fun streamHistory(
                    tracearrServerId: String,
                    sinceMs: Long?,
                    onRateLimitWait: (Long) -> Unit,
                    onRow: suspend (TracearrSourceHistoryRow) -> Either<MiruError, Unit>,
                ): Either<MiruError, Unit> =
                    onRow(
                        TracearrSourceHistoryRow(
                            id = "chain-1",
                            referenceId = "chain-1",
                            state = "stopped",
                            mediaType = "movie",
                            mediaTitle = "Your Name",
                            ratingKey = "777",
                            startedAt = "2025-07-01T20:00:00Z",
                            stoppedAt = "2025-07-01T21:46:00Z",
                            watched = true,
                            user = TracearrHistoryUserRef(serverUserId = "su-1", username = "taki"),
                        ),
                    )
            }

        test("Tracearr admin routes enforce RBAC, leaderOnly, and complete inspect -> start -> poll -> delete flow") {
            val dir = Files.createTempDirectory("miru-tracearr-routes-test-")
            val dbPath = dir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = "super-secret-session-signing-key-32-chars")
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val historyRepo = ExposedPlaybackHistoryRepository(handle)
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
            val importer =
                TracearrImporterService(
                    dataSourceFactory = TracearrDataSourceFactory { _, _ -> Either.Right(fakeDataSource()) },
                    importPort =
                        MiruCanonicalHistoryImportPort(
                            mediaServerRepository = serverRepo,
                            userRepository = userRepo,
                            playbackHistoryRepository = historyRepo,
                        ),
                )
            val jobManager = TracearrImportJobManager(tracearrImporterService = importer)

            val adminSession = authService.setupInitialAdmin("admin", "StrongAdminPass123!").shouldBeRight()
            authService.createAccount("viewer", "StrongViewerPass123!", role = MiruRole.USER).shouldBeRight()
            val viewerSession = authService.login("viewer", "StrongViewerPass123!").shouldBeRight()

            val leaderFlow = MutableStateFlow(true)
            val toggleableLeadership =
                object : LeadershipState {
                    override val isLeader: Boolean get() = leaderFlow.value
                    override val state: StateFlow<Boolean> = leaderFlow
                }

            try {
                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            serverOptions = HttpServerOptions(leadershipState = toggleableLeadership),
                            auth = AuthRouteDeps(authService = authService),
                            operations = OperationsRouteDeps(tracearrImportJobManager = jobManager),
                        )
                    }

                    val inspectPayload = MiruJson.encodeToString(InspectTracearrRequest("http://tracearr:3000", "trr_pub_ok"))

                    // Unauthenticated -> 401
                    client.post("/api/v1/admin/imports/tracearr/inspect") {
                        contentType(ContentType.Application.Json)
                        setBody(inspectPayload)
                    }.status shouldBe HttpStatusCode.Unauthorized

                    // Non-admin USER -> 403
                    client.post("/api/v1/admin/imports/tracearr/inspect") {
                        cookie(SESSION_COOKIE_NAME, viewerSession.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody(inspectPayload)
                    }.status shouldBe HttpStatusCode.Forbidden

                    // Admin inspect -> 200
                    val inspectRes =
                        client.post("/api/v1/admin/imports/tracearr/inspect") {
                            cookie(SESSION_COOKIE_NAME, adminSession.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(inspectPayload)
                        }
                    inspectRes.status shouldBe HttpStatusCode.OK
                    val inspected = MiruJson.decodeFromString<InspectTracearrResponse>(inspectRes.bodyAsText())
                    inspected.servers.single().tracearrServerId shouldBe "tsrv-1"

                    // Follower mode blocks /inspect and /jobs with 503
                    leaderFlow.value = false
                    client.post("/api/v1/admin/imports/tracearr/inspect") {
                        cookie(SESSION_COOKIE_NAME, adminSession.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody(inspectPayload)
                    }.status shouldBe HttpStatusCode.ServiceUnavailable
                    val startPayload =
                        MiruJson.encodeToString(
                            StartTracearrImportRequest(
                                baseUrl = "http://tracearr:3000",
                                apiToken = "trr_pub_ok",
                                dryRun = false,
                                serverMappings =
                                    listOf(
                                        TracearrServerMappingRequest("tsrv-1", TracearrServerTargetMode.CREATE_PLACEHOLDER),
                                    ),
                            ),
                        )
                    client.post("/api/v1/admin/imports/tracearr/jobs") {
                        cookie(SESSION_COOKIE_NAME, adminSession.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody(startPayload)
                    }.status shouldBe HttpStatusCode.ServiceUnavailable

                    // Leader mode starts job -> 202, polls to COMPLETED, then DELETE -> 204
                    leaderFlow.value = true
                    val startRes =
                        client.post("/api/v1/admin/imports/tracearr/jobs") {
                            cookie(SESSION_COOKIE_NAME, adminSession.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(startPayload)
                        }
                    startRes.status shouldBe HttpStatusCode.Accepted
                    val startedJob = MiruJson.decodeFromString<TracearrImportJobResponse>(startRes.bodyAsText())

                    eventually(5.seconds) {
                        val pollRes =
                            client.get("/api/v1/admin/imports/tracearr/jobs/${startedJob.jobId}") {
                                cookie(SESSION_COOKIE_NAME, adminSession.signedToken)
                            }
                        pollRes.status shouldBe HttpStatusCode.OK
                        val polled = MiruJson.decodeFromString<TracearrImportJobResponse>(pollRes.bodyAsText())
                        polled.status shouldBe TracearrImportJobStatus.COMPLETED
                        polled.report?.historyImported shouldBe 1
                    }

                    client.delete("/api/v1/admin/imports/tracearr/jobs/${startedJob.jobId}") {
                        cookie(SESSION_COOKIE_NAME, adminSession.signedToken)
                    }.status shouldBe HttpStatusCode.NoContent
                }
            } finally {
                jobManager.stop()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("ImportCli routes tautulli/tracearr and TracearrCli supports --list-servers, --auto-map, and --map") {
            val dir = Files.createTempDirectory("miru-tracearr-cli-test-")
            val dbPath = dir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val now = 1_765_000_000_000L
            ExposedMediaServerRepository(handle)
                .upsert(
                    MediaServerRecord(
                        id = "miru-plex-cli",
                        name = "Main Plex",
                        serverType = "plex",
                        machineId = "pm-cli",
                        baseUrl = "http://plex:32400",
                        createdAtMs = now,
                        updatedAtMs = now,
                    ),
                ).shouldBeRight()
            handle.close()

            val env = mapOf("DB_ENGINE" to "sqlite", "SQLITE_PATH" to dbPath, "MY_TRACEARR_TOKEN" to "trr_pub_cli")
            val factory = TracearrDataSourceFactory { _, _ -> Either.Right(fakeDataSource()) }

            try {
                // ImportCli help & unsupported source
                val helpOut = ByteArrayOutputStream()
                ImportCli.run(listOf("--help"), out = PrintStream(helpOut)) shouldBe 0
                helpOut.toString() shouldContain "tautulli|jellystat|tracearr"

                val badErr = ByteArrayOutputStream()
                ImportCli.run(listOf("unknown"), err = PrintStream(badErr)) shouldBe 1
                badErr.toString() shouldContain "Unsupported import source"

                // --list-servers
                val listOut = ByteArrayOutputStream()
                TracearrCli.run(
                    args = listOf("--url", "http://tracearr:3000", "--token-env", "MY_TRACEARR_TOKEN", "--list-servers"),
                    out = PrintStream(listOut),
                    env = env,
                    hocon = null,
                    dataSourceFactory = factory,
                ) shouldBe 0
                listOut.toString() shouldContain "tsrv-1"
                listOut.toString() shouldContain "miru-plex-cli"

                // --auto-map + --dry-run + --since
                val dryOut = ByteArrayOutputStream()
                TracearrCli.run(
                    args =
                        listOf(
                            "--url=http://tracearr:3000",
                            "--token-env=MY_TRACEARR_TOKEN",
                            "--auto-map",
                            "--since=2025-01-01T00:00:00Z",
                            "--dry-run",
                        ),
                    out = PrintStream(dryOut),
                    env = env,
                    hocon = null,
                    dataSourceFactory = factory,
                ) shouldBe 0
                dryOut.toString() shouldContain "Tracearr DRY-RUN complete"
                dryOut.toString() shouldContain "historyImported:                1"

                // Explicit --map real run
                val importOut = ByteArrayOutputStream()
                TracearrCli.run(
                    args = listOf("--url", "http://tracearr:3000", "--token-env", "MY_TRACEARR_TOKEN", "--map", "tsrv-1=miru-plex-cli"),
                    out = PrintStream(importOut),
                    env = env,
                    hocon = null,
                    dataSourceFactory = factory,
                ) shouldBe 0
                importOut.toString() shouldContain "Tracearr IMPORT complete"

                // --help, --token, default env token, --since epoch/invalid, --map= inline & placeholder, and arg error paths
                val cliHelp = ByteArrayOutputStream()
                TracearrCli.run(
                    listOf("--help"),
                    out = PrintStream(cliHelp),
                    env = env,
                    hocon = null,
                    dataSourceFactory = factory,
                ) shouldBe 0
                cliHelp.toString() shouldContain "--url"

                val dbOnlyEnv = mapOf("DB_ENGINE" to "sqlite", "SQLITE_PATH" to dbPath)
                val tokenRunOut = ByteArrayOutputStream()
                TracearrCli.run(
                    args =
                        listOf(
                            "--url",
                            "http://tracearr:3000",
                            "--token",
                            "direct-token",
                            "--since",
                            "1700000000000",
                            "--map=tsrv-1=placeholder",
                            "--dry-run",
                        ),
                    out = PrintStream(tokenRunOut),
                    env = dbOnlyEnv,
                    hocon = null,
                    dataSourceFactory = factory,
                ) shouldBe 0
                tokenRunOut.toString() shouldContain "(placeholder)"

                val defaultEnvOut = ByteArrayOutputStream()
                TracearrCli.run(
                    args = listOf("--url=http://tracearr:3000", "--list-servers"),
                    out = PrintStream(defaultEnvOut),
                    env = dbOnlyEnv + ("TRACEARR_API_TOKEN" to "env-default-token"),
                    hocon = null,
                    dataSourceFactory = factory,
                ) shouldBe 0
                defaultEnvOut.toString() shouldContain "tsrv-1"

                val errOut = ByteArrayOutputStream()
                val failRuns =
                    listOf(
                        emptyList<String>() to env,
                        listOf("--url") to env,
                        listOf("--url=") to env,
                        listOf("--url", "http://tracearr:3000", "--token-env", "MISSING_ENV") to emptyMap(),
                        listOf("--url", "http://tracearr:3000") to emptyMap(),
                        listOf("--url", "http://tracearr:3000", "--token=t", "--since=not-a-date") to emptyMap(),
                        listOf("--url", "http://tracearr:3000", "--token=t", "--map", "badmapping") to emptyMap(),
                        listOf("--url", "http://tracearr:3000", "--token=t", "--map", "=target") to emptyMap(),
                        listOf("--url", "http://tracearr:3000", "--token=t", "--unknown-flag") to emptyMap(),
                        // Neither --map nor --auto-map provided
                        listOf("--url", "http://tracearr:3000", "--token=t") to emptyMap(),
                    )
                for ((args, runEnv) in failRuns) {
                    TracearrCli.run(
                        args,
                        err = PrintStream(errOut),
                        env = runEnv,
                        hocon = null,
                        dataSourceFactory = factory,
                    ) shouldBe 1
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
