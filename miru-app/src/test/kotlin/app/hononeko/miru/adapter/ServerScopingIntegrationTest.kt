package app.hononeko.miru.adapter

import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.jellyfin.toRuntimeOptions
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.toRuntimeOptions
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.adapter.jellyfin.JellyfinConfig
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.http.ActiveStreamsResponse
import app.hononeko.miru.http.MediaServersResponse
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.SharedPostgresContainer
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.MediaRouteDeps
import app.hononeko.miru.runtime.StreamingRouteDeps

class ServerScopingIntegrationTest :
    FunSpec({
        test("scopes GET /api/v1/servers and /api/v1/streams serverName to linked servers on PostgreSQL") {
            val dbConfig = SharedPostgresContainer.createDatabaseConfig("miru_server_scoping_test", maxPoolSize = 4)
            val handle = DatabaseFactory.createAndMigrate(dbConfig).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val sessionRepo = ExposedActiveSessionRepository(handle)
            val historyRepo = ExposedPlaybackHistoryRepository(handle)

            val plexEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/" ->
                            respond(
                                """{"MediaContainer":{"machineIdentifier":"pg-plex-1","friendlyName":"Home Plex","version":"1.41"}}""",
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        else -> respond("""{"MediaContainer":{"size":0}}""", HttpStatusCode.OK)
                    }
                }
            val jfEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/System/Info" ->
                            respond(
                                """{"Id":"pg-jf-1","ServerName":"Studio Jellyfin","Version":"10.10.3"}""",
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        else -> respond("[]", HttpStatusCode.OK)
                    }
                }

            val plexConfig = PlexConfig(baseUrl = "http://plex.local:32400", token = "plex-secret", websocketEnabled = false)
            val jfConfig = JellyfinConfig(baseUrl = "http://jf.local:8096", apiKey = "jf-secret", websocketEnabled = false)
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

            try {
                plexRuntime.initialize().shouldBeRight() shouldBe true
                jfRuntime.initialize().shouldBeRight() shouldBe true

                val plexSid = plexRuntime.serverIdProvider().shouldBeRight()
                val jfSid = jfRuntime.serverIdProvider().shouldBeRight()
                userRepo
                    .upsert(UserRecord("pg-u-plex", plexSid, "p-1", "alice", createdAtMs = 1L, updatedAtMs = 1L))
                    .shouldBeRight()
                userRepo
                    .upsert(UserRecord("pg-u-jf", jfSid, "j-1", "alice", createdAtMs = 1L, updatedAtMs = 1L))
                    .shouldBeRight()
                userRepo
                    .upsert(UserRecord("pg-u-plex-2", plexSid, "p-2", "bob", createdAtMs = 1L, updatedAtMs = 1L))
                    .shouldBeRight()
                userRepo
                    .upsert(UserRecord("pg-u-jf-2", jfSid, "j-2", "bob", createdAtMs = 1L, updatedAtMs = 1L))
                    .shouldBeRight()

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
                val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = "pg-server-scoping-session-secret-32!")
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
                authService
                    .createAccount("jfviewer", "ViewerPass-123!", role = MiruRole.USER, linkedMediaUserIds = setOf("pg-u-jf"))
                    .shouldBeRight()
                authService
                    .createAccount(
                        "bothviewer",
                        "BothPass-123!",
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf("pg-u-plex-2", "pg-u-jf-2"),
                    ).shouldBeRight()
                authService
                    .createAccount("unlinked", "UnlinkedPass-123!", role = MiruRole.USER, linkedMediaUserIds = emptySet())
                    .shouldBeRight()

                val adminCookie = authService.login("admin", "AdminPass-123!").shouldBeRight().signedToken
                val jfViewerCookie = authService.login("jfviewer", "ViewerPass-123!").shouldBeRight().signedToken
                val bothCookie = authService.login("bothviewer", "BothPass-123!").shouldBeRight().signedToken
                val unlinkedCookie = authService.login("unlinked", "UnlinkedPass-123!").shouldBeRight().signedToken

                val streamsUsers =
                    StreamsAndUsersService(
                        activeSessionRepository = sessionRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = historyRepo,
                        liveTechnicalProvider = { registry.currentLiveTechnical() },
                        serverNameProvider = { registry.currentDefaultServerName() },
                        mediaServerRepository = serverRepo,
                    )
                val appConfig =
                    AppConfig(
                        server = ServerConfig(host = "127.0.0.1", port = 8080),
                        database = dbConfig,
                        session = SessionConfig(),
                        auth = authConfig,
                    )

                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            auth = AuthRouteDeps(authService = authService),
                            media =
                                MediaRouteDeps(
                                mediaServerRegistry = registry,
                                mediaServerStatusService = statusService,
                                ),
                            streaming = StreamingRouteDeps(streamsAndUsersService = streamsUsers),
                        )
                    }

                    val adminServers =
                        MiruJson.decodeFromString<MediaServersResponse>(
                            client.get("/api/v1/servers") { cookie(SESSION_COOKIE_NAME, adminCookie) }.bodyAsText(),
                        )
                    adminServers.servers shouldHaveSize 2

                    val jfBody = client.get("/api/v1/servers") { cookie(SESSION_COOKIE_NAME, jfViewerCookie) }.bodyAsText()
                    jfBody shouldNotContain "Home Plex"
                    val jfServers = MiruJson.decodeFromString<MediaServersResponse>(jfBody)
                    jfServers.servers shouldHaveSize 1
                    jfServers.servers.single().id shouldBe jfSid
                    jfServers.servers.single().name shouldBe "Studio Jellyfin"

                    val jfStreams =
                        MiruJson.decodeFromString<ActiveStreamsResponse>(
                            client.get("/api/v1/streams") { cookie(SESSION_COOKIE_NAME, jfViewerCookie) }.bodyAsText(),
                        )
                    jfStreams.serverName shouldBe "Studio Jellyfin"

                    val jfForbiddenServerStreams =
                        MiruJson.decodeFromString<ActiveStreamsResponse>(
                            client.get("/api/v1/streams?serverId=$plexSid") { cookie(SESSION_COOKIE_NAME, jfViewerCookie) }.bodyAsText(),
                        )
                    jfForbiddenServerStreams.streams.shouldBeEmpty()
                    jfForbiddenServerStreams.serverName.shouldBeNull()

                    val bothServers =
                        MiruJson.decodeFromString<MediaServersResponse>(
                            client.get("/api/v1/servers") { cookie(SESSION_COOKIE_NAME, bothCookie) }.bodyAsText(),
                        )
                    bothServers.servers shouldHaveSize 2

                    val unlinkedServers =
                        MiruJson.decodeFromString<MediaServersResponse>(
                            client.get("/api/v1/servers") { cookie(SESSION_COOKIE_NAME, unlinkedCookie) }.bodyAsText(),
                        )
                    unlinkedServers.servers.shouldBeEmpty()

                    val unlinkedStreams =
                        MiruJson.decodeFromString<ActiveStreamsResponse>(
                            client.get("/api/v1/streams") { cookie(SESSION_COOKIE_NAME, unlinkedCookie) }.bodyAsText(),
                        )
                    unlinkedStreams.serverName.shouldBeNull()
                }
                registry.stop()
            } finally {
                handle.close()
            }
        }
    })
