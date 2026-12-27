package app.hononeko.miru.adapter

import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.runtime.ServerInstanceRuntime
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.jellyfin.toRuntimeOptions
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.toRuntimeOptions
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.artwork.runtime.ArtworkProxyService
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.adapter.jellyfin.JellyfinConfig
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.http.ActiveStreamsResponse
import app.hononeko.miru.http.AdminServersResponse
import app.hononeko.miru.analytics.http.HistoryListResponse
import app.hononeko.miru.http.LibraryListResponse
import app.hononeko.miru.http.MediaDetailsResponse
import app.hononeko.miru.http.MediaServersResponse
import app.hononeko.miru.http.UsersListResponse
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedGuardrailRuleRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedStreamTerminationAuditRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.createAnalyticsServices
import app.hononeko.miru.analytics.service.LibraryQueryService
import app.hononeko.miru.service.MediaDetailsService
import app.hononeko.miru.service.MediaSectionAccessChecker
import app.hononeko.miru.service.StreamControlService
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.session.ReconcileTrigger
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.MediaRouteDeps
import app.hononeko.miru.runtime.StreamingRouteDeps

private const val PLEX_SECRET = "plex-multi-secret-token"
private const val JF_SECRET = "jf-multi-secret-key"

private class MultiServerHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val plexRuntime: ServerInstanceRuntime,
    val jellyfinRuntime: ServerInstanceRuntime,
    val registry: MediaServerRegistry,
    val statusService: MediaServerStatusService,
    val authService: AuthService,
    val appConfig: AppConfig,
    val serverRepo: ExposedMediaServerRepository,
    val userRepo: ExposedUserRepository,
    val sessionRepo: ExposedActiveSessionRepository,
    val historyRepo: ExposedPlaybackHistoryRepository,
    val libraryRepo: ExposedLibraryRepository,
) : AutoCloseable {
    override fun close() {
        runBlocking { registry.stop() }
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createPlexMockEngine(): MockEngine =
    MockEngine { req ->
        when (req.url.encodedPath) {
            "/" ->
                respond(
                    """{"MediaContainer":{"machineIdentifier":"plex-mid","friendlyName":"Home Plex","version":"1.41"}}""",
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            "/library/metadata/plex-m1" ->
                respond(
                    """{"MediaContainer":{"Metadata":[{"ratingKey":"plex-m1","type":"movie",""" +
                        """"title":"Plex Movie","librarySectionID":"1"}]}}""",
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            "/library/metadata/plex-m1/thumb" ->
                respond(byteArrayOf(10, 11), headers = headersOf(HttpHeaders.ContentType, "image/jpeg"))
            "/:/sessions/terminate" -> respond("")
            else -> respond("{}", headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }
    }

private fun createJellyfinMockEngine(): MockEngine =
    MockEngine { req ->
        when {
            req.url.encodedPath == "/System/Info" ->
                respond(
                    """{"Id":"jf-mid","ServerName":"Studio Jellyfin","Version":"10.10.3","OperatingSystem":"Linux"}""",
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            req.url.encodedPath == "/Items" && req.url.parameters["Ids"] == "jf-m1" ->
                respond(
                    """{"TotalRecordCount":1,"Items":[{"Id":"jf-m1","Name":"Jellyfin Movie","Type":"Movie",""" +
                        """"ParentId":"jf-lib1","ImageTags":{"Primary":"p1"}}]}""",
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            req.url.encodedPath == "/Items/jf-m1" ->
                respond("", status = HttpStatusCode.MethodNotAllowed)
            req.url.encodedPath == "/Items/jf-m1/Ancestors" ->
                respond(
                    """[{"Id":"jf-lib1","Name":"JF Movies","Type":"CollectionFolder"}]""",
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            req.url.encodedPath == "/Items/jf-m1/Images/Primary" ->
                respond(byteArrayOf(20, 21, 22), headers = headersOf(HttpHeaders.ContentType, "image/png"))
            req.method == HttpMethod.Post && req.url.encodedPath.endsWith("/Stop") ->
                respond("", status = HttpStatusCode.NoContent)
            else -> respond("[]", headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }
    }

private suspend fun seedMultiServerFixtures(
    plexSid: String,
    jfSid: String,
    userRepo: ExposedUserRepository,
    libraryRepo: ExposedLibraryRepository,
    sessionRepo: ExposedActiveSessionRepository,
    historyRepo: ExposedPlaybackHistoryRepository,
) {
    userRepo.upsert(UserRecord("u-plex", plexSid, "1", "alice", "Alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
    userRepo.upsert(UserRecord("u-jf", jfSid, "jf1", "alice", "Alice JF", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
    libraryRepo.upsertSection(LibrarySectionRecord(plexSid, "1", "Movies", "movie", itemCount = 10, updatedAtMs = 1L)).shouldBeRight()
    libraryRepo.upsertSection(
        LibrarySectionRecord(jfSid, "jf-lib1", "JF Movies", "movie", itemCount = 5, updatedAtMs = 1L),
    ).shouldBeRight()
    libraryRepo.replaceUserLibraryAccess(
        jfSid,
        listOf(UserLibraryAccessRecord(jfSid, "jf1", allLibraries = true, updatedAtMs = 1L)),
    ).shouldBeRight()

    val plexMedia = MediaMetadataRecord("plex-m1", "movie", "Plex Movie", durationMs = 100_000L, librarySectionKey = "1")
    val jfMedia =
        MediaMetadataRecord(
            ratingKey = "jf-m1",
            mediaType = "movie",
            title = "Jellyfin Movie",
            thumbPath = "/Items/jf-m1/Images/Primary",
            durationMs = 200_000L,
            librarySectionKey = "jf-lib1",
        )
    sessionRepo.upsert(
        ActiveSessionRecord(
            serverId = plexSid,
            sessionKey = "pk-1",
            sessionId = "ps-1",
            userId = "u-plex",
            media = plexMedia,
            viewOffsetMs = 10_000L,
            state = "playing",
            streamTech = StreamTechRecord("direct_play"),
            player = PlayerRecord(playerName = "Apple TV"),
            startedAtMs = 1_000L,
            lastSeenAtMs = 2_000L,
        ),
    ).shouldBeRight()
    sessionRepo.upsert(
        ActiveSessionRecord(
            serverId = jfSid,
            sessionKey = "jk-1",
            sessionId = "js-1",
            userId = "u-jf",
            media = jfMedia,
            viewOffsetMs = 50_000L,
            state = "playing",
            streamTech = StreamTechRecord("transcode", videoDecision = "transcode", hwTranscode = true),
            player = PlayerRecord(playerName = "Jellyfin Web"),
            startedAtMs = 1_500L,
            lastSeenAtMs = 2_500L,
        ),
    ).shouldBeRight()
    historyRepo.insert(
        PlaybackHistoryRecord(
            id = "h-plex",
            serverId = plexSid,
            userId = "u-plex",
            media = plexMedia,
            viewOffsetMs = 100_000L,
            watchedDurationSec = 100,
            completionPercent = 100.0,
            isWatched = true,
            streamTech = StreamTechRecord("direct_play"),
            player = PlayerRecord(playerName = "Apple TV"),
            startedAtMs = 1_000L,
            stoppedAtMs = 2_000L,
        ),
    ).shouldBeRight()
    historyRepo.insert(
        PlaybackHistoryRecord(
            id = "h-jf",
            serverId = jfSid,
            userId = "u-jf",
            media = jfMedia,
            viewOffsetMs = 200_000L,
            watchedDurationSec = 200,
            completionPercent = 100.0,
            isWatched = true,
            streamTech = StreamTechRecord("transcode"),
            player = PlayerRecord(playerName = "Jellyfin Web"),
            startedAtMs = 1_500L,
            stoppedAtMs = 3_000L,
        ),
    ).shouldBeRight()
}

private suspend fun createMultiServerHarness(): MultiServerHarness {
    val dir = Files.createTempDirectory("miru-multiserver-test-")
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
    val serverRepo = ExposedMediaServerRepository(handle)
    val userRepo = ExposedUserRepository(handle)
    val sessionRepo = ExposedActiveSessionRepository(handle)
    val historyRepo = ExposedPlaybackHistoryRepository(handle)
    val libraryRepo = ExposedLibraryRepository(handle)

    val plexConfig =
        PlexConfig(baseUrl = "http://plex.local:32400", token = PLEX_SECRET, pollIntervalSeconds = 60, websocketEnabled = false)
    val jfConfig =
        JellyfinConfig(baseUrl = "http://jellyfin.local:8096", apiKey = JF_SECRET, pollIntervalSeconds = 60, websocketEnabled = false)
    val plexEngine = createPlexMockEngine()
    val jfEngine = createJellyfinMockEngine()

    val plexRuntime =
        ServerInstanceRuntime(
            provider = PlexMediaServerProvider(httpClientEngineFactory = { plexEngine }),
            options = plexConfig.toRuntimeOptions(),
            databaseHandle = handle,
            mediaServerRepository = serverRepo,
        )
    val jfRuntime =
        ServerInstanceRuntime(
            provider = JellyfinMediaServerProvider(httpClientEngineFactory = { jfEngine }),
            options = jfConfig.toRuntimeOptions(),
            databaseHandle = handle,
            mediaServerRepository = serverRepo,
        )
    plexRuntime.initialize().shouldBeRight()
    jfRuntime.initialize().shouldBeRight()
    // Wait for each reconciler's immediate startup poll to settle before seeding active_sessions
    // so initial crash recovery cannot race with and clear the fixture rows.
    withTimeout(5_000L) {
        while (plexRuntime.lastReconcileHealth() == null || jfRuntime.lastReconcileHealth() == null) {
            delay(5L)
        }
    }

    val registry =
        MediaServerRegistry(
            runtimes = listOf(plexRuntime, jfRuntime),
            mediaServerRepository = serverRepo,
        )
    val statusService =
        MediaServerStatusService(
            mediaServerRegistry = registry,
            mediaServerRepository = serverRepo,
            userRepository = userRepo,
        )
    val plexSid = plexRuntime.serverIdProvider().shouldBeRight()
    val jfSid = jfRuntime.serverIdProvider().shouldBeRight()
    seedMultiServerFixtures(plexSid, jfSid, userRepo, libraryRepo, sessionRepo, historyRepo)

    val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = "multi-server-session-secret-32chars!")
    val authService =
        AuthService(
            accountRepository = ExposedAuthAccountRepository(handle),
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = userRepo,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 8192, iterations = 1, parallelism = 1)),
            authConfig = authConfig,
        )
    authService.createAccount("admin", "AdminPass-123!", role = MiruRole.ADMIN).shouldBeRight()
    authService.createAccount("viewer", "ViewerPass-123!", role = MiruRole.USER, linkedMediaUserIds = setOf("u-jf")).shouldBeRight()
    authService.createAccount("unlinked", "UnlinkedPass-123!", role = MiruRole.USER, linkedMediaUserIds = emptySet()).shouldBeRight()
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()),
            session = SessionConfig(),
            auth = authConfig,
        )

    return MultiServerHarness(
        dir,
        handle,
        plexRuntime,
        jfRuntime,
        registry,
        statusService,
        authService,
        appConfig,
        serverRepo,
        userRepo,
        sessionRepo,
        historyRepo,
        libraryRepo,
    )
}

class MediaServerRegistryAndMultiServerTest :
    FunSpec({
        test("unconfigured Jellyfin ServerInstanceRuntime stays dormant cleanly") {
            val dir = Files.createTempDirectory("miru-jf-dormant-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val jf =
                    ServerInstanceRuntime(
                        provider = JellyfinMediaServerProvider(),
                        options = JellyfinConfig().toRuntimeOptions(),
                        databaseHandle = handle,
                    )
                jf.initialize().shouldBeRight() shouldBe false
                jf.isConfigured() shouldBe false
                jf.stop()
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("serves unified Plex + Jellyfin streams, history, libraries, details, artwork, termination, and /servers") {
            val h = createMultiServerHarness()
            try {
                val adminSession = h.authService.login("admin", "AdminPass-123!").shouldBeRight().signedToken
                val viewerSession = h.authService.login("viewer", "ViewerPass-123!").shouldBeRight().signedToken
                val unlinkedSession = h.authService.login("unlinked", "UnlinkedPass-123!").shouldBeRight().signedToken
                val jfSid = h.jellyfinRuntime.serverIdProvider().shouldBeRight()
                val plexSid = h.plexRuntime.serverIdProvider().shouldBeRight()

                val sectionChecker =
                    MediaSectionAccessChecker(
                        libraryRepository = h.libraryRepo,
                        adapterResolver = h.registry,
                    )
                val streamsUsers =
                    StreamsAndUsersService(
                        h.sessionRepo,
                        h.userRepo,
                        h.historyRepo,
                        { h.registry.currentLiveTechnical() },
                        { h.registry.currentDefaultServerName() },
                        h.serverRepo,
                    )
                val analyticsServices = createAnalyticsServices(h.historyRepo, h.userRepo, mediaServerRepository = h.serverRepo)
                val libQuery = LibraryQueryService(h.libraryRepo, mediaServerRepository = h.serverRepo)
                val detailsService =
                    MediaDetailsService(
                        adapterResolver = h.registry,
                        playbackHistoryRepository = h.historyRepo,
                        libraryRepository = h.libraryRepo,
                        sectionAccessChecker = sectionChecker,
                        mediaServerRepository = h.serverRepo,
                    )
                val artworkService =
                    ArtworkProxyService(
                        adapterResolver = h.registry,
                        userRepository = h.userRepo,
                        libraryRepository = h.libraryRepo,
                        sectionAccessChecker = sectionChecker,
                    )
                val streamControl =
                    StreamControlService(
                        adapterResolver = h.registry,
                        activeSessionRepository = h.sessionRepo,
                        userRepository = h.userRepo,
                        guardrailRuleRepository = ExposedGuardrailRuleRepository(h.dbHandle),
                        auditRepository = ExposedStreamTerminationAuditRepository(h.dbHandle),
                    )

                testApplication {
                    application {
                        miruModule(
                            config = h.appConfig,
                            auth = AuthRouteDeps(authService = h.authService),
                            media =
                                MediaRouteDeps(
                                libraryQueryService = libQuery,
                                mediaDetailsService = detailsService,
                                artworkProxyService = artworkService,
                                mediaServerRegistry = h.registry,
                                mediaServerStatusService = h.statusService,
                                ),
                            streaming =
                                StreamingRouteDeps(
                                streamsAndUsersService = streamsUsers,
                                analyticsServices = analyticsServices,
                                streamControlService = streamControl,
                                ),
                        )
                    }

                    // Non-admin /api/v1/servers hides baseUrl/machineId/secrets AND scopes to linked servers only
                    val publicServersBody =
                        client.get("/api/v1/servers") { cookie(SESSION_COOKIE_NAME, viewerSession) }.bodyAsText()
                    publicServersBody shouldNotContain "plex.local"
                    publicServersBody shouldNotContain JF_SECRET
                    publicServersBody shouldNotContain "Home Plex"
                    val publicServers = MiruJson.decodeFromString<MediaServersResponse>(publicServersBody)
                    publicServers.servers shouldHaveSize 1
                    publicServers.servers.single().serverType shouldBe "jellyfin"

                    // Unlinked viewer fails closed to empty server list
                    val unlinkedServers =
                        MiruJson.decodeFromString<MediaServersResponse>(
                            client.get("/api/v1/servers") { cookie(SESSION_COOKIE_NAME, unlinkedSession) }.bodyAsText(),
                        )
                    unlinkedServers.servers shouldHaveSize 0

                    // Admin /api/v1/servers sees all configured servers
                    val adminPublicServers =
                        MiruJson.decodeFromString<MediaServersResponse>(
                            client.get("/api/v1/servers") { cookie(SESSION_COOKIE_NAME, adminSession) }.bodyAsText(),
                        )
                    adminPublicServers.servers shouldHaveSize 2
                    adminPublicServers.servers.map { it.serverType }.toSet() shouldBe setOf("plex", "jellyfin")

                    // Viewer /api/v1/streams scopes serverName to accessible servers only (and null for unreachable/unlinked)
                    val viewerStreams =
                        MiruJson.decodeFromString<ActiveStreamsResponse>(
                            client.get("/api/v1/streams") { cookie(SESSION_COOKIE_NAME, viewerSession) }.bodyAsText(),
                        )
                    viewerStreams.serverName shouldBe "Studio Jellyfin"
                    val viewerUnreachableStreams =
                        MiruJson.decodeFromString<ActiveStreamsResponse>(
                            client.get("/api/v1/streams?serverId=$plexSid") { cookie(SESSION_COOKIE_NAME, viewerSession) }.bodyAsText(),
                        )
                    viewerUnreachableStreams.streams shouldHaveSize 0
                    viewerUnreachableStreams.serverName.shouldBeNull()

                    val unlinkedStreams =
                        MiruJson.decodeFromString<ActiveStreamsResponse>(
                            client.get("/api/v1/streams") { cookie(SESSION_COOKIE_NAME, unlinkedSession) }.bodyAsText(),
                        )
                    unlinkedStreams.streams shouldHaveSize 0
                    unlinkedStreams.serverName.shouldBeNull()

                    // Admin /api/v1/admin/servers includes details
                    val adminServers =
                        MiruJson.decodeFromString<AdminServersResponse>(
                            client.get("/api/v1/admin/servers") { cookie(SESSION_COOKIE_NAME, adminSession) }.bodyAsText(),
                        )
                    adminServers.servers shouldHaveSize 2

                    // Unified streams + ?serverId filter
                    val allStreams =
                        MiruJson.decodeFromString<ActiveStreamsResponse>(
                            client.get("/api/v1/streams") { cookie(SESSION_COOKIE_NAME, adminSession) }.bodyAsText(),
                        )
                    allStreams.streams shouldHaveSize 2
                    allStreams.streams.first { it.serverId == jfSid }.serverName shouldBe "Studio Jellyfin"
                    allStreams.streams.first { it.serverId == jfSid }.serverType shouldBe "jellyfin"

                    val jfStreams =
                        MiruJson.decodeFromString<ActiveStreamsResponse>(
                            client.get("/api/v1/streams?serverId=$jfSid") { cookie(SESSION_COOKIE_NAME, adminSession) }.bodyAsText(),
                        )
                    jfStreams.streams shouldHaveSize 1
                    jfStreams.streams[0].media.title shouldBe "Jellyfin Movie"

                    // Unified history + ?serverId filter
                    val allHistory =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client.get("/api/v1/history") { cookie(SESSION_COOKIE_NAME, adminSession) }.bodyAsText(),
                        )
                    allHistory.items shouldHaveSize 2
                    val plexHistory =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client.get("/api/v1/history?serverId=$plexSid") { cookie(SESSION_COOKIE_NAME, adminSession) }.bodyAsText(),
                        )
                    plexHistory.items shouldHaveSize 1
                    plexHistory.items[0].serverName shouldBe "Home Plex"

                    // Users + Libraries include server metadata
                    val usersResp =
                        MiruJson.decodeFromString<UsersListResponse>(
                            client.get("/api/v1/users?serverId=$jfSid") { cookie(SESSION_COOKIE_NAME, adminSession) }.bodyAsText(),
                        )
                    usersResp.users shouldHaveSize 1
                    usersResp.users[0].serverType shouldBe "jellyfin"

                    val libsResp =
                        MiruJson.decodeFromString<LibraryListResponse>(
                            client.get("/api/v1/libraries") { cookie(SESSION_COOKIE_NAME, adminSession) }.bodyAsText(),
                        )
                    libsResp.libraries shouldHaveSize 2

                    // Scoped non-admin access to Jellyfin details + artwork proxy
                    val jfDetails =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client.get("/api/v1/media/jf-m1?serverId=$jfSid") { cookie(SESSION_COOKIE_NAME, viewerSession) }.bodyAsText(),
                        )
                    jfDetails.serverId shouldBe jfSid
                    jfDetails.serverType shouldBe "jellyfin"

                    val artResp =
                        client.get("/api/v1/media/jf-m1/thumb?serverId=$jfSid") {
                            cookie(SESSION_COOKIE_NAME, viewerSession)
                        }
                    artResp.status shouldBe HttpStatusCode.OK
                    artResp.bodyAsBytes() shouldBe byteArrayOf(20, 21, 22)

                    // Viewer cannot read Plex-only artwork
                    client.get("/api/v1/media/plex-m1/thumb?serverId=$plexSid") {
                        cookie(SESSION_COOKIE_NAME, viewerSession)
                    }.status shouldBe HttpStatusCode.Forbidden

                    // Admin terminates Jellyfin stream via server-scoped route
                    client.post("/api/v1/streams/js-1/terminate?serverId=$jfSid") {
                        cookie(SESSION_COOKIE_NAME, adminSession)
                    }.status shouldBe HttpStatusCode.OK

                    // Null serverId returns both details via fallback adapters
                    val jfAuto =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client.get("/api/v1/media/jf-m1") { cookie(SESSION_COOKIE_NAME, adminSession) }.bodyAsText(),
                        )
                    jfAuto.serverName shouldBe "Studio Jellyfin"
                    jfAuto.ratingKey shouldBe "jf-m1"
                    client.get("/api/v1/users") { cookie(SESSION_COOKIE_NAME, viewerSession) }.status shouldBe HttpStatusCode.Forbidden
                    val unlinkedCheck =
                        MiruJson.decodeFromString<ActiveStreamsResponse>(
                            client.get("/api/v1/streams?serverId=$plexSid") { cookie(SESSION_COOKIE_NAME, viewerSession) }.bodyAsText(),
                        )
                    unlinkedCheck.streams shouldHaveSize 0
                    jfAuto.artUrl.shouldBeNull()

                    // Multi-server viewer linked to distinct media users on both servers sees both servers
                    h.userRepo
                        .upsert(UserRecord("u-plex-2", plexSid, "2", "bob", "Bob", createdAtMs = 1L, updatedAtMs = 1L))
                        .shouldBeRight()
                    h.userRepo
                        .upsert(UserRecord("u-jf-2", jfSid, "jf2", "bob", "Bob JF", createdAtMs = 1L, updatedAtMs = 1L))
                        .shouldBeRight()
                    h.authService
                        .createAccount(
                            "bothviewer",
                            "BothPass-123!",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-plex-2", "u-jf-2"),
                        ).shouldBeRight()
                    val bothViewerSession = h.authService.login("bothviewer", "BothPass-123!").shouldBeRight().signedToken
                    val bothViewerServers =
                        MiruJson.decodeFromString<MediaServersResponse>(
                            client.get("/api/v1/servers") { cookie(SESSION_COOKIE_NAME, bothViewerSession) }.bodyAsText(),
                        )
                    bothViewerServers.servers shouldHaveSize 2
                    bothViewerServers.servers.map { it.serverType }.toSet() shouldBe setOf("plex", "jellyfin")
                    val bothViewerStreams =
                        MiruJson.decodeFromString<ActiveStreamsResponse>(
                            client.get("/api/v1/streams") { cookie(SESSION_COOKIE_NAME, bothViewerSession) }.bodyAsText(),
                        )
                    bothViewerStreams.serverName.shouldNotBeNull() shouldContain "Home Plex"
                    bothViewerStreams.serverName.shouldNotBeNull() shouldContain "Studio Jellyfin"
                }
            } finally {
                h.close()
            }
        }

        test("registry manages start/stop, server lookup helpers, historical DB servers, and unconfigured server messages") {
            val h = createMultiServerHarness()
            try {
                val jfSid = h.jellyfinRuntime.serverIdProvider().shouldBeRight()
                h.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "hist-srv",
                            name = "Old Jellyfin",
                            serverType = "jellyfin",
                            baseUrl = "http://old-jf:8096",
                            machineId = "old-mid",
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                    ).shouldBeRight()

                val jfSnapshot =
                    ActiveStreamSnapshot(
                        sessionId = "js-live",
                        sessionKey = "js-live",
                        state = PlaybackState.PLAYING,
                        viewOffsetMs = 42_000L,
                        media =
                            StreamMedia(
                                ratingKey = "jf-m1",
                                mediaType = MediaType.MOVIE,
                                title = "Jellyfin Movie",
                                durationMs = 200_000L,
                                librarySectionId = "jf-lib1",
                            ),
                        user = StreamUser(externalId = "jf1", username = "alice"),
                        player =
                            StreamPlayer(
                                machineIdentifier = "jf-dev-1",
                                product = "Jellyfin Web",
                                location = StreamLocation.LAN,
                                isLocal = true,
                            ),
                        technical = StreamTechnicalInfo(decision = StreamDecision.TRANSCODE, isHwTranscode = true),
                    )
                h.jellyfinRuntime.sessionEngine
                    .reconcile(listOf(jfSnapshot), ReconcileTrigger.PERIODIC)
                    .shouldBeRight()
                h.registry.activeAdapters() shouldHaveSize 2
                h.registry.activeServerAdapters() shouldHaveSize 2
                h.registry.configuredBaseUrls() shouldHaveSize 2
                h.registry.serverMap().containsKey("hist-srv") shouldBe true
                h.registry.serverSummaryById(jfSid)?.name shouldBe "Studio Jellyfin"
                h.registry.serverSummaryById("hist-srv")?.name shouldBe "Old Jellyfin"
                h.registry.currentDefaultServerName() shouldBe "Home Plex · Studio Jellyfin"
                (h.registry.currentSessions().any { it.sessionKey == "js-live" }) shouldBe true
                h.registry.currentLiveTechnical().isNotEmpty() shouldBe true
                h.registry.adapterForServer(jfSid)?.serverType shouldBe "jellyfin"
                h.registry.adapterForServer("missing-id") shouldBe null

                val pub = h.statusService.listPublicServers()
                pub.servers shouldHaveSize 3
                val adm = h.statusService.listAdminServers()
                adm.servers.first { it.id == "hist-srv" }.statusMessage shouldBe
                    "Historical or unconfigured server record"

                h.registry.start()
                h.registry.stop()
            } finally {
                h.close()
            }
        }

        test("registry handles unconfigured runtimes, single-server display names, and async adapterForServer fallback") {
            val dir = Files.createTempDirectory("miru-registry-edge-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                val plexUnconfigured =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(),
                        options = PlexConfig(websocketEnabled = false).toRuntimeOptions(),
                        databaseHandle = handle,
                        mediaServerRepository = serverRepo,
                    )
                val jfUnconfigured =
                    ServerInstanceRuntime(
                        provider = JellyfinMediaServerProvider(),
                        options = JellyfinConfig(websocketEnabled = false).toRuntimeOptions(),
                        databaseHandle = handle,
                        mediaServerRepository = serverRepo,
                    )
                val emptyRegistry =
                    MediaServerRegistry(
                        runtimes = listOf(plexUnconfigured, jfUnconfigured),
                        mediaServerRepository = serverRepo,
                    )
                val emptyStatus = MediaServerStatusService(emptyRegistry, serverRepo)
                emptyRegistry.currentDefaultServerName().shouldBeNull()
                emptyRegistry.serverSummaryById(null).shouldBeNull()
                emptyRegistry.adapterForServer("   ").shouldBeNull()
                emptyStatus.listPublicServers().servers shouldHaveSize 0
                val adminEmpty = emptyStatus.listAdminServers().servers
                adminEmpty shouldHaveSize 2
                adminEmpty.first { it.serverType == "plex" }.statusMessage shouldBe "No Plex server configured"
                adminEmpty.first { it.serverType == "jellyfin" }.statusMessage shouldBe
                    "No Jellyfin server configured"

                // Single configured Jellyfin runtime whose cachedServerId is not yet warmed exercises async adapterForServer lookup
                val jfEngine = createJellyfinMockEngine()
                val jfConfig = JellyfinConfig(baseUrl = "http://jf-only.local:8096", apiKey = JF_SECRET, websocketEnabled = false)
                val jfOnly =
                    ServerInstanceRuntime(
                        provider = JellyfinMediaServerProvider(httpClientEngineFactory = { jfEngine }),
                        options = jfConfig.toRuntimeOptions(),
                        databaseHandle = handle,
                        mediaServerRepository = serverRepo,
                    )
                jfOnly.initialize().shouldBeRight() shouldBe true
                val singleRegistry = MediaServerRegistry(listOf(jfOnly), serverRepo)
                val jfSid = jfOnly.serverIdProvider().shouldBeRight()
                singleRegistry.currentDefaultServerName() shouldBe "Studio Jellyfin"
                singleRegistry.adapterForServer(jfSid)?.serverType shouldBe "jellyfin"
                singleRegistry.stop()
                emptyRegistry.stop()
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("registry reports historical Plex server as unconfigured and prefers active stored Plex row when dormant") {
            val dir = Files.createTempDirectory("miru-registry-plex-switch-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                serverRepo.upsert(
                    MediaServerRecord(
                        id = "plex-a",
                        name = "Old Plex A",
                        serverType = "plex",
                        machineId = "mach-a",
                        baseUrl = "http://plex-a.local:32400",
                        encryptedToken = null,
                        createdAtMs = 100L,
                        updatedAtMs = 300L,
                    ),
                ).shouldBeRight()
                serverRepo.upsert(
                    MediaServerRecord(
                        id = "plex-b",
                        name = "Active Plex B",
                        serverType = "plex",
                        machineId = "mach-b",
                        baseUrl = "http://plex-b.local:32400",
                        encryptedToken = "v1:iv.ct",
                        createdAtMs = 200L,
                        updatedAtMs = 200L,
                    ),
                ).shouldBeRight()

                val plexRuntime =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(),
                        options = PlexConfig(websocketEnabled = false).toRuntimeOptions(),
                        databaseHandle = handle,
                        mediaServerRepository = serverRepo,
                    )
                val registry =
                    MediaServerRegistry(
                        runtimes = listOf(plexRuntime),
                        mediaServerRepository = serverRepo,
                    )
                val statusService = MediaServerStatusService(registry, serverRepo)

                val adminBeforeStart = statusService.listAdminServers().servers
                adminBeforeStart shouldHaveSize 2
                val primaryRow = adminBeforeStart.first { it.id == "plex-b" }
                primaryRow.statusMessage shouldBe "Plex adapter is not active"
                val historicalRow = adminBeforeStart.first { it.id == "plex-a" }
                historicalRow.configured shouldBe false
                historicalRow.statusMessage shouldBe "Historical or unconfigured server record"

                val pubBeforeStart = statusService.listPublicServers().servers
                pubBeforeStart.count { it.configured } shouldBe 0

                // Fail closed for non-admin callers when userRepository is not wired
                    val viewerPrincipal =
                    app.hononeko.miru.auth.MiruPrincipal(
                        accountId = "acc-v",
                        username = "viewer",
                        email = null,
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf("u-1"),
                    )
                statusService.listPublicServersFor(viewerPrincipal).shouldBeRight().servers shouldHaveSize 0

                // serverSummaryById includes externalUrl when set on stored record
                serverRepo.updateExternalUrl("plex-b", "https://plex-b.example.com", 400L).shouldBeRight()
                val summary = registry.serverSummaryById("plex-b").shouldNotBeNull()
                summary.id shouldBe "plex-b"
                summary.name shouldBe "Active Plex B"
                summary.externalUrl shouldBe "https://plex-b.example.com"
                registry.stop()
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("ServerInstanceRuntime currentServerSummary and MediaDetailsResponse expose Jellyfin externalUrl") {
            createMultiServerHarness().use { h ->
                val plexSid = h.plexRuntime.serverIdProvider().shouldBeRight()
                val jfSid = h.jellyfinRuntime.serverIdProvider().shouldBeRight()
                h.serverRepo.updateExternalUrl(plexSid, "https://plex.example.com", 10L).shouldBeRight()
                h.serverRepo.updateExternalUrl(jfSid, "https://media.example.com/jellyfin", 10L).shouldBeRight()

                val plexSummary = h.plexRuntime.currentServerSummary().shouldNotBeNull()
                plexSummary.id shouldBe plexSid
                plexSummary.externalUrl shouldBe "https://plex.example.com"

                val jfSummary = h.jellyfinRuntime.currentServerSummary().shouldNotBeNull()
                jfSummary.id shouldBe jfSid
                jfSummary.externalUrl shouldBe "https://media.example.com/jellyfin"

                h.registry.serverSummaryById(plexSid).shouldNotBeNull().externalUrl shouldBe "https://plex.example.com"
                h.registry.serverSummaryById(jfSid).shouldNotBeNull().externalUrl shouldBe "https://media.example.com/jellyfin"

                val admin = h.authService.login("admin", "AdminPass-123!").shouldBeRight()
                val sectionChecker =
                    MediaSectionAccessChecker(
                        libraryRepository = h.libraryRepo,
                        adapterResolver = h.registry,
                    )
                val detailsService =
                    MediaDetailsService(
                        adapterResolver = h.registry,
                        playbackHistoryRepository = h.historyRepo,
                        libraryRepository = h.libraryRepo,
                        sectionAccessChecker = sectionChecker,
                        mediaServerRepository = h.serverRepo,
                    )
                testApplication {
                    application {
                        miruModule(
                            config = h.appConfig,
                            auth = AuthRouteDeps(authService = h.authService),
                            media =
                                MediaRouteDeps(
                                mediaDetailsService = detailsService,
                                mediaServerRegistry = h.registry,
                                mediaServerStatusService = h.statusService,
                                ),
                        )
                    }
                    val jfDetails =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/jf-m1?serverId=$jfSid") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.bodyAsText(),
                        )
                    jfDetails.externalUrl shouldBe
                        "https://media.example.com/jellyfin/web/#/details?id=jf-m1&serverId=jf-mid"
                }
            }
        }
    })
