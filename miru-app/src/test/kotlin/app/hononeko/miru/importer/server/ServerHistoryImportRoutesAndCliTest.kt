package app.hononeko.miru.importer.server

import app.hononeko.miru.ImportCli
import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerHistoryEntry
import app.hononeko.miru.adapter.MediaServerHistoryPage
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.config.DatabaseAndSessionConfig
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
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
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.OperationsRouteDeps

private const val DEFAULT_TEST_CLOCK_MS = 1_750_000_100_000L

private class StubHistoryAdapter(
    override val serverType: String,
    override val capabilities: MediaServerCapabilities,
    private val pageHandler: suspend (
        cursor: String?,
        pageSize: Int,
        sinceMs: Long?,
        excludedSectionKeys: Set<String>,
    ) -> Either<MiruError, MediaServerHistoryPage> = { _, _, _, _ -> MediaServerHistoryPage(emptyList()).right() },
) : MediaServerAdapter {
    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        ServerIdentity("mid-$serverType", "Stub $serverType", "1.0").right()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = emptyList<ActiveStreamSnapshot>().right()

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = emptyList<MediaUser>().right()

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> = emptyList<LibrarySectionInfo>().right()

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = 0.right()

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> = LibraryItemsPage(0, start, emptyList()).right()

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        Either.Left(MiruError.NotFound("Media", ratingKey))

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = Either.Left(MiruError.NotFound("Artwork", path))

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> = Unit.right()

    override suspend fun fetchPlaybackHistory(
        cursor: String?,
        pageSize: Int,
        sinceMs: Long?,
        excludedSectionKeys: Set<String>,
        allowedExternalUserIds: Set<String>?,
    ): Either<MiruError, MediaServerHistoryPage> = pageHandler(cursor, pageSize, sinceMs, excludedSectionKeys)
}

private fun createServerHistoryTestService(
    handle: DatabaseHandle,
    adaptersByServerId: Map<String, MediaServerAdapter>,
    clock: () -> Long = { DEFAULT_TEST_CLOCK_MS },
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.ALL_ENABLED,
): MediaServerHistoryImporterService {
    val serverRepo = ExposedMediaServerRepository(handle)
    val userRepo = ExposedUserRepository(handle)
    val writeRepo = ExposedPlaybackWriteRepository(handle)
    val readRepo = ExposedHistoryReadRepository(handle)
    val accountRepo = ExposedAuthAccountRepository(handle)
    val importPort =
        MiruCanonicalHistoryImportPort(
            mediaServerRepository = serverRepo,
            userRepository = userRepo,
            playbackHistoryRepository = writeRepo,
            authAccountRepository = accountRepo,
            historyReadRepository = readRepo,
            clock = clock,
            featurePolicy = featurePolicy,
        )
    return MediaServerHistoryImporterService(
        mediaServerRepository = serverRepo,
        adapterResolver = ServerAdapterResolver.of(adapterForServer = { id -> adaptersByServerId[id] }),
        importPort = importPort,
        userRepository = userRepo,
        libraryRepository = ExposedLibraryRepository(handle),
        libraryExclusionRepository = ExposedLibraryExclusionRepository(handle),
        activeSessionRepository = ExposedActiveSessionRepository(handle),
        authAccountRepository = accountRepo,
        clock = clock,
        featurePolicy = featurePolicy,
    )
}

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
                            serverOptions = HttpServerOptions(leadershipState = leadership),
                            auth = AuthRouteDeps(authService = authService),
                            operations = OperationsRouteDeps(serverHistoryImportJobManager = jobManager),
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

        test("ServerHistoryCli enforces ENABLE_MUSIC and ENABLE_LIVE_TV flags via env and HOCON") {
            val dir = Files.createTempDirectory("miru-server-hist-cli-features-test-")
            val dbPath = dir.resolve("miru.db").absolutePathString()
            val baseEnv = mapOf("SQLITE_PATH" to dbPath)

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
                                    sourcePlayId = "cli-movie-1",
                                    userExternalId = "u-1",
                                    userName = "alice",
                                    media = StreamMedia("rk-m", MediaType.MOVIE, "Dune", librarySectionId = "1"),
                                    startedAtMs = 1_750_000_000_000L,
                                    stoppedAtMs = 1_750_007_200_000L,
                                    watchedDurationSec = 7_200,
                                    reportedWatched = true,
                                ),
                                MediaServerHistoryEntry(
                                    sourcePlayId = "cli-track-1",
                                    userExternalId = "u-1",
                                    userName = "alice",
                                    media =
                                        StreamMedia(
                                            ratingKey = "rk-t",
                                            mediaType = MediaType.TRACK,
                                            title = "Feather",
                                            parentTitle = "Modal Soul",
                                            grandparentTitle = "Nujabes",
                                            durationMs = 180_000L,
                                            librarySectionId = "3",
                                        ),
                                    startedAtMs = 1_750_010_000_000L,
                                    stoppedAtMs = 1_750_010_180_000L,
                                    watchedDurationSec = 180,
                                    reportedWatched = true,
                                ),
                                MediaServerHistoryEntry(
                                    sourcePlayId = "cli-live-1",
                                    userExternalId = "u-1",
                                    userName = "alice",
                                    media =
                                        StreamMedia(
                                            ratingKey = "rk-l",
                                            mediaType = MediaType.LIVE_TV,
                                            title = "Evening News",
                                            grandparentTitle = "NBC",
                                            durationMs = 1_800_000L,
                                        ),
                                    startedAtMs = 1_750_020_000_000L,
                                    stoppedAtMs = 1_750_020_600_000L,
                                    watchedDurationSec = 600,
                                    reportedCompletionPercent = 100.0,
                                    reportedWatched = false,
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

            val invalidFlagErr = ByteArrayOutputStream()
            ServerHistoryCli.run(
                args = listOf("--server", "main-plex"),
                err = PrintStream(invalidFlagErr),
                env = baseEnv + ("ENABLE_MUSIC" to "sometimes"),
                hocon = null,
                adapterOpener = opener,
            ) shouldBe 1
            invalidFlagErr.toString() shouldContain "Configuration error"
            invalidFlagErr.toString() shouldContain "ENABLE_MUSIC"

            val defaultOut = ByteArrayOutputStream()
            ServerHistoryCli.run(
                args = listOf("--server", "main-plex"),
                out = PrintStream(defaultOut),
                env = baseEnv + mapOf("ENABLE_MUSIC" to "false", "ENABLE_LIVE_TV" to "false"),
                hocon = null,
                adapterOpener = opener,
            ) shouldBe 0
            defaultOut.toString() shouldContain "Plays imported:             1"

            val musicOut = ByteArrayOutputStream()
            ServerHistoryCli.run(
                args = listOf("--server", "main-plex"),
                out = PrintStream(musicOut),
                env = baseEnv + mapOf("ENABLE_MUSIC" to "true", "ENABLE_LIVE_TV" to "false"),
                hocon = null,
                adapterOpener = opener,
            ) shouldBe 0
            musicOut.toString() shouldContain "Plays imported:             1"

            val liveTvHocon = ConfigSource.of("miru.mediaServers.features.liveTv.enabled" to "true")
            val liveTvOut = ByteArrayOutputStream()
            ServerHistoryCli.run(
                args = listOf("--server", "main-plex"),
                out = PrintStream(liveTvOut),
                env = baseEnv,
                hocon = liveTvHocon,
                adapterOpener = opener,
            ) shouldBe 0
            liveTvOut.toString() shouldContain "Plays imported:             1"

            DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight().use { handle ->
                val items = ExposedHistoryReadRepository(handle).query(HistoryFilter(serverId = "srv-plex")).shouldBeRight().items
                items.map { it.media.mediaType }.toSet() shouldBe setOf("movie", "track", "live_tv")
                val liveItem = items.single { it.media.mediaType == "live_tv" }
                liveItem.completionPercent shouldBe 0.0
                liveItem.isWatched shouldBe true
            }
        }

        test("ServerHistoryCli default adapter opener gates disabled dedicated feature-flagged providers") {
            val dir = Files.createTempDirectory("miru-server-hist-cli-gate-test-")
            val dbPath = dir.resolve("miru.db").absolutePathString()
            val baseEnv = mapOf("SQLITE_PATH" to dbPath)

            DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight().use { handle ->
                val serverRepo = ExposedMediaServerRepository(handle)
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-navi",
                            slug = "my-navidrome",
                            name = "My Navidrome",
                            serverType = "navidrome",
                            machineId = "mid-n",
                            baseUrl = "http://navidrome:4533",
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                    ).shouldBeRight()
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-disp",
                            slug = "my-dispatcharr",
                            name = "My Dispatcharr",
                            serverType = "dispatcharr",
                            machineId = "mid-d",
                            baseUrl = "http://dispatcharr:9191",
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                    ).shouldBeRight()
            }

            val navidromeDisabledErr = ByteArrayOutputStream()
            ServerHistoryCli.run(
                args = listOf("--server", "my-navidrome"),
                err = PrintStream(navidromeDisabledErr),
                env = baseEnv,
                hocon = null,
            ) shouldBe 1
            navidromeDisabledErr.toString() shouldContain "ENABLE_MUSIC=true"

            val dispatcharrDisabledErr = ByteArrayOutputStream()
            ServerHistoryCli.run(
                args = listOf("--server", "my-dispatcharr"),
                err = PrintStream(dispatcharrDisabledErr),
                env = baseEnv,
                hocon = null,
            ) shouldBe 1
            dispatcharrDisabledErr.toString() shouldContain "ENABLE_LIVE_TV=true"

            val navidromeEnabledErr = ByteArrayOutputStream()
            ServerHistoryCli.run(
                args = listOf("--server", "my-navidrome"),
                err = PrintStream(navidromeEnabledErr),
                env = baseEnv + ("ENABLE_MUSIC" to "true"),
                hocon = null,
            ) shouldBe 1
            navidromeEnabledErr.toString() shouldContain "does not support native watch-history export"
        }
    })
