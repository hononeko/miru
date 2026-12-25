package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.runtime.ServerRuntimeFactory
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectClient
import app.hononeko.miru.adapter.jellyfin.createJellyfinHttpClient
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.auth.AdminProbeRateLimiter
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
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.service.JellyfinQuickConnectService
import app.hononeko.miru.service.MediaServerOnboardingService
import app.hononeko.miru.service.MediaServerStatusService
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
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
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.MediaRouteDeps

private const val JF_TEST_SESSION_SECRET = "jellyfin-qc-routes-session-secret-32c"
private const val JF_TEST_ENCRYPTION_KEY = "jellyfin-qc-routes-encryption-key-32c"
private const val RAW_QC_SECRET = "raw-jellyfin-qc-secret-xyz"
private const val RAW_TEMP_ACCESS_TOKEN = "raw-jellyfin-temp-access-token"
private const val RAW_OLD_API_KEY = "raw-jellyfin-old-miru-api-key"
private const val RAW_NEW_API_KEY = "raw-jellyfin-new-miru-api-key"
private const val MOCK_JF_URL = "http://192.168.1.75:8096"
private const val TWO_HOURS_MS = 2 * 60 * 60 * 1000L

private class MockJellyfinQuickConnectState(
    var quickConnectEnabled: Boolean = true,
    var authenticated: Boolean = false,
    var expired: Boolean = false,
    var isAdmin: Boolean = true,
    var machineId: String = "jf-mach-1",
    var serverName: String = "Studio Jellyfin",
    var version: String = "10.10.3",
    var reachable: Boolean = true,
    var nonJellyfin: Boolean = false,
    var failCreateKey: Boolean = false,
    var omitCreatedKeyInList: Boolean = false,
    var includeOlderMiruKey: Boolean = true,
    var issuedApiKey: String = RAW_NEW_API_KEY,
    val nowMs: AtomicLong = AtomicLong(1_700_000_000_000L),
) {
    val logoutCalls = AtomicInteger(0)
    val deletedKeys = mutableListOf<String>()
    val deletedKeyRequests = mutableListOf<Triple<String, String, String>>()

    /** Keys created through POST /Auth/Keys, listed by GET /Auth/Keys until deleted */
    val createdKeys = mutableListOf<String>()
    val createKeyCalls = AtomicInteger(0)
    var failListKeys: Boolean = false
    var failLibraries: Boolean = false

    /** Another client creates a "Miru" key at the same moment as Miru's own */
    var concurrentMiruKey: String? = null
}

private class QuickConnectTestHarness(
    val tempDir: Path,
    val dbPath: String,
    val dbHandle: DatabaseHandle,
    val serverRepo: ExposedMediaServerRepository,
    val exclusionRepo: ExposedLibraryExclusionRepository,
    val authService: AuthService,
    val registry: MediaServerRegistry,
    val statusService: MediaServerStatusService,
    val onboardingService: MediaServerOnboardingService,
    val quickConnectService: JellyfinQuickConnectService,
    val appConfig: AppConfig,
    val mockEngine: MockEngine,
    val nowMs: AtomicLong,
) : AutoCloseable {
    override fun close() {
        runCatching { runBlocking { registry.stop() } }.fold(onSuccess = {}, onFailure = {})
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createMockJellyfinEngine(state: MockJellyfinQuickConnectState): MockEngine {
    val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
    return MockEngine { req ->
        if (!state.reachable) {
            error("Connection refused")
        }
        if (state.nonJellyfin) {
            return@MockEngine respond("<html>Not Jellyfin</html>", HttpStatusCode.OK)
        }

        when {
            req.url.encodedPath == "/System/Info/Public" ->
                respond(
                    """{"Id":"${state.machineId}","ServerName":"${state.serverName}","Version":"${state.version}"}""",
                    HttpStatusCode.OK,
                    jsonHeaders,
                )

            req.url.encodedPath == "/System/Info" -> {
                val auth = req.headers[HttpHeaders.Authorization].orEmpty()
                if (auth.contains("""Token="${state.issuedApiKey}"""") || auth.contains("""Token="env-jf-key"""")) {
                    respond(
                        """{"Id":"${state.machineId}","ServerName":"${state.serverName}","Version":"${state.version}"}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                } else {
                    respond("Unauthorized", HttpStatusCode.Unauthorized)
                }
            }

            req.url.encodedPath == "/Sessions" ->
                respond("[]", HttpStatusCode.OK, jsonHeaders)

            req.url.encodedPath == "/Library/VirtualFolders" || req.url.encodedPath == "/Items" ->
                handleMockLibraryRequest(req, state, jsonHeaders)

            req.url.encodedPath == "/QuickConnect/Enabled" ->
                respond(state.quickConnectEnabled.toString(), HttpStatusCode.OK, jsonHeaders)

            req.method == HttpMethod.Post && req.url.encodedPath == "/QuickConnect/Initiate" ->
                respond(
                    """
                    {
                      "Secret": "$RAW_QC_SECRET",
                      "Code": "739104",
                      "Authenticated": false,
                      "DateAdded": "${Instant.ofEpochMilli(state.nowMs.get())}"
                    }
                    """.trimIndent(),
                    HttpStatusCode.OK,
                    jsonHeaders,
                )

            req.method == HttpMethod.Get && req.url.encodedPath == "/QuickConnect/Connect" -> {
                req.url.parameters["secret"] shouldBe RAW_QC_SECRET
                when {
                    state.expired -> respond("Not found", HttpStatusCode.NotFound)
                    state.authenticated ->
                        respond(
                            """{"Authenticated":true,"Secret":"$RAW_QC_SECRET","Code":"739104"}""",
                            HttpStatusCode.OK,
                            jsonHeaders,
                        )
                    else ->
                        respond(
                            """{"Authenticated":false,"Secret":"$RAW_QC_SECRET","Code":"739104"}""",
                            HttpStatusCode.OK,
                            jsonHeaders,
                        )
                }
            }

            req.method == HttpMethod.Post && req.url.encodedPath == "/Users/AuthenticateWithQuickConnect" ->
                respond(
                    """
                    {
                      "AccessToken": "$RAW_TEMP_ACCESS_TOKEN",
                      "ServerId": "${state.machineId}",
                      "User": {
                        "Id": "jf-user-1",
                        "Name": "${if (state.isAdmin) "alice" else "bob"}",
                        "Policy": { "IsAdministrator": ${state.isAdmin} }
                      }
                    }
                    """.trimIndent(),
                    HttpStatusCode.OK,
                    jsonHeaders,
                )

            req.url.encodedPath == "/Auth/Keys" -> handleMockAuthKeysRequest(req, state, jsonHeaders)

            req.method == HttpMethod.Delete && req.url.encodedPath.startsWith("/Auth/Keys/") -> {
                val authHeader = req.headers[HttpHeaders.Authorization].orEmpty()
                val deleted = req.url.encodedPath.removePrefix("/Auth/Keys/")
                state.deletedKeys += deleted
                state.deletedKeyRequests += Triple(req.url.host, deleted, authHeader)
                state.createdKeys -= deleted
                respond("", HttpStatusCode.NoContent)
            }

            req.method == HttpMethod.Post && req.url.encodedPath == "/Sessions/Logout" -> {
                req.headers[HttpHeaders.Authorization].orEmpty() shouldContain """Token="$RAW_TEMP_ACCESS_TOKEN""""
                state.logoutCalls.incrementAndGet()
                respond("", HttpStatusCode.NoContent)
            }

            else -> respond("Not found", HttpStatusCode.NotFound)
        }
    }
}

private fun io.ktor.client.engine.mock.MockRequestHandleScope.handleMockLibraryRequest(
    req: io.ktor.client.request.HttpRequestData,
    state: MockJellyfinQuickConnectState,
    jsonHeaders: io.ktor.http.Headers,
) = when (req.url.encodedPath) {
    "/Library/VirtualFolders" ->
        if (state.failLibraries) {
            respond("Upstream error", HttpStatusCode.InternalServerError)
        } else {
            respond(
                """
                [
                  {"Name":"Movies","ItemId":"jf-sec-1","CollectionType":"movies"},
                  {"Name":"Shows","ItemId":"jf-sec-2","CollectionType":"tvshows"},
                  {"Name":"Empty","ItemId":"jf-sec-3","CollectionType":"homevideos"}
                ]
                """.trimIndent(),
                HttpStatusCode.OK,
                jsonHeaders,
            )
        }

    else -> {
        val total =
            when (req.url.parameters["ParentId"]) {
                "jf-sec-1" -> 80
                "jf-sec-2" -> 15
                else -> 0
            }
        respond("""{"Items":[],"TotalRecordCount":$total,"StartIndex":0}""", HttpStatusCode.OK, jsonHeaders)
    }
}

private fun io.ktor.client.engine.mock.MockRequestHandleScope.handleMockAuthKeysRequest(
    req: io.ktor.client.request.HttpRequestData,
    state: MockJellyfinQuickConnectState,
    jsonHeaders: io.ktor.http.Headers,
): io.ktor.client.request.HttpResponseData =
    when (req.method) {
        HttpMethod.Post -> {
            req.headers[HttpHeaders.Authorization].orEmpty() shouldContain """Token="$RAW_TEMP_ACCESS_TOKEN""""
            req.url.parameters["app"] shouldBe "Miru"
            state.createKeyCalls.incrementAndGet()
            if (state.failCreateKey) {
                respond("Server error", HttpStatusCode.InternalServerError)
            } else {
                state.concurrentMiruKey?.let { state.createdKeys += it }
                if (!state.omitCreatedKeyInList) state.createdKeys += state.issuedApiKey
                respond("", HttpStatusCode.NoContent)
            }
        }

        HttpMethod.Get if state.failListKeys -> respond("Server error", HttpStatusCode.InternalServerError)

        HttpMethod.Get -> {
            req.headers[HttpHeaders.Authorization].orEmpty() shouldContain """Token="$RAW_TEMP_ACCESS_TOKEN""""
            // Shaped like Jellyfin 10.11 (AuthenticationManager.GetApiKeys): Id is 0 and IsActive false for
            // every key, and DateCreated has no offset. The dates are also two hours behind Miru's clock, as
            // when Jellyfin's timezone shifts them, so nothing may depend on comparing them to the attempt.
            fun keyJson(
                token: String,
                appName: String,
                offsetMs: Long,
            ): String {
                val created = Instant.ofEpochMilli(state.nowMs.get() - TWO_HOURS_MS + offsetMs)
                val date = LocalDateTime.ofInstant(created, ZoneOffset.UTC)
                return """{"Id":0,"AccessToken":"$token","AppName":"$appName","IsActive":false,"DateCreated":"$date"}"""
            }
            val items = mutableListOf<String>()
            if (state.includeOlderMiruKey) items += keyJson(RAW_OLD_API_KEY, "Miru", -60_000L)
            items += keyJson("other-app-key", "OtherClient", 1_000L)
            state.createdKeys.forEachIndexed { index, key -> items += keyJson(key, "Miru", 500L + index) }
            respond("""{"Items":[${items.joinToString(",")}],"TotalRecordCount":${items.size}}""", HttpStatusCode.OK, jsonHeaders)
        }

        else -> respond("Method not allowed", HttpStatusCode.MethodNotAllowed)
    }

private fun createQuickConnectHarness(
    mediaServersConfig: MediaServersConfig = MediaServersConfig(websocketEnabled = false),
    encryptionKey: String? = JF_TEST_ENCRYPTION_KEY,
    state: MockJellyfinQuickConnectState = MockJellyfinQuickConnectState(),
): QuickConnectTestHarness {
    val dir = Files.createTempDirectory("miru-jf-qc-test-")
    val dbPath = dir.resolve("miru-qc.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val serverRepo = ExposedMediaServerRepository(handle)
    val exclusionRepo = ExposedLibraryExclusionRepository(handle)
    val userRepo = ExposedUserRepository(handle)
    val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = JF_TEST_SESSION_SECRET)
    val authService =
        AuthService(
            accountRepository = ExposedAuthAccountRepository(handle),
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = userRepo,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = authConfig,
            clock = { state.nowMs.get() },
        )
    val engine = createMockJellyfinEngine(state)
    val secretDecryptor = mediaServerSecretDecryptor(encryptionKey)
    val jfProvider = JellyfinMediaServerProvider(httpClientEngineFactory = { engine })
    val registry =
        MediaServerRegistry(
            mediaServerRepository = serverRepo,
            providers = mapOf(jfProvider.serverType to jfProvider),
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
                        clock = { state.nowMs.get() },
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
            clock = { state.nowMs.get() },
            dnsResolver = DnsResolver { listOf(InetAddress.getByName("192.168.1.75")) },
        )
    val qcClient =
        JellyfinQuickConnectClient(
            httpClient = createJellyfinHttpClient(engine = engine),
            appVersion = "1.0.0-test",
        )
    val qcService =
        JellyfinQuickConnectService(
            encryptionKey = encryptionKey,
            quickConnectClient = qcClient,
            mediaServerRepository = serverRepo,
            onboarding = onboardingService,
            clock = { state.nowMs.get() },
            dnsResolver = DnsResolver { listOf(InetAddress.getByName("192.168.1.75")) },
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
    return QuickConnectTestHarness(
        tempDir = dir,
        dbPath = dbPath,
        dbHandle = handle,
        serverRepo = serverRepo,
        exclusionRepo = exclusionRepo,
        authService = authService,
        registry = registry,
        statusService = statusService,
        onboardingService = onboardingService,
        quickConnectService = qcService,
        appConfig = appConfig,
        mockEngine = engine,
        nowMs = state.nowMs,
    )
}

private suspend fun seedAdminAndUserKeys(harness: QuickConnectTestHarness): Pair<String, String> {
    val admin = harness.authService.setupInitialAdmin("admin", "Admin-password-1234").shouldBeRight()
    val adminKey =
        harness.authService
            .createApiKey(accountId = admin.principal.accountId, name = "admin-key", role = MiruRole.ADMIN)
            .shouldBeRight()
            .rawKey
    val viewer =
        harness.authService
            .createAccount(username = "viewer", password = "Viewer-password-1234", role = MiruRole.USER)
            .shouldBeRight()
    val userKey =
        harness.authService
            .createApiKey(accountId = viewer.account.id, name = "user-key", role = MiruRole.USER)
            .shouldBeRight()
            .rawKey
    return adminKey to userKey
}

private fun ApplicationTestBuilder.setupQcApp(harness: QuickConnectTestHarness) {
    application {
        miruModule(
            config = harness.appConfig,
            auth = AuthRouteDeps(authService = harness.authService),
            media =
                MediaRouteDeps(
                jellyfinQuickConnectService = harness.quickConnectService,
                mediaServerRegistry = harness.registry,
                mediaServerStatusService = harness.statusService,
                mediaServerOnboardingService = harness.onboardingService,
                ),
        )
    }
}

class JellyfinQuickConnectRoutesTest :
    FunSpec({
        test("enforces ADMIN RBAC on all /api/v1/admin/jellyfin/* endpoints and removed singleton status returns 404") {
            createQuickConnectHarness().use { harness ->
                val (adminKey, userKey) = seedAdminAndUserKeys(harness)
                testApplication {
                    setupQcApp(harness)

                    client.get("/api/v1/admin/jellyfin/status") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.NotFound
                    client
                        .post("/api/v1/admin/jellyfin/quick-connect") {
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                        }.status shouldBe HttpStatusCode.Unauthorized

                    client
                        .post("/api/v1/admin/jellyfin/quick-connect") {
                            header("X-Api-Key", userKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                        }.status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/admin/jellyfin/quick-connect/some-attempt") { header("X-Api-Key", userKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                }
            }
        }

        test(
            "completes Quick Connect, skips older Miru keys, logs out temp session, persists encrypted key, " +
                "hot-reloads, survives restart, and leaks no secrets",
        ) {
            val state = MockJellyfinQuickConnectState(includeOlderMiruKey = true)
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            val rootLogger = LoggerFactory.getLogger("app.hononeko.miru") as Logger
            val prevLevel = rootLogger.level
            rootLogger.level = Level.DEBUG
            rootLogger.addAppender(appender)

            try {
                createQuickConnectHarness(state = state).use { harness ->
                    val (adminKey, _) = seedAdminAndUserKeys(harness)
                    testApplication {
                        setupQcApp(harness)

                        // Initial /api/v1/admin/servers has no configured servers
                        val initialStatus =
                            MiruJson.decodeFromString<AdminServersResponse>(
                                client.get("/api/v1/admin/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                            )
                        initialStatus.servers shouldHaveSize 0
                        initialStatus.activeCount shouldBe 0
                        initialStatus.encryptionKeyConfigured shouldBe true

                        // Start Quick Connect
                        val startResp =
                            client.post("/api/v1/admin/jellyfin/quick-connect") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody(MiruJson.encodeToString(JellyfinQuickConnectStartRequest("$MOCK_JF_URL/")))
                            }
                        startResp.status shouldBe HttpStatusCode.OK
                        val startBody = startResp.bodyAsText()
                        startBody shouldNotContain RAW_QC_SECRET
                        startBody shouldNotContain RAW_TEMP_ACCESS_TOKEN
                        startBody shouldNotContain RAW_NEW_API_KEY
                        val started = MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(startBody)
                        started.code shouldBe "739104"
                        started.serverName shouldBe "Studio Jellyfin"
                        started.serverVersion shouldBe "10.10.3"
                        started.toString() shouldNotContain "739104"

                        // Pending poll
                        val pendingResp =
                            client.get("/api/v1/admin/jellyfin/quick-connect/${started.attemptId}") {
                                header("X-Api-Key", adminKey)
                            }
                        pendingResp.status shouldBe HttpStatusCode.OK
                        MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(pendingResp.bodyAsText()).status shouldBe
                            JellyfinQuickConnectStatus.PENDING

                        // User approves Quick Connect on Jellyfin
                        state.authenticated = true
                        val authResp =
                            client.get("/api/v1/admin/jellyfin/quick-connect/${started.attemptId}") {
                                header("X-Api-Key", adminKey)
                            }
                        authResp.status shouldBe HttpStatusCode.OK
                        val authBody = authResp.bodyAsText()
                        authBody shouldNotContain RAW_QC_SECRET
                        authBody shouldNotContain RAW_TEMP_ACCESS_TOKEN
                        authBody shouldNotContain RAW_NEW_API_KEY
                        authBody shouldNotContain RAW_OLD_API_KEY

                        val completed = MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(authBody)
                        completed.status shouldBe JellyfinQuickConnectStatus.AUTHORIZED
                        completed.serverName shouldBe "Studio Jellyfin"
                        completed.serverVersion shouldBe "10.10.3"
                        completed.machineId shouldBe "jf-mach-1"
                        completed.baseUrl shouldBe MOCK_JF_URL
                        completed.hotReloaded shouldBe true
                        completed.credentialSource shouldBe CredentialSource.STORED_ENCRYPTED
                        completed.serverId.shouldNotBeNull()
                        completed.slug shouldBe "studio-jellyfin"

                        // Temporary session logged out
                        state.logoutCalls.get() shouldBe 1

                        // DB holds newly created Miru key encrypted (NOT the older Miru key!)
                        val saved = harness.serverRepo.findByMachineId("jf-mach-1").shouldBeRight().shouldNotBeNull()
                        val encToken = saved.encryptedToken.shouldNotBeNull()
                        encToken shouldStartWith "v2:"
                        encToken shouldNotContain RAW_NEW_API_KEY
                        CredentialCrypto
                            .decrypt(encToken, JF_TEST_ENCRYPTION_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "jf-mach-1")
                            .shouldBeRight() shouldBe RAW_NEW_API_KEY
                        saved.clientIdentifier.shouldNotBeNull()
                        saved.toString() shouldNotContain encToken

                        // Runtime hot-activated without restart
                        val activeRuntime = harness.registry.runtimeForServerId(saved.id).shouldNotBeNull()
                        activeRuntime.isConfigured() shouldBe true
                        activeRuntime.currentBaseUrl() shouldBe MOCK_JF_URL
                        activeRuntime.currentCredentialSource() shouldBe CredentialSource.STORED_ENCRYPTED

                        // /api/v1/admin/servers reflects connected server + version
                        val finalStatus =
                            MiruJson.decodeFromString<AdminServersResponse>(
                                client.get("/api/v1/admin/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                            )
                        finalStatus.activeCount shouldBe 1
                        val srvDto = finalStatus.servers.single()
                        srvDto.configured shouldBe true
                        srvDto.reachable shouldBe true
                        srvDto.name shouldBe "Studio Jellyfin"
                        srvDto.baseUrl shouldBe MOCK_JF_URL
                        srvDto.credentialSource shouldBe CredentialSource.STORED_ENCRYPTED
                        srvDto.envManaged shouldBe false

                        // Repeated poll returns cached AUTHORIZED without calling Jellyfin again
                        val cachedResp =
                            MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(
                                client.get("/api/v1/admin/jellyfin/quick-connect/${started.attemptId}") {
                                    header("X-Api-Key", adminKey)
                                }.bodyAsText(),
                            )
                        cachedResp.status shouldBe JellyfinQuickConnectStatus.AUTHORIZED
                        state.logoutCalls.get() shouldBe 1
                    }

                    // Simulated restart: fresh MediaServerRegistry with zero env vars boots stored encrypted key
                    val restartDecryptor = mediaServerSecretDecryptor(JF_TEST_ENCRYPTION_KEY)
                    val restartProvider = JellyfinMediaServerProvider(httpClientEngineFactory = { harness.mockEngine })
                    val restartedRegistry =
                        MediaServerRegistry(
                            mediaServerRepository = harness.serverRepo,
                            providers = mapOf(restartProvider.serverType to restartProvider),
                            mediaServersConfig = MediaServersConfig(websocketEnabled = false),
                            runtimeFactory =
                                ServerRuntimeFactory { provider, runtimeKey, options, targetServerId, onServerIdResolved ->
                                    ServerInstanceRuntime(
                                        provider = provider,
                                        options = options,
                                        databaseHandle = harness.dbHandle,
                                        sessionConfig = SessionConfig(),
                                        mediaServerRepository = harness.serverRepo,
                                        secretDecryptor = restartDecryptor,
                                        targetServerId = targetServerId,
                                        runtimeKey = runtimeKey,
                                        onServerIdResolved = onServerIdResolved,
                                    )
                                },
                        )
                    restartedRegistry.bootConfiguredServers()
                    val restartedManager = restartedRegistry.runtimes.single()
                    restartedManager.isConfigured() shouldBe true
                    restartedManager.currentBaseUrl() shouldBe MOCK_JF_URL
                    restartedManager.currentMachineId() shouldBe "jf-mach-1"
                    restartedManager.currentCredentialSource() shouldBe CredentialSource.STORED_ENCRYPTED
                    restartedManager.adapter.checkHealth().shouldBeRight().friendlyName shouldBe "Studio Jellyfin"
                    restartedRegistry.stop()
                }

                val logOutput = appender.list.joinToString("\n") { it.formattedMessage }
                logOutput shouldNotContain RAW_QC_SECRET
                logOutput shouldNotContain RAW_TEMP_ACCESS_TOKEN
                logOutput shouldNotContain RAW_NEW_API_KEY
                logOutput shouldNotContain RAW_OLD_API_KEY
            } finally {
                rootLogger.detachAppender(appender)
                rootLogger.level = prevLevel
            }
        }

        test("reconnect deletes previous stored Jellyfin API key and connecting a second Jellyfin keeps BOTH active") {
            val state = MockJellyfinQuickConnectState(includeOlderMiruKey = false, issuedApiKey = "rotated-jf-key-2")
            createQuickConnectHarness(state = state).use { harness ->
                val (adminKey, _) = seedAdminAndUserKeys(harness)
                // Pre-seed same server (jf-mach-1) with an existing encrypted key
                val oldEnc =
                    CredentialCrypto
                        .encrypt(RAW_OLD_API_KEY, JF_TEST_ENCRYPTION_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "jf-mach-1")
                        .shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "jf-existing-id",
                            name = "Studio Jellyfin",
                            serverType = "jellyfin",
                            machineId = "jf-mach-1",
                            baseUrl = MOCK_JF_URL,
                            encryptedToken = oldEnc,
                            clientIdentifier = "existing-dev-id",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                testApplication {
                    setupQcApp(harness)

                    // 1. Reconnect same server -> rotates key & deletes RAW_OLD_API_KEY on Jellyfin
                    state.authenticated = true
                    val start1 =
                        MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(
                            client
                                .post("/api/v1/admin/jellyfin/quick-connect") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                                }.bodyAsText(),
                        )
                    val poll1 =
                        MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(
                            client.get("/api/v1/admin/jellyfin/quick-connect/${start1.attemptId}") {
                                header("X-Api-Key", adminKey)
                            }.bodyAsText(),
                        )
                    poll1.status shouldBe JellyfinQuickConnectStatus.AUTHORIZED
                    state.deletedKeys shouldContain RAW_OLD_API_KEY

                    // 2. Connect a second Jellyfin server (jf-mach-2) -> BOTH servers retain encrypted tokens & active runtimes!
                    state.machineId = "jf-mach-2"
                    state.serverName = "Second Jellyfin"
                    state.issuedApiKey = "second-server-key"
                    val start2 =
                        MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(
                            client
                                .post("/api/v1/admin/jellyfin/quick-connect") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                                }.bodyAsText(),
                        )
                    val poll2 =
                        MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(
                            client.get("/api/v1/admin/jellyfin/quick-connect/${start2.attemptId}") {
                                header("X-Api-Key", adminKey)
                            }.bodyAsText(),
                        )
                    poll2.status shouldBe JellyfinQuickConnectStatus.AUTHORIZED
                    poll2.machineId shouldBe "jf-mach-2"

                    val server1Enc =
                        harness.serverRepo.findByMachineId("jf-mach-1").shouldBeRight().shouldNotBeNull().encryptedToken.shouldNotBeNull()
                    CredentialCrypto
                        .decrypt(server1Enc, JF_TEST_ENCRYPTION_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "jf-mach-1")
                        .shouldBeRight() shouldBe "rotated-jf-key-2"
                    val server2Enc =
                        harness.serverRepo.findByMachineId("jf-mach-2").shouldBeRight().shouldNotBeNull().encryptedToken.shouldNotBeNull()
                    CredentialCrypto
                        .decrypt(server2Enc, JF_TEST_ENCRYPTION_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "jf-mach-2")
                        .shouldBeRight() shouldBe "second-server-key"
                    harness.registry.runtimes shouldHaveSize 2
                }

                // Restart boots BOTH jf-mach-1 and jf-mach-2 concurrently
                val restartDecryptor = mediaServerSecretDecryptor(JF_TEST_ENCRYPTION_KEY)
                val restartProvider = JellyfinMediaServerProvider(httpClientEngineFactory = { harness.mockEngine })
                val restarted =
                    MediaServerRegistry(
                        mediaServerRepository = harness.serverRepo,
                        providers = mapOf(restartProvider.serverType to restartProvider),
                        mediaServersConfig = MediaServersConfig(websocketEnabled = false),
                        runtimeFactory =
                            ServerRuntimeFactory { provider, runtimeKey, options, targetServerId, onServerIdResolved ->
                                ServerInstanceRuntime(
                                    provider = provider,
                                    options = options,
                                    databaseHandle = harness.dbHandle,
                                    sessionConfig = SessionConfig(),
                                    mediaServerRepository = harness.serverRepo,
                                    secretDecryptor = restartDecryptor,
                                    targetServerId = targetServerId,
                                    runtimeKey = runtimeKey,
                                    onServerIdResolved = onServerIdResolved,
                                )
                            },
                    )
                restarted.bootConfiguredServers()
                restarted.runtimes shouldHaveSize 2
                restarted.runtimes.map { it.currentMachineId() } shouldContainExactlyInAnyOrder
                    listOf("jf-mach-1", "jf-mach-2")
                restarted.stop()
            }
        }

        test("rejects non-admin user, logs out temporary session, and stores nothing") {
            val state = MockJellyfinQuickConnectState(authenticated = true, isAdmin = false)
            createQuickConnectHarness(state = state).use { harness ->
                val (adminKey, _) = seedAdminAndUserKeys(harness)
                testApplication {
                    setupQcApp(harness)

                    val started =
                        MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(
                            client
                                .post("/api/v1/admin/jellyfin/quick-connect") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                                }.bodyAsText(),
                        )

                    val pollResp =
                        client.get("/api/v1/admin/jellyfin/quick-connect/${started.attemptId}") {
                            header("X-Api-Key", adminKey)
                        }
                    pollResp.status shouldBe HttpStatusCode.OK
                    val poll = MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(pollResp.bodyAsText())
                    poll.status shouldBe JellyfinQuickConnectStatus.NOT_ADMIN
                    poll.message.shouldNotBeNull() shouldContain "administrator"

                    state.logoutCalls.get() shouldBe 1
                    harness.serverRepo.findAll().shouldBeRight() shouldHaveSize 0
                    harness.registry.runtimes shouldHaveSize 0
                }
            }
        }

        test("logs out temporary session on API key creation/lookup failure and handles disabled/expired/invalid/unreachable cases") {
            val state = MockJellyfinQuickConnectState()
            createQuickConnectHarness(state = state).use { harness ->
                val (adminKey, _) = seedAdminAndUserKeys(harness)
                testApplication {
                    setupQcApp(harness)

                    // Invalid URLs -> 400 ValidationError
                    listOf(
                        "",
                        "ftp://jf.local:8096",
                        "http://user:pass@jf.local:8096",
                        "http://jf.local:8096?foo=bar",
                    ).forEach { badUrl ->
                        val badResp =
                            client.post("/api/v1/admin/jellyfin/quick-connect") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody(MiruJson.encodeToString(JellyfinQuickConnectStartRequest(badUrl)))
                            }
                        badResp.status shouldBe HttpStatusCode.BadRequest
                    }

                    // Non-Jellyfin URL -> 400 ValidationError
                    state.nonJellyfin = true
                    val nonJfResp =
                        client.post("/api/v1/admin/jellyfin/quick-connect") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                        }
                    nonJfResp.status shouldBe HttpStatusCode.BadRequest
                    state.nonJellyfin = false

                    // Unreachable URL -> 502 UpstreamUnavailable
                    state.reachable = false
                    client
                        .post("/api/v1/admin/jellyfin/quick-connect") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                        }.status shouldBe HttpStatusCode.BadGateway
                    state.reachable = true

                    // Quick Connect disabled -> 409 Conflict with Dashboard guidance
                    state.quickConnectEnabled = false
                    val disabledResp =
                        client.post("/api/v1/admin/jellyfin/quick-connect") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                        }
                    disabledResp.status shouldBe HttpStatusCode.Conflict
                    MiruJson.decodeFromString<ProblemDetails>(disabledResp.bodyAsText()).detail shouldContain
                        "Jellyfin Dashboard -> General -> Enable Quick Connect"
                    state.quickConnectEnabled = true

                    // Unknown attemptId -> 404 NotFound, blank attemptId -> 400
                    client.get("/api/v1/admin/jellyfin/quick-connect/missing-id") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.NotFound
                    client.get("/api/v1/admin/jellyfin/quick-connect/%20%20") { header("X-Api-Key", adminKey) }.status shouldBe
                        HttpStatusCode.BadRequest

                    // 404 from /QuickConnect/Connect -> EXPIRED
                    val expStart =
                        MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(
                            client
                                .post("/api/v1/admin/jellyfin/quick-connect") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                                }.bodyAsText(),
                        )
                    state.expired = true
                    val expPoll =
                        MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(
                            client.get("/api/v1/admin/jellyfin/quick-connect/${expStart.attemptId}") {
                                header("X-Api-Key", adminKey)
                            }.bodyAsText(),
                        )
                    expPoll.status shouldBe JellyfinQuickConnectStatus.EXPIRED
                    expPoll.message.shouldNotBeNull() shouldContain "expired"
                    state.expired = false

                    // TTL elapsed -> EXPIRED
                    val ttlStart =
                        MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(
                            client
                                .post("/api/v1/admin/jellyfin/quick-connect") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                                }.bodyAsText(),
                        )
                    harness.nowMs.addAndGet(11 * 60 * 1000L)
                    val ttlPoll =
                        MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(
                            client.get("/api/v1/admin/jellyfin/quick-connect/${ttlStart.attemptId}") {
                                header("X-Api-Key", adminKey)
                            }.bodyAsText(),
                        )
                    ttlPoll.status shouldBe JellyfinQuickConnectStatus.EXPIRED

                    // Key creation failure still logs out temp session
                    state.authenticated = true
                    state.failCreateKey = true
                    val createFailStart =
                        MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(
                            client
                                .post("/api/v1/admin/jellyfin/quick-connect") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                                }.bodyAsText(),
                        )
                    val createFailPoll =
                        MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(
                            client.get("/api/v1/admin/jellyfin/quick-connect/${createFailStart.attemptId}") {
                                header("X-Api-Key", adminKey)
                            }.bodyAsText(),
                        )
                    createFailPoll.status shouldBe JellyfinQuickConnectStatus.FAILED
                    state.logoutCalls.get() shouldBe 1
                    state.failCreateKey = false

                    // Missing new Miru key (only older Miru key exists) -> FAILED + temp logout
                    state.omitCreatedKeyInList = true
                    state.includeOlderMiruKey = true
                    val missingKeyStart =
                        MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(
                            client
                                .post("/api/v1/admin/jellyfin/quick-connect") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                                }.bodyAsText(),
                        )
                    val missingKeyPoll =
                        MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(
                            client.get("/api/v1/admin/jellyfin/quick-connect/${missingKeyStart.attemptId}") {
                                header("X-Api-Key", adminKey)
                            }.bodyAsText(),
                        )
                    missingKeyPoll.status shouldBe JellyfinQuickConnectStatus.FAILED
                    state.logoutCalls.get() shouldBe 2
                    harness.serverRepo.findAll().shouldBeRight() shouldHaveSize 0
                    state.omitCreatedKeyInList = false

                    // Listing the keys fails before Miru asks for one -> FAILED, no key created, temp logout
                    state.failListKeys = true
                    val createCallsBefore = state.createKeyCalls.get()
                    val listFailStart =
                        MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(
                            client
                                .post("/api/v1/admin/jellyfin/quick-connect") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                                }.bodyAsText(),
                        )
                    val listFailPoll =
                        MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(
                            client.get("/api/v1/admin/jellyfin/quick-connect/${listFailStart.attemptId}") {
                                header("X-Api-Key", adminKey)
                            }.bodyAsText(),
                        )
                    listFailPoll.status shouldBe JellyfinQuickConnectStatus.FAILED
                    listFailPoll.message.shouldNotBeNull() shouldContain "list the API keys"
                    state.createKeyCalls.get() shouldBe createCallsBefore
                    state.logoutCalls.get() shouldBe 3
                    harness.serverRepo.findAll().shouldBeRight() shouldHaveSize 0
                }
            }
        }

        test("uses the newest new Miru key when another Miru key appears at the same moment") {
            val state =
                MockJellyfinQuickConnectState(authenticated = true, includeOlderMiruKey = true).apply {
                    concurrentMiruKey = "concurrent-miru-key"
                }
            createQuickConnectHarness(state = state).use { harness ->
                val (adminKey, _) = seedAdminAndUserKeys(harness)
                testApplication {
                    setupQcApp(harness)

                    val started =
                        MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(
                            client
                                .post("/api/v1/admin/jellyfin/quick-connect") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                                }.bodyAsText(),
                        )
                    val poll =
                        MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(
                            client.get("/api/v1/admin/jellyfin/quick-connect/${started.attemptId}") {
                                header("X-Api-Key", adminKey)
                            }.bodyAsText(),
                        )
                    poll.status shouldBe JellyfinQuickConnectStatus.AUTHORIZED

                    // Both keys are new; Jellyfin dates Miru's own key later, so it wins
                    val saved = harness.serverRepo.findByMachineId("jf-mach-1").shouldBeRight().shouldNotBeNull()
                    CredentialCrypto
                        .decrypt(
                            saved.encryptedToken.shouldNotBeNull(),
                            JF_TEST_ENCRYPTION_KEY,
                            CredentialPurpose.MEDIA_SERVER_TOKEN,
                            recordId = "jf-mach-1",
                        ).shouldBeRight() shouldBe
                        RAW_NEW_API_KEY
                    state.logoutCalls.get() shouldBe 1
                }
            }
        }

        test("disables Quick Connect setup without MIRU_ENCRYPTION_KEY and rejects env-managed server overwrite with 409") {
            createQuickConnectHarness(encryptionKey = null).use { noKeyHarness ->
                val (adminKey, _) = seedAdminAndUserKeys(noKeyHarness)
                testApplication {
                    setupQcApp(noKeyHarness)

                    val status =
                        MiruJson.decodeFromString<AdminServersResponse>(
                            client.get("/api/v1/admin/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    status.encryptionKeyConfigured shouldBe false
                    status.servers shouldHaveSize 0

                    val startResp =
                        client.post("/api/v1/admin/jellyfin/quick-connect") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                        }
                    startResp.status shouldBe HttpStatusCode.BadRequest
                    MiruJson.decodeFromString<ProblemDetails>(startResp.bodyAsText()).detail shouldContain "MIRU_ENCRYPTION_KEY"
                }
            }

            val envConfig =
                MediaServersConfig(
                    websocketEnabled = false,
                    servers =
                        listOf(
                            DeclaredMediaServerConfig(
                                key = "STUDIO",
                                serverType = "jellyfin",
                                baseUrl = "http://env-jellyfin.local:8096",
                                token = "env-jf-key",
                            ),
                        ),
                )
            val envState = MockJellyfinQuickConnectState(authenticated = true)
            createQuickConnectHarness(mediaServersConfig = envConfig, state = envState).use { envHarness ->
                envHarness.registry.bootConfiguredServers()
                val (adminKey, _) = seedAdminAndUserKeys(envHarness)
                testApplication {
                    setupQcApp(envHarness)

                    val adminServers =
                        MiruJson.decodeFromString<AdminServersResponse>(
                            client.get("/api/v1/admin/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    val envServer = adminServers.servers.single()
                    envServer.credentialSource shouldBe CredentialSource.ENV_OVERRIDE
                    envServer.envManaged shouldBe true
                    envServer.envKey shouldBe "STUDIO"
                    envServer.reachable shouldBe true
                    envServer.baseUrl shouldBe "http://env-jellyfin.local:8096"

                    val started =
                        MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(
                            client
                                .post("/api/v1/admin/jellyfin/quick-connect") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                                }.bodyAsText(),
                        )
                    val pollResp =
                        client.get("/api/v1/admin/jellyfin/quick-connect/${started.attemptId}") {
                            header("X-Api-Key", adminKey)
                        }
                    pollResp.status shouldBe HttpStatusCode.Conflict
                    MiruJson.decodeFromString<ProblemDetails>(pollResp.bodyAsText()).detail shouldContain
                        "MEDIA_SERVER_STUDIO_*"
                    // Newly minted Jellyfin API key was cleaned up when persistAndActivate rejected the overwrite
                    envState.deletedKeys shouldContain RAW_NEW_API_KEY
                }
            }
        }

        test("validates externalUrl on Quick Connect start, persists it on completion, and preserves it when omitted on reconnect") {
            val state = MockJellyfinQuickConnectState(authenticated = false)
            createQuickConnectHarness(state = state).use { harness ->
                val (adminKey, _) = seedAdminAndUserKeys(harness)
                testApplication {
                    setupQcApp(harness)

                    val invalidResp =
                        client.post("/api/v1/admin/jellyfin/quick-connect") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"$MOCK_JF_URL","externalUrl":"ftp://invalid.example.com"}""")
                        }
                    invalidResp.status shouldBe HttpStatusCode.BadRequest
                    val invalidProblem = MiruJson.decodeFromString<ProblemDetails>(invalidResp.bodyAsText())
                    invalidProblem.errors.shouldNotBeNull() shouldContainKey "externalUrl"

                    val startResp =
                        client.post("/api/v1/admin/jellyfin/quick-connect") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"$MOCK_JF_URL","externalUrl":"  https://media.example.com/jellyfin/  "}""")
                        }
                    startResp.status shouldBe HttpStatusCode.OK
                    val started = MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(startResp.bodyAsText())

                    state.authenticated = true
                    val pollResp =
                        client.get("/api/v1/admin/jellyfin/quick-connect/${started.attemptId}") {
                            header("X-Api-Key", adminKey)
                        }
                    pollResp.status shouldBe HttpStatusCode.OK
                    val poll = MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(pollResp.bodyAsText())
                    poll.status shouldBe JellyfinQuickConnectStatus.AUTHORIZED

                    val statusAfterConnect =
                        MiruJson.decodeFromString<AdminServersResponse>(
                            client.get("/api/v1/admin/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    statusAfterConnect.servers.single().externalUrl shouldBe "https://media.example.com/jellyfin"

                    // Reconnect without externalUrl must preserve existing externalUrl
                    state.authenticated = false
                    state.issuedApiKey = "rotated-jf-key-ext"
                    val reconnectStart =
                        MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(
                            client
                                .post("/api/v1/admin/jellyfin/quick-connect") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                                }.bodyAsText(),
                        )
                    state.authenticated = true
                    val reconnectPoll =
                        MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(
                            client
                                .get("/api/v1/admin/jellyfin/quick-connect/${reconnectStart.attemptId}") {
                                    header("X-Api-Key", adminKey)
                                }.bodyAsText(),
                        )
                    reconnectPoll.status shouldBe JellyfinQuickConnectStatus.AUTHORIZED
                    harness.serverRepo.findByMachineId("jf-mach-1").shouldBeRight()?.externalUrl shouldBe
                        "https://media.example.com/jellyfin"
                }
            }
        }

        test("never sends previous stored Jellyfin API key to a different origin when reconnecting with a matching machineId") {
            val state = MockJellyfinQuickConnectState(authenticated = true)
            createQuickConnectHarness(state = state).use { harness ->
                val (adminKey, _) = seedAdminAndUserKeys(harness)
                val encryptedExistingKey =
                    CredentialCrypto
                        .encrypt(
                            plaintext = "victim-stored-jf-api-key",
                            encryptionKey = JF_TEST_ENCRYPTION_KEY,
                            purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                            recordId = "jf-mach-1",
                        ).shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-victim-jf",
                            name = "Real Jellyfin",
                            serverType = "jellyfin",
                            machineId = "jf-mach-1",
                            baseUrl = "http://192.168.1.75:8096",
                            encryptedToken = encryptedExistingKey,
                            clientIdentifier = "orig-device-id",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                testApplication {
                    setupQcApp(harness)
                    val spoofedBaseUrl = "http://192.168.1.200:8096"
                    val startResp =
                        client.post("/api/v1/admin/jellyfin/quick-connect") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"$spoofedBaseUrl"}""")
                        }
                    startResp.status shouldBe HttpStatusCode.OK
                    val started = MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(startResp.bodyAsText())

                    val pollResp =
                        client.get("/api/v1/admin/jellyfin/quick-connect/${started.attemptId}") {
                            header("X-Api-Key", adminKey)
                        }
                    pollResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(pollResp.bodyAsText()).status shouldBe
                        JellyfinQuickConnectStatus.AUTHORIZED

                    // Previous key must NEVER be sent to the new/spoofed host
                    state.deletedKeyRequests.none { (host, key, _) ->
                        host == "192.168.1.200" && key == "victim-stored-jf-api-key"
                    } shouldBe true
                    // Revocation targets only the original stored server origin using the previous key itself
                    state.deletedKeyRequests.any { (host, key, auth) ->
                        host == "192.168.1.75" &&
                            key == "victim-stored-jf-api-key" &&
                            auth.contains("""Token="victim-stored-jf-api-key"""")
                    } shouldBe true
                }
            }
        }

        test("enforces cross-admin attempt isolation, SSRF baseUrl validation, and probe rate limiting") {
            val state = MockJellyfinQuickConnectState(authenticated = false)
            createQuickConnectHarness(state = state).use { harness ->
                val (adminAKey, _) = seedAdminAndUserKeys(harness)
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
                    setupQcApp(harness)

                    // SSRF metadata/non-canonical URLs rejected
                    for (badUrl in listOf(
                        "http://169.254.169.254",
                        "http://[fd00:ec2::254]",
                        "http://100.100.100.200",
                        "http://metadata.google.internal",
                        "http://2130706433:8096",
                    )) {
                        client
                            .post("/api/v1/admin/jellyfin/quick-connect") {
                                header("X-Api-Key", adminAKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"baseUrl":"$badUrl"}""")
                            }.status shouldBe HttpStatusCode.BadRequest
                    }

                    // Admin A starts attempt; Admin B cannot poll it
                    val started =
                        MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(
                            client
                                .post("/api/v1/admin/jellyfin/quick-connect") {
                                    header("X-Api-Key", adminAKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"baseUrl":"$MOCK_JF_URL"}""")
                                }.bodyAsText(),
                        )
                    client
                        .get("/api/v1/admin/jellyfin/quick-connect/${started.attemptId}") {
                            header("X-Api-Key", adminBKey)
                        }.status shouldBe HttpStatusCode.NotFound
                    client
                        .get("/api/v1/admin/jellyfin/quick-connect/${started.attemptId}") {
                            header("X-Api-Key", adminAKey)
                        }.status shouldBe HttpStatusCode.OK
                }
            }

            // Per-admin probe rate limiter enforces 429 TooManyRequests
            val nowMs = AtomicLong(1_000L)
            val limiter = AdminProbeRateLimiter(maxRequestsPerWindow = 2, windowMs = 60_000L, clock = { nowMs.get() })
            limiter.checkAndRecord("jellyfin-quick-connect", "admin-1").shouldBeRight()
            limiter.checkAndRecord("jellyfin-quick-connect", "admin-1").shouldBeRight()
            limiter.checkAndRecord("jellyfin-quick-connect", "admin-1").isLeft() shouldBe true
            limiter.checkAndRecord("jellyfin-quick-connect", "admin-2").shouldBeRight()
            nowMs.addAndGet(60_001L)
            limiter.checkAndRecord("jellyfin-quick-connect", "admin-1").shouldBeRight()
        }

        test("supports two-phase deferSave Quick Connect with probing, exclusions, and cancel cleanup") {
            val state = MockJellyfinQuickConnectState(authenticated = true).apply { failLibraries = true }
            createQuickConnectHarness(state = state).use { harness ->
                val (adminKey, userKey) = seedAdminAndUserKeys(harness)
                testApplication {
                    setupQcApp(harness)

                    // 1. Start with deferSave=true -> poll enters LIBRARIES_READY with graceful unavailable fallback
                    val startRes =
                        client.post("/api/v1/admin/jellyfin/quick-connect") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"baseUrl":"$MOCK_JF_URL","deferSave":true}""")
                        }
                    startRes.status shouldBe HttpStatusCode.OK
                    val started = MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(startRes.bodyAsText())

                    val pollRes =
                        client.get("/api/v1/admin/jellyfin/quick-connect/${started.attemptId}") {
                            header("X-Api-Key", adminKey)
                        }
                    pollRes.status shouldBe HttpStatusCode.OK
                    val readyBody = pollRes.bodyAsText()
                    readyBody shouldNotContain RAW_NEW_API_KEY
                    readyBody shouldNotContain RAW_QC_SECRET
                    val ready = MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(readyBody)
                    ready.status shouldBe JellyfinQuickConnectStatus.LIBRARIES_READY
                    ready.librariesFetchUnavailable shouldBe true
                    ready.libraries shouldBe emptyList()
                    // Server is not yet persisted in DB while awaiting library confirmation
                    harness.serverRepo.findAll().shouldBeRight() shouldHaveSize 0

                    // 2. Rescan succeeds after upstream recovers
                    state.failLibraries = false
                    val rescanRes =
                        client.post("/api/v1/admin/jellyfin/quick-connect/${started.attemptId}/libraries") {
                            header("X-Api-Key", adminKey)
                        }
                    rescanRes.status shouldBe HttpStatusCode.OK
                    val rescanned = MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(rescanRes.bodyAsText())
                    rescanned.status shouldBe JellyfinQuickConnectStatus.LIBRARIES_READY
                    rescanned.librariesFetchUnavailable shouldBe false
                    rescanned.libraries
                        .shouldNotBeNull()
                        .map { Triple(it.sectionKey, it.title, it.itemCount) } shouldContainExactlyInAnyOrder
                        listOf(
                            Triple("jf-sec-1", "Movies", 80),
                            Triple("jf-sec-2", "Shows", 15),
                            Triple("jf-sec-3", "Empty", 0),
                        )

                    // Viewer forbidden from completing or cancelling
                    client
                        .post("/api/v1/admin/jellyfin/quick-connect/${started.attemptId}/complete") {
                            header("X-Api-Key", userKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"excludedSectionKeys":["jf-sec-3"]}""")
                        }.status shouldBe HttpStatusCode.Forbidden

                    // 3. Complete persists exclusions before activating runtime
                    val completeRes =
                        client.post("/api/v1/admin/jellyfin/quick-connect/${started.attemptId}/complete") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"excludedSectionKeys":["jf-sec-3"]}""")
                        }
                    completeRes.status shouldBe HttpStatusCode.OK
                    val completed = MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(completeRes.bodyAsText())
                    completed.status shouldBe JellyfinQuickConnectStatus.AUTHORIZED
                    completed.excludedLibraryCount shouldBe 1
                    val savedId = completed.serverId.shouldNotBeNull()
                    harness.exclusionRepo.findByServer(savedId).shouldBeRight() shouldBe setOf("jf-sec-3")

                    // 4. Start a second deferSave attempt (reconnect) -> pre-populates existing exclusions, then cancel revokes pending key
                    state.issuedApiKey = "raw-jellyfin-cancelled-key"
                    val cancelStart =
                        MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(
                            client
                                .post("/api/v1/admin/jellyfin/quick-connect") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"baseUrl":"$MOCK_JF_URL","deferSave":true}""")
                                }.bodyAsText(),
                        )
                    val reconnectReady =
                        MiruJson.decodeFromString<JellyfinQuickConnectPollResponse>(
                            client
                                .get("/api/v1/admin/jellyfin/quick-connect/${cancelStart.attemptId}") {
                                    header("X-Api-Key", adminKey)
                                }.bodyAsText(),
                        )
                    reconnectReady.status shouldBe JellyfinQuickConnectStatus.LIBRARIES_READY
                    reconnectReady.existingExcludedSectionKeys shouldBe listOf("jf-sec-3")

                    val cancelRes =
                        client.delete("/api/v1/admin/jellyfin/quick-connect/${cancelStart.attemptId}") {
                            header("X-Api-Key", adminKey)
                        }
                    cancelRes.status shouldBe HttpStatusCode.NoContent
                    state.deletedKeys shouldContain "raw-jellyfin-cancelled-key"

                    // 5. Shutdown cleanupPendingAttempts revokes any remaining unconfirmed key
                    state.issuedApiKey = "raw-jellyfin-shutdown-key"
                    val shutdownStart =
                        MiruJson.decodeFromString<JellyfinQuickConnectStartResponse>(
                            client
                                .post("/api/v1/admin/jellyfin/quick-connect") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"baseUrl":"$MOCK_JF_URL","deferSave":true}""")
                                }.bodyAsText(),
                        )
                    client
                        .get("/api/v1/admin/jellyfin/quick-connect/${shutdownStart.attemptId}") {
                            header("X-Api-Key", adminKey)
                        }.status shouldBe HttpStatusCode.OK
                    harness.quickConnectService.cleanupPendingAttempts()
                    state.deletedKeys shouldContain "raw-jellyfin-shutdown-key"
                }
            }
        }
    })
