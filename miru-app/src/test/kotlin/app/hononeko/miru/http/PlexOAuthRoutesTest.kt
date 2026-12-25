package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.runtime.ServerRuntimeFactory
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.PlexOAuthClient
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.artwork.runtime.ArtworkProxyService
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.runtime.createAvatarHttpClient
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.mediaServerSecretDecryptor
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.DeclaredMediaServerConfig
import app.hononeko.miru.config.MediaServersConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.service.MediaServerOnboardingService
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.service.PlexOAuthService
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.MediaRouteDeps

private const val SESSION_SECRET = "plex-oauth-routes-session-secret-32-chars"
private const val ENCRYPTION_KEY = "plex-oauth-routes-encryption-key-32chars"
private const val RAW_ACCOUNT_TOKEN = "raw-plex-account-oauth-token-secret"
private const val RAW_SERVER_TOKEN = "raw-plex-server-access-token-secret"
private const val MOCK_SERVER_URL = "http://192.168.1.50:32400"

private class OAuthTestHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val serverRepo: ExposedMediaServerRepository,
    val exclusionRepo: ExposedLibraryExclusionRepository,
    val userRepo: ExposedUserRepository,
    val authService: AuthService,
    val registry: MediaServerRegistry,
    val statusService: MediaServerStatusService,
    val onboardingService: MediaServerOnboardingService,
    val oauthService: PlexOAuthService,
    val artworkProxyService: ArtworkProxyService,
    val appConfig: AppConfig,
) : AutoCloseable {
    override fun close() {
        runCatching { kotlinx.coroutines.runBlocking { registry.stop() } }.fold(onSuccess = {}, onFailure = {})
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createPlexServerMockEngine(
    expectedTokenByHost: Map<String, String> = mapOf("192.168.1.50:32400" to RAW_SERVER_TOKEN),
    machineIdByHost: Map<String, String> = mapOf("192.168.1.50:32400" to "mach-plex-1"),
    friendlyNameByHost: Map<String, String> = mapOf("192.168.1.50:32400" to "Living Room Plex"),
    plexServerReachable: () -> Boolean,
): MockEngine {
    val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
    return MockEngine { req ->
        if (!plexServerReachable()) {
            respond("Unavailable", HttpStatusCode.ServiceUnavailable)
        } else {
            val host = "${req.url.host}:${req.url.port}"
            val machineId = machineIdByHost[host] ?: "mach-plex-1"
            val friendlyName = friendlyNameByHost[host] ?: "Living Room Plex"
            when (req.url.encodedPath) {
                "/" -> {
                    expectedTokenByHost[host]?.let { expected ->
                        req.headers["X-Plex-Token"] shouldBe expected
                    }
                    respond(
                        content =
                            """
                            {
                              "MediaContainer": {
                                "machineIdentifier": "$machineId",
                                "friendlyName": "$friendlyName",
                                "version": "1.41.0",
                                "platform": "Linux"
                              }
                            }
                            """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders,
                    )
                }
                "/status/sessions" ->
                    respond(
                        content = """{"MediaContainer":{"size":0,"Metadata":[]}}""",
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders,
                    )
                "/library/sections" ->
                    respond(
                        content =
                            """
                            {
                              "MediaContainer": {
                                "Directory": [
                                  {"key":"1","title":"Movies","type":"movie"},
                                  {"key":"2","title":"TV Shows","type":"show"},
                                  {"key":"3","title":"Test Empty","type":"photo"}
                                ]
                              }
                            }
                            """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders,
                    )
                "/library/sections/1/all" ->
                    respond(
                        content = """{"MediaContainer":{"totalSize":42,"size":0}}""",
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders,
                    )
                "/library/sections/2/all" ->
                    respond(
                        content = """{"MediaContainer":{"totalSize":12,"size":0}}""",
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders,
                    )
                "/library/sections/3/all" ->
                    respond(
                        content = """{"MediaContainer":{"totalSize":0,"size":0}}""",
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders,
                    )
                else -> respond("Not found", HttpStatusCode.NotFound)
            }
        }
    }
}

private fun createPlexTvMockEngine(pinAuthorized: () -> Boolean): MockEngine {
    val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
    return MockEngine { req ->
        when (req.url.encodedPath) {
            "/api/v2/pins" ->
                respond(
                    content = """{"id":1001,"code":"PINCODE1","expiresIn":900}""",
                    status = HttpStatusCode.Created,
                    headers = jsonHeaders,
                )
            "/api/v2/pins/1001" -> {
                val tokJson = if (pinAuthorized()) """"$RAW_ACCOUNT_TOKEN"""" else "null"
                respond(
                    content = """{"id":1001,"code":"PINCODE1","expiresIn":890,"authToken":$tokJson}""",
                    status = HttpStatusCode.OK,
                    headers = jsonHeaders,
                )
            }
            "/api/v2/resources" ->
                respond(
                    content =
                        """
                        [
                          {
                            "name": "Living Room Plex",
                            "productVersion": "1.41.0",
                            "platform": "Linux",
                            "clientIdentifier": "mach-plex-1",
                            "provides": "server",
                            "owned": 1,
                            "presence": 1,
                            "accessToken": "$RAW_SERVER_TOKEN",
                            "connections": [
                              {"protocol":"http","uri":"$MOCK_SERVER_URL","local":1,"relay":0,"IPv6":0},
                              {"protocol":"https","uri":"https://plex.example.com:32400","local":0,"relay":0,"IPv6":0}
                            ]
                          }
                        ]
                        """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = jsonHeaders,
                )
            else -> respond("Not found", HttpStatusCode.NotFound)
        }
    }
}

private fun createOAuthHarness(
    mediaServersConfig: MediaServersConfig = MediaServersConfig(websocketEnabled = false),
    encryptionKey: String? = ENCRYPTION_KEY,
    pinAuthorized: () -> Boolean = { true },
    plexServerReachable: () -> Boolean = { true },
    expectedTokenByHost: Map<String, String> = mapOf("192.168.1.50:32400" to RAW_SERVER_TOKEN),
    machineIdByHost: Map<String, String> = mapOf("192.168.1.50:32400" to "mach-plex-1"),
    friendlyNameByHost: Map<String, String> = mapOf("192.168.1.50:32400" to "Living Room Plex"),
): OAuthTestHarness {
    val dir = Files.createTempDirectory("miru-plex-oauth-test-")
    val dbPath = dir.resolve("miru-oauth.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val nowMs = AtomicLong(1_700_000_000_000L)
    val serverRepo = ExposedMediaServerRepository(handle)
    val exclusionRepo = ExposedLibraryExclusionRepository(handle)
    val userRepo = ExposedUserRepository(handle)
    val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = SESSION_SECRET)
    val authService =
        AuthService(
            accountRepository = ExposedAuthAccountRepository(handle),
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = userRepo,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = authConfig,
            clock = { nowMs.get() },
        )
    val plexServerEngine =
        createPlexServerMockEngine(
            expectedTokenByHost = expectedTokenByHost,
            machineIdByHost = machineIdByHost,
            friendlyNameByHost = friendlyNameByHost,
            plexServerReachable = plexServerReachable,
        )
    val plexTvEngine = createPlexTvMockEngine(pinAuthorized)

    val secretDecryptor = mediaServerSecretDecryptor(encryptionKey)
    val plexProvider = PlexMediaServerProvider(httpClientEngineFactory = { plexServerEngine })
    val registry =
        MediaServerRegistry(
            mediaServerRepository = serverRepo,
            providers = mapOf(plexProvider.serverType to plexProvider),
            mediaServersConfig = mediaServersConfig,
            runtimeFactory =
                ServerRuntimeFactory { provider, runtimeKey, options, targetServerId, onServerIdResolved ->
                    ServerInstanceRuntime(
                        provider = provider,
                        options = options,
                        databaseHandle = handle,
                        sessionConfig = SessionConfig(),
                        mediaServerRepository = serverRepo,
                        secretDecryptor = secretDecryptor,
                        clock = { nowMs.get() },
                        targetServerId = targetServerId,
                        runtimeKey = runtimeKey,
                        onServerIdResolved = onServerIdResolved,
                    )
                },
        )
    val statusService =
        MediaServerStatusService(
            mediaServerRegistry = registry,
            mediaServerRepository = serverRepo,
            userRepository = userRepo,
            encryptionKey = encryptionKey,
        )
    val onboardingService =
        MediaServerOnboardingService(
            mediaServerRegistry = registry,
            mediaServerRepository = serverRepo,
            encryptionKey = encryptionKey,
            libraryExclusionRepository = exclusionRepo,
            clock = { nowMs.get() },
            dnsResolver = DnsResolver { listOf(InetAddress.getByName("192.168.1.50")) },
        )
    val oauthClient =
        PlexOAuthClient(
            httpClient = createPlexHttpClient(engine = plexTvEngine),
            clock = { nowMs.get() },
        )
    val oauthService =
        PlexOAuthService(
            oauthClient = oauthClient,
            onboarding = onboardingService,
            clock = { nowMs.get() },
            dnsResolver = DnsResolver { listOf(InetAddress.getByName("192.168.1.50")) },
        )
    val artworkProxyService =
        ArtworkProxyService(
            adapterResolver = registry,
            userRepository = userRepo,
            externalAvatarClient = createAvatarHttpClient(engine = MockEngine { respond(ByteArray(0), HttpStatusCode.NotFound) }),
            dnsResolver = DnsResolver { listOf(InetAddress.getByName("93.184.216.34")) },
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(dbPath),
            mediaServers = mediaServersConfig,
            session = SessionConfig(),
            auth = authConfig,
            security = SecurityConfig(encryptionKey = encryptionKey),
        )
    return OAuthTestHarness(
        tempDir = dir,
        dbHandle = handle,
        serverRepo = serverRepo,
        exclusionRepo = exclusionRepo,
        userRepo = userRepo,
        authService = authService,
        registry = registry,
        statusService = statusService,
        onboardingService = onboardingService,
        oauthService = oauthService,
        artworkProxyService = artworkProxyService,
        appConfig = appConfig,
    )
}

private suspend fun seedKeys(harness: OAuthTestHarness): Pair<String, String> {
    val admin = harness.authService.setupInitialAdmin("admin", "Admin-password-1234").shouldBeRight()
    val adminKey =
        harness.authService
            .createApiKey(accountId = admin.principal.accountId, name = "admin-key", role = MiruRole.ADMIN)
            .shouldBeRight()
            .rawKey
    val userAcc =
        harness.authService
            .createAccount(username = "viewer", password = "Viewer-password-1234", role = MiruRole.USER)
            .shouldBeRight()
    val userKey =
        harness.authService
            .createApiKey(accountId = userAcc.account.id, name = "user-key", role = MiruRole.USER)
            .shouldBeRight()
            .rawKey
    return adminKey to userKey
}

private fun ApplicationTestBuilder.setupApp(harness: OAuthTestHarness) {
    application {
        miruModule(
            config = harness.appConfig,
            auth = AuthRouteDeps(authService = harness.authService),
            media =
                MediaRouteDeps(
                artworkProxyService = harness.artworkProxyService,
                plexOAuthService = harness.oauthService,
                mediaServerRegistry = harness.registry,
                mediaServerStatusService = harness.statusService,
                mediaServerOnboardingService = harness.onboardingService,
                ),
        )
    }
}

class PlexOAuthRoutesTest :
    FunSpec({
        test("enforces ADMIN RBAC on all /api/v1/admin/plex/* endpoints and removed singleton status returns 404") {
            createOAuthHarness().use { harness ->
                val (adminKey, userKey) = seedKeys(harness)
                testApplication {
                    setupApp(harness)

                    client.post("/api/v1/admin/plex/oauth/start").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/admin/plex/status") { header("X-Api-Key", adminKey) }.status shouldBe HttpStatusCode.NotFound

                    client
                        .post("/api/v1/admin/plex/oauth/start") { header("X-Api-Key", userKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/admin/plex/oauth/poll/1001") { header("X-Api-Key", userKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/admin/plex/oauth/servers") { header("X-Api-Key", userKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .post("/api/v1/admin/plex/oauth/select") {
                            header("X-Api-Key", userKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"machineId":"m1","connectionUri":"http://plex.local:32400"}""")
                        }.status shouldBe HttpStatusCode.Forbidden
                }
            }
        }

        test("completes full PIN OAuth flow, encrypts token at rest, activates runtime, and never leaks raw tokens") {
            var authorized = false
            createOAuthHarness(pinAuthorized = { authorized }).use { harness ->
                val (adminKey, _) = seedKeys(harness)
                testApplication {
                    setupApp(harness)

                    // Initial /api/v1/admin/servers has no configured servers
                    val initialResp =
                        client.get("/api/v1/admin/servers") { header("X-Api-Key", adminKey) }
                    initialResp.status shouldBe HttpStatusCode.OK
                    val initialStatus = MiruJson.decodeFromString<AdminServersResponse>(initialResp.bodyAsText())
                    initialStatus.servers shouldHaveSize 0
                    initialStatus.activeCount shouldBe 0
                    initialStatus.encryptionKeyConfigured shouldBe true

                    // Start PIN
                    val startResp =
                        client.post("/api/v1/admin/plex/oauth/start") { header("X-Api-Key", adminKey) }
                    startResp.status shouldBe HttpStatusCode.OK
                    val startBody = startResp.bodyAsText()
                    startBody shouldNotContain RAW_ACCOUNT_TOKEN
                    startBody shouldNotContain RAW_SERVER_TOKEN
                    val started = MiruJson.decodeFromString<PlexOAuthStartResponse>(startBody)
                    started.pinId shouldBe 1001L

                    // Poll while pending
                    val pendingResp =
                        client.get("/api/v1/admin/plex/oauth/poll/${started.pinId}") { header("X-Api-Key", adminKey) }
                    pendingResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<PlexOAuthPollResponse>(pendingResp.bodyAsText()).status shouldBe
                        PlexOAuthPinStatus.PENDING

                    // Discover before authorization -> 409 Conflict
                    client
                        .get("/api/v1/admin/plex/oauth/servers?pinId=${started.pinId}") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.Conflict

                    // User authorizes on app.plex.tv
                    authorized = true
                    val authResp =
                        client.get("/api/v1/admin/plex/oauth/poll/${started.pinId}") { header("X-Api-Key", adminKey) }
                    authResp.status shouldBe HttpStatusCode.OK
                    val authBody = authResp.bodyAsText()
                    authBody shouldNotContain RAW_ACCOUNT_TOKEN
                    MiruJson.decodeFromString<PlexOAuthPollResponse>(authBody).status shouldBe PlexOAuthPinStatus.AUTHORIZED

                    // Discover servers (no tokens in response)
                    val serversResp =
                        client.get("/api/v1/admin/plex/oauth/servers?pinId=${started.pinId}") { header("X-Api-Key", adminKey) }
                    serversResp.status shouldBe HttpStatusCode.OK
                    val serversBody = serversResp.bodyAsText()
                    serversBody shouldNotContain RAW_ACCOUNT_TOKEN
                    serversBody shouldNotContain RAW_SERVER_TOKEN
                    val discovered = MiruJson.decodeFromString<PlexDiscoveredServersResponse>(serversBody)
                    discovered.servers shouldHaveSize 1
                    discovered.servers.single().machineId shouldBe "mach-plex-1"

                    // Select server & activate dynamic runtime
                    val selectResp =
                        client.post("/api/v1/admin/plex/oauth/select") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    PlexSelectServerRequest(
                                        pinId = started.pinId,
                                        machineId = "mach-plex-1",
                                        connectionUri = MOCK_SERVER_URL,
                                    ),
                                ),
                            )
                        }
                    selectResp.status shouldBe HttpStatusCode.OK
                    val selectBody = selectResp.bodyAsText()
                    selectBody shouldNotContain RAW_ACCOUNT_TOKEN
                    selectBody shouldNotContain RAW_SERVER_TOKEN
                    val selected = MiruJson.decodeFromString<PlexSelectServerResponse>(selectBody)
                    selected.saved shouldBe true
                    selected.hotReloaded shouldBe true
                    selected.credentialSource shouldBe CredentialSource.STORED_ENCRYPTED
                    selected.baseUrl shouldBe MOCK_SERVER_URL
                    selected.serverId.shouldNotBeNull()
                    selected.slug shouldBe "living-room-plex"

                    // Verify DB has encrypted token + clientIdentifier
                    val dbServer = harness.serverRepo.findByMachineId("mach-plex-1").shouldBeRight().shouldNotBeNull()
                    val encToken = dbServer.encryptedToken.shouldNotBeNull()
                    encToken shouldStartWith "v2:"
                    encToken shouldNotContain RAW_SERVER_TOKEN
                    CredentialCrypto
                        .decrypt(encToken, ENCRYPTION_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "mach-plex-1")
                        .shouldBeRight() shouldBe RAW_SERVER_TOKEN
                    dbServer.clientIdentifier.shouldNotBeNull()
                    dbServer.toString() shouldNotContain encToken

                    // Verify dynamic runtime is active and /api/v1/admin/servers reports reachable
                    val activeRuntime = harness.registry.runtimeForServerId(dbServer.id).shouldNotBeNull()
                    activeRuntime.isConfigured() shouldBe true
                    activeRuntime.currentBaseUrl() shouldBe MOCK_SERVER_URL

                    val finalStatusResp =
                        client.get("/api/v1/admin/servers") { header("X-Api-Key", adminKey) }
                    finalStatusResp.status shouldBe HttpStatusCode.OK
                    val finalStatus = MiruJson.decodeFromString<AdminServersResponse>(finalStatusResp.bodyAsText())
                    finalStatus.activeCount shouldBe 1
                    val srvDto = finalStatus.servers.single()
                    srvDto.configured shouldBe true
                    srvDto.credentialSource shouldBe CredentialSource.STORED_ENCRYPTED
                    srvDto.envManaged shouldBe false
                    srvDto.reachable shouldBe true
                    srvDto.name shouldBe "Living Room Plex"
                    srvDto.baseUrl shouldBe MOCK_SERVER_URL
                }
            }
        }

        test("rejects selectServer with 400 ProblemDetails when MIRU_ENCRYPTION_KEY is missing") {
            createOAuthHarness(encryptionKey = null).use { harness ->
                val (adminKey, _) = seedKeys(harness)
                testApplication {
                    setupApp(harness)

                    val start =
                        MiruJson.decodeFromString<PlexOAuthStartResponse>(
                            client.post("/api/v1/admin/plex/oauth/start") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    client.get("/api/v1/admin/plex/oauth/poll/${start.pinId}") { header("X-Api-Key", adminKey) }

                    val selectResp =
                        client.post("/api/v1/admin/plex/oauth/select") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    PlexSelectServerRequest(
                                        pinId = start.pinId,
                                        machineId = "mach-plex-1",
                                        connectionUri = MOCK_SERVER_URL,
                                    ),
                                ),
                            )
                        }
                    selectResp.status shouldBe HttpStatusCode.BadRequest
                    val problem = MiruJson.decodeFromString<ProblemDetails>(selectResp.bodyAsText())
                    problem.status shouldBe 400
                    harness.serverRepo.findAll().shouldBeRight() shouldHaveSize 0
                }
            }
        }

        test("rejects OAuth select with 409 Conflict when target server is env-managed via MEDIA_SERVER_<KEY>_*") {
            val envConfig =
                MediaServersConfig(
                    websocketEnabled = false,
                    servers =
                        listOf(
                            DeclaredMediaServerConfig(
                                key = "HOME",
                                serverType = "plex",
                                baseUrl = "http://env-plex.local:32400",
                                token = "env-override-token",
                            ),
                        ),
                )
            createOAuthHarness(
                mediaServersConfig = envConfig,
                expectedTokenByHost = mapOf("env-plex.local:32400" to "env-override-token"),
                machineIdByHost = mapOf("env-plex.local:32400" to "mach-plex-1"),
                friendlyNameByHost = mapOf("env-plex.local:32400" to "Living Room Plex"),
            ).use { harness ->
                harness.registry.bootConfiguredServers()
                val (adminKey, _) = seedKeys(harness)
                testApplication {
                    setupApp(harness)

                    val adminServers =
                        MiruJson.decodeFromString<AdminServersResponse>(
                            client.get("/api/v1/admin/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    val envServer = adminServers.servers.single()
                    envServer.credentialSource shouldBe CredentialSource.ENV_OVERRIDE
                    envServer.envManaged shouldBe true
                    envServer.envKey shouldBe "HOME"
                    envServer.reachable shouldBe true
                    envServer.baseUrl shouldBe "http://env-plex.local:32400"

                    val start =
                        MiruJson.decodeFromString<PlexOAuthStartResponse>(
                            client.post("/api/v1/admin/plex/oauth/start") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    client.get("/api/v1/admin/plex/oauth/poll/${start.pinId}") { header("X-Api-Key", adminKey) }

                    val selectResp =
                        client.post("/api/v1/admin/plex/oauth/select") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    PlexSelectServerRequest(
                                        pinId = start.pinId,
                                        machineId = "mach-plex-1",
                                        connectionUri = MOCK_SERVER_URL,
                                    ),
                                ),
                            )
                        }
                    selectResp.status shouldBe HttpStatusCode.Conflict
                    val problem = MiruJson.decodeFromString<ProblemDetails>(selectResp.bodyAsText())
                    problem.detail shouldContain "MEDIA_SERVER_HOME_*"
                }
            }
        }

        test("handles invalid pinIds, expired or unready PINs, and select validation") {
            var pinStatus = "pending"
            createOAuthHarness(
                pinAuthorized = { pinStatus == "authorized" },
                plexServerReachable = { false },
            ).use { harness ->
                val (adminKey, _) = seedKeys(harness)
                val nowMs = AtomicLong(1_700_000_000_000L)
                val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                val edgeTvEngine =
                    MockEngine { req ->
                        when (req.url.encodedPath) {
                            "/api/v2/pins" ->
                                respond("""{"id":2002,"code":"EDGEPIN","expiresIn":60}""", HttpStatusCode.Created, jsonHeaders)
                            "/api/v2/pins/2002" ->
                                when (pinStatus) {
                                    "expired" -> respond("Missing", HttpStatusCode.NotFound)
                                    "authorized" ->
                                        respond(
                                            """{"id":2002,"code":"EDGEPIN","expiresIn":60,"authToken":"$RAW_ACCOUNT_TOKEN"}""",
                                            HttpStatusCode.OK,
                                            jsonHeaders,
                                        )
                                    else ->
                                        respond(
                                            """{"id":2002,"code":"EDGEPIN","expiresIn":60,"authToken":null}""",
                                            HttpStatusCode.OK,
                                            jsonHeaders,
                                        )
                                }
                            "/api/v2/resources" ->
                                respond(
                                    """[{"name":"Plex 2","clientIdentifier":"mach-2","provides":"server","connections":[]}]""",
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )
                            "/identity" ->
                                respond(
                                    """{"MediaContainer":{"machineIdentifier":"mach-2"}}""",
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )
                            else -> respond("Not found", HttpStatusCode.NotFound)
                        }
                    }
                val edgeOAuth =
                    PlexOAuthService(
                        oauthClient = PlexOAuthClient(httpClient = createPlexHttpClient(edgeTvEngine), clock = { nowMs.get() }),
                        onboarding = harness.onboardingService,
                        clock = { nowMs.get() },
                        dnsResolver = DnsResolver { listOf(InetAddress.getByName("192.168.1.50")) },
                    )
                val corsConfig =
                    harness.appConfig.copy(
                        server =
                            ServerConfig(
                                host = "127.0.0.1",
                                port = 8080,
                                corsAllowedOrigins = listOf("https://miru.example.com", "http://localhost:5173", "https://app.local"),
                            ),
                    )

                testApplication {
                    application {
                        miruModule(
                            config = corsConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            media = MediaRouteDeps(plexOAuthService = edgeOAuth),
                        )
                    }

                    client.get("/api/v1/admin/plex/oauth/poll/abc") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.BadRequest
                    client.get("/api/v1/admin/plex/oauth/poll/99999") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.NotFound
                    client.get("/api/v1/admin/plex/oauth/servers?pinId=0") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.BadRequest
                    client.get("/api/v1/admin/plex/oauth/servers") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.BadRequest

                    // A PIN ID is a positive 64-bit integer: the smallest and largest are only unknown, one past them invalid
                    for (pinId in listOf("1", "${Long.MAX_VALUE}")) {
                        client.get("/api/v1/admin/plex/oauth/poll/$pinId") { header("X-Api-Key", adminKey) }
                            .shouldBeProblem(status = HttpStatusCode.NotFound)
                    }
                    for (pinId in listOf("0", "-1", "9223372036854775808", "1.5")) {
                        client.get("/api/v1/admin/plex/oauth/poll/$pinId") { header("X-Api-Key", adminKey) }
                            .shouldBeProblem(field = "pinId")
                        client.get("/api/v1/admin/plex/oauth/servers?pinId=$pinId") { header("X-Api-Key", adminKey) }
                            .shouldBeProblem(field = "pinId")
                    }

                    val start =
                        MiruJson.decodeFromString<PlexOAuthStartResponse>(
                            client.post("/api/v1/admin/plex/oauth/start") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    client.get("/api/v1/admin/plex/oauth/servers?pinId=${start.pinId}") {
                        header("X-Api-Key", adminKey)
                    }.status shouldBe HttpStatusCode.Conflict

                    client.post("/api/v1/admin/plex/oauth/select") {
                        header("X-Api-Key", adminKey)
                        contentType(ContentType.Application.Json)
                        setBody("""{"pinId":${start.pinId},"machineId":"","connectionUri":"ftp://bad"}""")
                    }.status shouldBe HttpStatusCode.BadRequest

                    pinStatus = "authorized"
                    client.get("/api/v1/admin/plex/oauth/poll/${start.pinId}") {
                        header("X-Api-Key", adminKey)
                    }.status shouldBe HttpStatusCode.OK
                    // Cached AUTHORIZED re-poll
                    MiruJson.decodeFromString<PlexOAuthPollResponse>(
                        client.get("/api/v1/admin/plex/oauth/poll/${start.pinId}") {
                            header("X-Api-Key", adminKey)
                        }.bodyAsText(),
                    ).status shouldBe PlexOAuthPinStatus.AUTHORIZED
                    // Missing pinId is rejected on both /servers and /select (no cross-session fallback)
                    client
                        .get("/api/v1/admin/plex/oauth/servers") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(field = "pinId")

                    client
                        .post("/api/v1/admin/plex/oauth/select") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"machineId":"mach-2","connectionUri":"http://plex2.local:32400"}""")
                        }.shouldBeProblem(field = "pinId")

                    client.post("/api/v1/admin/plex/oauth/select") {
                        header("X-Api-Key", adminKey)
                        contentType(ContentType.Application.Json)
                        setBody("""{"pinId":${start.pinId},"machineId":"missing-mach","connectionUri":"http://plex2.local:32400"}""")
                    }.status shouldBe HttpStatusCode.NotFound

                    client.post("/api/v1/admin/plex/oauth/select") {
                        header("X-Api-Key", adminKey)
                        contentType(ContentType.Application.Json)
                        setBody("""{"pinId":${start.pinId},"machineId":"mach-2","connectionUri":"http://plex2.local:32400"}""")
                    }.status shouldBe HttpStatusCode.OK

                    pinStatus = "expired"
                    val expStart =
                        MiruJson.decodeFromString<PlexOAuthStartResponse>(
                            client.post("/api/v1/admin/plex/oauth/start") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    MiruJson.decodeFromString<PlexOAuthPollResponse>(
                        client.get("/api/v1/admin/plex/oauth/poll/${expStart.pinId}") {
                            header("X-Api-Key", adminKey)
                        }.bodyAsText(),
                    ).status shouldBe PlexOAuthPinStatus.EXPIRED
                    client.get("/api/v1/admin/plex/oauth/servers?pinId=${expStart.pinId}") {
                        header("X-Api-Key", adminKey)
                    }.status shouldBe HttpStatusCode.Conflict
                }
            }
        }

        test("reports unreachable status on /api/v1/admin/servers for stored server when upstream is down") {
            createOAuthHarness(plexServerReachable = { false }).use { harness ->
                val (adminKey, _) = seedKeys(harness)
                val encrypted =
                    CredentialCrypto
                        .encrypt(RAW_SERVER_TOKEN, ENCRYPTION_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "mach-status")
                        .shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-status",
                            name = "Stored Plex",
                            serverType = "plex",
                            machineId = "mach-status",
                            baseUrl = MOCK_SERVER_URL,
                            encryptedToken = encrypted,
                            clientIdentifier = "cid-status",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                testApplication {
                    setupApp(harness)
                    harness.registry.bootConfiguredServers()
                    val body = client.get("/api/v1/admin/servers") { header("X-Api-Key", adminKey) }.bodyAsText()
                    val adminServers = MiruJson.decodeFromString<AdminServersResponse>(body)
                    val srv = adminServers.servers.single()
                    srv.configured shouldBe true
                    srv.reachable shouldBe false
                    srv.credentialSource shouldBe CredentialSource.STORED_ENCRYPTED
                }
            }
        }

        test("connecting a second Plex server via OAuth keeps BOTH servers active concurrently and survives restart") {
            val dir = Files.createTempDirectory("miru-plex-multi-oauth-test-")
            val dbPath = dir.resolve("multi-oauth.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val nowMs = AtomicLong(1_700_000_000_000L)
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val libraryRepo = ExposedLibraryRepository(handle)
            val historyRepo = ExposedPlaybackHistoryRepository(handle)
            val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = SESSION_SECRET)
            val authService =
                AuthService(
                    accountRepository = ExposedAuthAccountRepository(handle),
                    sessionRepository = ExposedAuthSessionRepository(handle),
                    apiKeyRepository = ExposedApiKeyRepository(handle),
                    userRepository = userRepo,
                    passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                    authConfig = authConfig,
                    clock = { nowMs.get() },
                )

            val tokenA = "tok-server-a-secret"
            val tokenB = "tok-server-b-secret"
            val urlA = "http://192.168.1.50:32400"
            val urlB = "http://192.168.1.60:32400"
            val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

            val plexServerEngine =
                MockEngine { req ->
                    val host = "${req.url.host}:${req.url.port}"
                    when {
                        req.url.encodedPath == "/" && host == "192.168.1.50:32400" -> {
                            req.headers["X-Plex-Token"] shouldBe tokenA
                            respond(
                                """{"MediaContainer":{"machineIdentifier":"mach-plex-a","friendlyName":"Plex Alpha","version":"1.41"}}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        }
                        req.url.encodedPath == "/" && host == "192.168.1.60:32400" -> {
                            req.headers["X-Plex-Token"] shouldBe tokenB
                            respond(
                                """{"MediaContainer":{"machineIdentifier":"mach-plex-b","friendlyName":"Plex Beta","version":"1.42"}}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        }
                        req.url.encodedPath == "/status/sessions" ->
                            respond("""{"MediaContainer":{"size":0,"Metadata":[]}}""", HttpStatusCode.OK, jsonHeaders)
                        else -> respond("Not found", HttpStatusCode.NotFound)
                    }
                }

            var pinSeq = 3000L
            val plexTvEngine =
                MockEngine { req ->
                    when {
                        req.url.encodedPath == "/api/v2/pins" -> {
                            pinSeq += 1
                            respond("""{"id":$pinSeq,"code":"CODE$pinSeq","expiresIn":900}""", HttpStatusCode.Created, jsonHeaders)
                        }
                        req.url.encodedPath.startsWith("/api/v2/pins/") -> {
                            val id = req.url.encodedPath.substringAfterLast("/").toLong()
                            respond(
                                """{"id":$id,"code":"CODE$id","expiresIn":890,"authToken":"$RAW_ACCOUNT_TOKEN"}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        }
                        req.url.encodedPath == "/api/v2/resources" ->
                            respond(
                                """
                                [
                                  {
                                    "name": "Plex Alpha",
                                    "productVersion": "1.41.0",
                                    "platform": "Linux",
                                    "clientIdentifier": "mach-plex-a",
                                    "provides": "server",
                                    "owned": 1,
                                    "presence": 1,
                                    "accessToken": "$tokenA",
                                    "connections": [{"protocol":"http","uri":"$urlA","local":1,"relay":0,"IPv6":0}]
                                  },
                                  {
                                    "name": "Plex Beta",
                                    "productVersion": "1.42.0",
                                    "platform": "Linux",
                                    "clientIdentifier": "mach-plex-b",
                                    "provides": "server",
                                    "owned": 1,
                                    "presence": 1,
                                    "accessToken": "$tokenB",
                                    "connections": [{"protocol":"http","uri":"$urlB","local":1,"relay":0,"IPv6":0}]
                                  }
                                ]
                                """.trimIndent(),
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        else -> respond("Not found", HttpStatusCode.NotFound)
                    }
                }

            val mediaServersConfig = MediaServersConfig(websocketEnabled = false)
            val multiDecryptor = mediaServerSecretDecryptor(ENCRYPTION_KEY)
            val multiPlexProvider = PlexMediaServerProvider(httpClientEngineFactory = { plexServerEngine })
            val multiRuntimeFactory =
                ServerRuntimeFactory { provider, runtimeKey, options, targetServerId, onServerIdResolved ->
                    ServerInstanceRuntime(
                        provider = provider,
                        options = options,
                        databaseHandle = handle,
                        sessionConfig = SessionConfig(),
                        mediaServerRepository = serverRepo,
                        secretDecryptor = multiDecryptor,
                        clock = { nowMs.get() },
                        targetServerId = targetServerId,
                        runtimeKey = runtimeKey,
                        onServerIdResolved = onServerIdResolved,
                    )
                }
            val registry =
                MediaServerRegistry(
                    mediaServerRepository = serverRepo,
                    providers = mapOf(multiPlexProvider.serverType to multiPlexProvider),
                    mediaServersConfig = mediaServersConfig,
                    runtimeFactory = multiRuntimeFactory,
                )
            val statusService =
                MediaServerStatusService(
                    mediaServerRegistry = registry,
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    encryptionKey = ENCRYPTION_KEY,
                )
            val onboardingService =
                MediaServerOnboardingService(
                    mediaServerRegistry = registry,
                    mediaServerRepository = serverRepo,
                    encryptionKey = ENCRYPTION_KEY,
                    clock = { nowMs.get() },
                    dnsResolver = DnsResolver { listOf(InetAddress.getByName("192.168.1.50")) },
                )
            val oauthService =
                PlexOAuthService(
                    oauthClient = PlexOAuthClient(createPlexHttpClient(plexTvEngine), clock = { nowMs.get() }),
                    onboarding = onboardingService,
                    clock = { nowMs.get() },
                    dnsResolver = DnsResolver { listOf(InetAddress.getByName("192.168.1.50")) },
                )
            val appConfig =
                AppConfig(
                    server = ServerConfig(host = "127.0.0.1", port = 8080),
                    database = DatabaseConfig.Sqlite(dbPath),
                    mediaServers = mediaServersConfig,
                    session = SessionConfig(),
                    auth = authConfig,
                    security = SecurityConfig(encryptionKey = ENCRYPTION_KEY),
                )

            try {
                val admin = authService.setupInitialAdmin("admin", "Admin-password-1234").shouldBeRight()
                val adminKey =
                    authService.createApiKey(admin.principal.accountId, "admin-key", MiruRole.ADMIN).shouldBeRight().rawKey

                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            auth = AuthRouteDeps(authService = authService),
                            media =
                                MediaRouteDeps(
                                plexOAuthService = oauthService,
                                mediaServerRegistry = registry,
                                mediaServerStatusService = statusService,
                                mediaServerOnboardingService = onboardingService,
                                ),
                        )
                    }

                    // 1. Connect Plex Alpha
                    val startA =
                        MiruJson.decodeFromString<PlexOAuthStartResponse>(
                            client.post("/api/v1/admin/plex/oauth/start") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    client.get("/api/v1/admin/plex/oauth/poll/${startA.pinId}") { header("X-Api-Key", adminKey) }
                    val selAResp =
                        client.post("/api/v1/admin/plex/oauth/select") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    PlexSelectServerRequest(pinId = startA.pinId, machineId = "mach-plex-a", connectionUri = urlA),
                                ),
                            )
                        }
                    selAResp.status shouldBe HttpStatusCode.OK
                    val selectedA = MiruJson.decodeFromString<PlexSelectServerResponse>(selAResp.bodyAsText())
                    selectedA.machineId shouldBe "mach-plex-a"
                    selectedA.baseUrl shouldBe urlA
                    selectedA.hotReloaded shouldBe true

                    // Seed user, library section, and playback history on Plex Alpha
                    val srvA = serverRepo.findByMachineId("mach-plex-a").shouldBeRight().shouldNotBeNull()
                    userRepo.upsert(
                        UserRecord(
                            id = "user-a1",
                            serverId = srvA.id,
                            externalUserId = "101",
                            username = "alice",
                            displayName = "Alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                    libraryRepo.upsertSection(
                        LibrarySectionRecord(
                            serverId = srvA.id,
                            sectionKey = "sec-a1",
                            title = "Alpha Movies",
                            sectionType = "movie",
                            itemCount = 25,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                    historyRepo.insert(
                        PlaybackHistoryRecord(
                            id = "hist-a1",
                            serverId = srvA.id,
                            userId = "user-a1",
                            media = MediaMetadataRecord("rk-a1", "movie", "Alpha Film", durationMs = 120_000L),
                            viewOffsetMs = 120_000L,
                            watchedDurationSec = 120,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord("direct_play"),
                            player = PlayerRecord(playerName = "Apple TV"),
                            startedAtMs = 1_000L,
                            stoppedAtMs = 1_120_000L,
                        ),
                    ).shouldBeRight()

                    // 2. Connect Plex Beta via a second OAuth flow — BOTH Plex servers remain active concurrently!
                    nowMs.addAndGet(5_000L)
                    val startB =
                        MiruJson.decodeFromString<PlexOAuthStartResponse>(
                            client.post("/api/v1/admin/plex/oauth/start") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    client.get("/api/v1/admin/plex/oauth/poll/${startB.pinId}") { header("X-Api-Key", adminKey) }
                    val selBResp =
                        client.post("/api/v1/admin/plex/oauth/select") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    PlexSelectServerRequest(pinId = startB.pinId, machineId = "mach-plex-b", connectionUri = urlB),
                                ),
                            )
                        }
                    selBResp.status shouldBe HttpStatusCode.OK
                    val selectedB = MiruJson.decodeFromString<PlexSelectServerResponse>(selBResp.bodyAsText())
                    selectedB.saved shouldBe true
                    selectedB.hotReloaded shouldBe true
                    selectedB.serverName shouldBe "Plex Beta"
                    selectedB.machineId shouldBe "mach-plex-b"
                    selectedB.baseUrl shouldBe urlB

                    // Both runtimes are active simultaneously
                    registry.runtimes shouldHaveSize 2

                    val pubServers =
                        MiruJson.decodeFromString<MediaServersResponse>(
                            client.get("/api/v1/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    pubServers.servers.filter { it.configured }.map { it.name } shouldContainExactlyInAnyOrder
                        listOf("Plex Alpha", "Plex Beta")

                    val admServers =
                        MiruJson.decodeFromString<AdminServersResponse>(
                            client.get("/api/v1/admin/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    admServers.activeCount shouldBe 2
                    admServers.servers.filter { it.configured && it.reachable }.map { it.machineId } shouldContainExactlyInAnyOrder
                        listOf("mach-plex-a", "mach-plex-b")

                    // Both stored tokens and Alpha's history/users/libraries remain intact
                    val srvAAfter = serverRepo.findById(srvA.id).shouldBeRight().shouldNotBeNull()
                    CredentialCrypto
                        .decrypt(
                            srvAAfter.encryptedToken.shouldNotBeNull(),
                            ENCRYPTION_KEY,
                            CredentialPurpose.MEDIA_SERVER_TOKEN,
                            recordId = "mach-plex-a",
                        ).shouldBeRight() shouldBe tokenA
                    val srvB = serverRepo.findByMachineId("mach-plex-b").shouldBeRight().shouldNotBeNull()
                    CredentialCrypto
                        .decrypt(
                            srvB.encryptedToken.shouldNotBeNull(),
                            ENCRYPTION_KEY,
                            CredentialPurpose.MEDIA_SERVER_TOKEN,
                            recordId = "mach-plex-b",
                        ).shouldBeRight() shouldBe tokenB
                    userRepo.findByServer(srvA.id).shouldBeRight() shouldHaveSize 1
                    libraryRepo.findSectionsByServer(srvA.id).shouldBeRight() shouldHaveSize 1
                    historyRepo.query(HistoryFilter(serverId = srvA.id)).shouldBeRight().totalCount shouldBe 1L
                }

                // 3. Simulating restart: fresh MediaServerRegistry boots BOTH stored Plex servers concurrently
                val restartedRegistry =
                    MediaServerRegistry(
                        mediaServerRepository = serverRepo,
                        providers = mapOf(multiPlexProvider.serverType to multiPlexProvider),
                        mediaServersConfig = mediaServersConfig,
                        runtimeFactory = multiRuntimeFactory,
                    )
                try {
                    restartedRegistry.bootConfiguredServers()
                    restartedRegistry.runtimes shouldHaveSize 2
                    restartedRegistry.runtimes.map { it.currentMachineId() } shouldContainExactlyInAnyOrder
                        listOf("mach-plex-a", "mach-plex-b")
                } finally {
                    restartedRegistry.stop()
                }
            } finally {
                runCatching { kotlinx.coroutines.runBlocking { registry.stop() } }.fold(onSuccess = {}, onFailure = {})
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test(
            "POST /api/v1/admin/plex/oauth/select validates externalUrl, persists it, " +
                "exposes it on /admin/servers, and preserves when omitted",
        ) {
            createOAuthHarness().use { harness ->
                val (adminKey, _) = seedKeys(harness)

                testApplication {
                    setupApp(harness)

                    val startResp =
                        client.post("/api/v1/admin/plex/oauth/start") {
                            header("X-Api-Key", adminKey)
                        }
                    startResp.status shouldBe HttpStatusCode.OK
                    val started = MiruJson.decodeFromString<PlexOAuthStartResponse>(startResp.bodyAsText())
                    client.get("/api/v1/admin/plex/oauth/poll/${started.pinId}") {
                        header("X-Api-Key", adminKey)
                    }.status shouldBe HttpStatusCode.OK

                    val invalidSelect =
                        client.post("/api/v1/admin/plex/oauth/select") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    PlexSelectServerRequest(
                                        pinId = started.pinId,
                                        machineId = "mach-plex-1",
                                        connectionUri = MOCK_SERVER_URL,
                                        externalUrl = "https://user:pass@plex.example.com",
                                    ),
                                ),
                            )
                        }
                    invalidSelect.status shouldBe HttpStatusCode.BadRequest
                    val invalidProblem = MiruJson.decodeFromString<ProblemDetails>(invalidSelect.bodyAsText())
                    invalidProblem.errors.shouldNotBeNull() shouldContainKey "externalUrl"

                    val validSelect =
                        client.post("/api/v1/admin/plex/oauth/select") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    PlexSelectServerRequest(
                                        pinId = started.pinId,
                                        machineId = "mach-plex-1",
                                        connectionUri = MOCK_SERVER_URL,
                                        externalUrl = "https://plex.example.com/",
                                    ),
                                ),
                            )
                        }
                    validSelect.status shouldBe HttpStatusCode.OK

                    val adminAfterSet =
                        MiruJson.decodeFromString<AdminServersResponse>(
                            client.get("/api/v1/admin/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    adminAfterSet.servers.single().externalUrl shouldBe "https://plex.example.com"

                    // Reconnect without externalUrl must preserve existing externalUrl
                    val startAgain =
                        MiruJson.decodeFromString<PlexOAuthStartResponse>(
                            client.post("/api/v1/admin/plex/oauth/start") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    client.get("/api/v1/admin/plex/oauth/poll/${startAgain.pinId}") {
                        header("X-Api-Key", adminKey)
                    }.status shouldBe HttpStatusCode.OK
                    val reconnectSelect =
                        client.post("/api/v1/admin/plex/oauth/select") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    PlexSelectServerRequest(
                                        pinId = startAgain.pinId,
                                        machineId = "mach-plex-1",
                                        connectionUri = MOCK_SERVER_URL,
                                    ),
                                ),
                            )
                        }
                    reconnectSelect.status shouldBe HttpStatusCode.OK
                    harness.serverRepo.findByMachineId("mach-plex-1").shouldBeRight()?.externalUrl shouldBe
                        "https://plex.example.com"
                }
            }
        }

        test("enforces cross-admin PIN isolation, SSRF validation, custom URI /identity check, and probe rate limiting") {
            createOAuthHarness().use { harness ->
                val (adminAKey, _) = seedKeys(harness)
                val adminB =
                    harness.authService
                        .createAccount(username = "admin2", password = "Admin2-password-1234", role = MiruRole.ADMIN)
                        .shouldBeRight()
                val adminBKey =
                    harness.authService
                        .createApiKey(accountId = adminB.account.id, name = "admin2-key", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey

                testApplication {
                    setupApp(harness)

                    val started =
                        MiruJson.decodeFromString<PlexOAuthStartResponse>(
                            client.post("/api/v1/admin/plex/oauth/start") { header("X-Api-Key", adminAKey) }.bodyAsText(),
                        )
                    client.get("/api/v1/admin/plex/oauth/poll/${started.pinId}") { header("X-Api-Key", adminAKey) }.status shouldBe
                        HttpStatusCode.OK

                    // Admin B cannot poll, discover, or select Admin A's PIN session
                    client.get("/api/v1/admin/plex/oauth/poll/${started.pinId}") { header("X-Api-Key", adminBKey) }.status shouldBe
                        HttpStatusCode.NotFound
                    client
                        .get("/api/v1/admin/plex/oauth/servers?pinId=${started.pinId}") { header("X-Api-Key", adminBKey) }
                        .status shouldBe HttpStatusCode.NotFound
                    client
                        .post("/api/v1/admin/plex/oauth/select") {
                            header("X-Api-Key", adminBKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    PlexSelectServerRequest(
                                        pinId = started.pinId,
                                        machineId = "mach-plex-1",
                                        connectionUri = MOCK_SERVER_URL,
                                    ),
                                ),
                            )
                        }.status shouldBe HttpStatusCode.NotFound

                    // SSRF metadata/query/non-canonical URIs are rejected before touching credentials
                    val badUris =
                        listOf(
                            "http://169.254.169.254/latest/meta-data",
                            "http://[fd00:ec2::254]/latest/meta-data",
                            "http://100.100.100.200/latest/meta-data",
                            "http://metadata.google.internal/computeMetadata/v1",
                            "http://192.168.1.50:32400/path?query=1",
                            "http://2130706433:32400",
                        )
                    for (badUri in badUris) {
                        client
                            .post("/api/v1/admin/plex/oauth/select") {
                                header("X-Api-Key", adminAKey)
                                contentType(ContentType.Application.Json)
                                setBody(
                                    MiruJson.encodeToString(
                                        PlexSelectServerRequest(
                                            pinId = started.pinId,
                                            machineId = "mach-plex-1",
                                            connectionUri = badUri,
                                        ),
                                    ),
                                )
                            }.shouldBeProblem(field = "connectionUri")
                    }

                    // Custom connectionUri that fails unauthenticated /identity check is rejected without saving token
                    client
                        .post("/api/v1/admin/plex/oauth/select") {
                            header("X-Api-Key", adminAKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    PlexSelectServerRequest(
                                        pinId = started.pinId,
                                        machineId = "mach-plex-1",
                                        connectionUri = "http://192.168.1.99:32400",
                                    ),
                                ),
                            )
                        }.shouldBeProblem(field = "connectionUri")
                    harness.serverRepo.findAll().shouldBeRight() shouldHaveSize 0
                }
            }
        }

        test("probes Plex server libraries before saving, persists exclusions on select, and restores on reconnect") {
            createOAuthHarness().use { harness ->
                val (adminKey, userKey) = seedKeys(harness)
                testApplication {
                    setupApp(harness)

                    val started =
                        MiruJson.decodeFromString<PlexOAuthStartResponse>(
                            client.post("/api/v1/admin/plex/oauth/start") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    client.get("/api/v1/admin/plex/oauth/poll/${started.pinId}") {
                        header("X-Api-Key", adminKey)
                    }.status shouldBe HttpStatusCode.OK

                    // Viewer cannot probe libraries
                    client
                        .post("/api/v1/admin/plex/oauth/libraries") {
                            header("X-Api-Key", userKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    PlexProbeLibrariesRequest(
                                        pinId = started.pinId,
                                        machineId = "mach-plex-1",
                                        connectionUri = MOCK_SERVER_URL,
                                    ),
                                ),
                            )
                        }.status shouldBe HttpStatusCode.Forbidden

                    // Admin probes libraries without saving the server or consuming the PIN session
                    val probeRes =
                        client.post("/api/v1/admin/plex/oauth/libraries") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    PlexProbeLibrariesRequest(
                                        pinId = started.pinId,
                                        machineId = "mach-plex-1",
                                        connectionUri = MOCK_SERVER_URL,
                                    ),
                                ),
                            )
                        }
                    probeRes.status shouldBe HttpStatusCode.OK
                    val probed = MiruJson.decodeFromString<PlexDiscoveredLibrariesResponse>(probeRes.bodyAsText())
                    probed.supportsLibraries shouldBe true
                    probed.librariesFetchUnavailable shouldBe false
                    probed.existingExcludedSectionKeys shouldBe emptyList()
                    probed.libraries.map { Triple(it.sectionKey, it.title, it.itemCount) } shouldContainExactlyInAnyOrder
                        listOf(
                            Triple("1", "Movies", 42),
                            Triple("2", "TV Shows", 12),
                            Triple("3", "Test Empty", 0),
                        )
                    // Server is not yet persisted after library probe
                    harness.serverRepo.findAll().shouldBeRight() shouldHaveSize 0

                    // Invalid excludedSectionKeys are rejected with 400 without consuming PIN session
                    client
                        .post("/api/v1/admin/plex/oauth/select") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    PlexSelectServerRequest(
                                        pinId = started.pinId,
                                        machineId = "mach-plex-1",
                                        connectionUri = MOCK_SERVER_URL,
                                        excludedSectionKeys = listOf("   "),
                                    ),
                                ),
                            )
                        }.status shouldBe HttpStatusCode.BadRequest

                    // Select server with section "3" excluded
                    val selectRes =
                        client.post("/api/v1/admin/plex/oauth/select") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    PlexSelectServerRequest(
                                        pinId = started.pinId,
                                        machineId = "mach-plex-1",
                                        connectionUri = MOCK_SERVER_URL,
                                        excludedSectionKeys = listOf("3"),
                                    ),
                                ),
                            )
                        }
                    selectRes.status shouldBe HttpStatusCode.OK
                    val selected = MiruJson.decodeFromString<PlexSelectServerResponse>(selectRes.bodyAsText())
                    selected.excludedLibraryCount shouldBe 1
                    harness.exclusionRepo.findByServer(selected.serverId).shouldBeRight() shouldBe setOf("3")

                    // Reconnect probe pre-populates previously saved exclusions
                    val reconnectStart =
                        MiruJson.decodeFromString<PlexOAuthStartResponse>(
                            client.post("/api/v1/admin/plex/oauth/start") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    client.get("/api/v1/admin/plex/oauth/poll/${reconnectStart.pinId}") {
                        header("X-Api-Key", adminKey)
                    }.status shouldBe HttpStatusCode.OK
                    val reconnectProbeRes =
                        client.post("/api/v1/admin/plex/oauth/libraries") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    PlexProbeLibrariesRequest(
                                        pinId = reconnectStart.pinId,
                                        machineId = "mach-plex-1",
                                        connectionUri = MOCK_SERVER_URL,
                                    ),
                                ),
                            )
                        }
                    reconnectProbeRes.status shouldBe HttpStatusCode.OK
                    val reconnectProbed =
                        MiruJson.decodeFromString<PlexDiscoveredLibrariesResponse>(reconnectProbeRes.bodyAsText())
                    reconnectProbed.existingExcludedSectionKeys shouldBe listOf("3")
                }
            }
        }
    })
