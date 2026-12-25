package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.runtime.ServerInstanceRuntime
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.jellyfin.toRuntimeOptions
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.toRuntimeOptions
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.auth.mediaServerSecretDecryptor
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.adapter.jellyfin.JellyfinConfig
import app.hononeko.miru.config.MetricsConfig
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.service.MediaServerOnboardingService
import app.hononeko.miru.service.MediaServerStatusService
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.cookie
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.MediaRouteDeps

private const val CONNECT_ENC_KEY = "manual-connect-test-encryption-key-32c"
private const val CONNECT_SESSION_SECRET = "manual-connect-session-secret-32-chars"
private const val VALID_PLEX_TOKEN = "plex-super-secret-manual-token-991"
private const val VALID_JF_API_KEY = "jf-super-secret-manual-api-key-772"

private val SAFE_LAN_DNS =
    DnsResolver { host ->
        when (host) {
            "ssrf-rebind.internal" -> listOf(InetAddress.getByName("169.254.169.254"))
            "missing.invalid" -> throw UnknownHostException(host)
            else -> listOf(InetAddress.getByName("192.168.1.50"))
        }
    }

private data class ManualConnectAuth(
    val adminCookie: String,
    val adminKey: String,
    val viewerKey: String,
)

private class ManualConnectHarness(
    val dir: Path,
    val handle: DatabaseHandle,
    val serverRepo: CachingMediaServerRepository,
    val authService: AuthService,
    val plexRuntime: ServerInstanceRuntime,
    val jfRuntime: ServerInstanceRuntime,
    val registry: MediaServerRegistry,
    val statusService: MediaServerStatusService,
    val onboardingService: MediaServerOnboardingService,
    val appConfig: AppConfig,
    val probeCount: AtomicInteger,
) : AutoCloseable {
    fun seedAuth(): ManualConnectAuth =
        runBlocking {
            val admin = authService.setupInitialAdmin("admin", "AdminPassword123!").shouldBeRight()
            val viewer = authService.createAccount("viewer", "ViewerPassword123!", role = MiruRole.USER).shouldBeRight()
            val adminKey =
                authService
                    .createApiKey(accountId = admin.principal.accountId, name = "admin-key", role = MiruRole.ADMIN)
                    .shouldBeRight()
                    .rawKey
            val viewerKey =
                authService
                    .createApiKey(accountId = viewer.account.id, name = "viewer-key", role = MiruRole.USER)
                    .shouldBeRight()
                    .rawKey
            ManualConnectAuth(adminCookie = admin.signedToken, adminKey = adminKey, viewerKey = viewerKey)
        }

    fun setupInto(
        builder: ApplicationTestBuilder,
        leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    ) {
        builder.application {
            miruModule(
                config = appConfig,
                serverOptions = HttpServerOptions(leadershipState = leadershipState),
                auth = AuthRouteDeps(authService = authService),
                media =
                    MediaRouteDeps(
                    mediaServerRegistry = registry,
                    mediaServerStatusService = statusService,
                    mediaServerOnboardingService = onboardingService,
                    ),
            )
        }
    }

    override fun close() {
        runCatching { runBlocking { registry.stop() } }.fold(onSuccess = {}, onFailure = {})
        handle.close()
        dir.toFile().deleteRecursively()
    }
}

private fun createManualConnectHarness(
    encryptionKey: String? = CONNECT_ENC_KEY,
    plexConfig: PlexConfig = PlexConfig(websocketEnabled = false),
    jfConfig: JellyfinConfig = JellyfinConfig(websocketEnabled = false),
    dnsResolver: DnsResolver = SAFE_LAN_DNS,
    probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    clock: () -> Long = { 1_700_000_010_000L },
    plexHandler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { req ->
        val token = req.headers["X-Plex-Token"]
        when {
            token != VALID_PLEX_TOKEN && token != "plex-rotated-token-444" ->
                respond("Unauthorized", status = HttpStatusCode.Unauthorized)
            req.url.encodedPath == "/" ->
                respond(
                    """{"MediaContainer":{"machineIdentifier":"plex-mid-101","friendlyName":"Upstream Plex","version":"1.41"}}""",
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            else ->
                respond(
                    """{"MediaContainer":{"size":0}}""",
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
        }
    },
    jfHandler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { req ->
        val authHeader = req.headers[HttpHeaders.Authorization].orEmpty()
        val hasValidKey = authHeader.contains("""Token="$VALID_JF_API_KEY"""")
        when {
            !hasValidKey -> respond("Unauthorized", status = HttpStatusCode.Unauthorized)
            req.url.encodedPath == "/System/Info" ->
                respond(
                    """{"Id":"jf-mid-202","ServerName":"Studio Jellyfin","Version":"10.10.3"}""",
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            else ->
                respond("[]", headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }
    },
): ManualConnectHarness {
    val dir = Files.createTempDirectory("miru-manual-connect-test-")
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
    val serverRepo = CachingMediaServerRepository(ExposedMediaServerRepository(handle))
    val userRepo = ExposedUserRepository(handle)
    val accountRepo = ExposedAuthAccountRepository(handle)
    val authService =
        AuthService(
            accountRepository = accountRepo,
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = userRepo,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(iterations = 1, memoryKb = 1024, parallelism = 1)),
            authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = CONNECT_SESSION_SECRET),
        )
    val probeCount = AtomicInteger(0)
    val plexProvider =
        PlexMediaServerProvider(
            httpClientEngineFactory = {
                MockEngine { req ->
                    probeCount.incrementAndGet()
                    plexHandler(req)
                }
            },
            plexTvBaseUrl = "https://plex.tv",
        )
    val jfProvider =
        JellyfinMediaServerProvider(
            httpClientEngineFactory = {
                MockEngine { req ->
                    probeCount.incrementAndGet()
                    jfHandler(req)
                }
            },
        )
    val decryptor = mediaServerSecretDecryptor(encryptionKey)
    val plexRuntime =
        ServerInstanceRuntime(
            provider = plexProvider,
            options = plexConfig.toRuntimeOptions(),
            databaseHandle = handle,
            sessionConfig = SessionConfig(),
            mediaServerRepository = serverRepo,
            secretDecryptor = decryptor,
        )
    val jfRuntime =
        ServerInstanceRuntime(
            provider = jfProvider,
            options = jfConfig.toRuntimeOptions(),
            databaseHandle = handle,
            sessionConfig = SessionConfig(),
            mediaServerRepository = serverRepo,
            secretDecryptor = decryptor,
        )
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
    val onboardingService =
        MediaServerOnboardingService(
            mediaServerRegistry = registry,
            mediaServerRepository = serverRepo,
            encryptionKey = encryptionKey,
            clock = clock,
            dnsResolver = dnsResolver,
            probeRateLimiter = probeRateLimiter,
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(":memory:"),
            session = SessionConfig(),
            auth = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = CONNECT_SESSION_SECRET),
            security = SecurityConfig(encryptionKey = encryptionKey),
            metrics = MetricsConfig(enabled = false),
        )
    return ManualConnectHarness(
        dir = dir,
        handle = handle,
        serverRepo = serverRepo,
        authService = authService,
        plexRuntime = plexRuntime,
        jfRuntime = jfRuntime,
        registry = registry,
        statusService = statusService,
        onboardingService = onboardingService,
        appConfig = appConfig,
        probeCount = probeCount,
    )
}

class MediaServerManualConnectTest :
    FunSpec({
        test(
            "POST /api/v1/admin/servers/connect connects Plex and Jellyfin, encrypts tokens at rest, " +
                "hot-activates runtimes, survives restart, and redacts secrets",
        ) {
            createManualConnectHarness().use { h ->
                val auth = h.seedAuth()
                val statusNotifications = AtomicInteger(0)
                val statusCollector =
                    launch(Dispatchers.Unconfined) {
                        h.registry.serverStatusChanges.collect { statusNotifications.incrementAndGet() }
                    }
                val logAppender = ListAppender<ILoggingEvent>()
                logAppender.start()
                val onboardingLogger = LoggerFactory.getLogger(MediaServerOnboardingService::class.java) as Logger
                onboardingLogger.addAppender(logAppender)

                try {
                    val reqDto =
                        ConnectMediaServerRequest(
                            serverType = "plex",
                            baseUrl = "http://plex.lan:32400/",
                            token = VALID_PLEX_TOKEN,
                            externalUrl = "https://app.plex.tv/",
                            slug = "Plex-Main",
                            name = "Home Plex 4K",
                        )
                    reqDto.toString() shouldNotContain VALID_PLEX_TOKEN
                    reqDto.toString() shouldContain "token=***"

                    lateinit var plexRespDto: ConnectMediaServerResponse
                    lateinit var jfRespDto: ConnectMediaServerResponse

                    testApplication {
                        h.setupInto(this)

                        // 1. Connect Plex via ADMIN API key with custom slug, externalUrl, and display-name override
                        val plexResp =
                            client.post("/api/v1/admin/servers/connect") {
                                header("X-Api-Key", auth.adminKey)
                                contentType(ContentType.Application.Json)
                                setBody(MiruJson.encodeToString(reqDto))
                            }
                        plexResp.status shouldBe HttpStatusCode.OK
                        val plexBody = plexResp.bodyAsText()
                        plexBody shouldNotContain VALID_PLEX_TOKEN
                        plexRespDto = MiruJson.decodeFromString(plexBody)
                        plexRespDto.serverType shouldBe "plex"
                        plexRespDto.serverName shouldBe "Home Plex 4K"
                        plexRespDto.slug shouldBe "plex-main"
                        plexRespDto.machineId shouldBe "plex-mid-101"
                        plexRespDto.baseUrl shouldBe "http://plex.lan:32400"
                        plexRespDto.externalUrl shouldBe "https://app.plex.tv"
                        plexRespDto.hotReloaded shouldBe true
                        plexRespDto.reachable shouldBe true
                        h.plexRuntime.isConfigured() shouldBe true
                        h.plexRuntime.currentMachineId() shouldBe "plex-mid-101"
                        h.plexRuntime.currentBaseUrl() shouldBe "http://plex.lan:32400"

                        // 2. Connect Jellyfin via ADMIN session cookie using defaults (upstream name + auto-generated slug)
                        val jfResp =
                            client.post("/api/v1/admin/servers/connect") {
                                cookie(SESSION_COOKIE_NAME, auth.adminCookie)
                                contentType(ContentType.Application.Json)
                                setBody(
                                    MiruJson.encodeToString(
                                        ConnectMediaServerRequest(
                                            serverType = "JELLYFIN",
                                            baseUrl = "http://jellyfin.lan:8096/",
                                            token = VALID_JF_API_KEY,
                                        ),
                                    ),
                                )
                            }
                        jfResp.status shouldBe HttpStatusCode.OK
                        val jfBody = jfResp.bodyAsText()
                        jfBody shouldNotContain VALID_JF_API_KEY
                        jfRespDto = MiruJson.decodeFromString(jfBody)
                        jfRespDto.serverType shouldBe "jellyfin"
                        jfRespDto.serverName shouldBe "Studio Jellyfin"
                        jfRespDto.slug shouldBe "studio-jellyfin"
                        jfRespDto.machineId shouldBe "jf-mid-202"
                        jfRespDto.baseUrl shouldBe "http://jellyfin.lan:8096"
                        jfRespDto.externalUrl.shouldBeNull()
                        jfRespDto.hotReloaded shouldBe true
                        jfRespDto.reachable shouldBe true
                        h.jfRuntime.isConfigured() shouldBe true
                        h.jfRuntime.currentMachineId() shouldBe "jf-mid-202"

                        // 3. Verify GET /api/v1/servers and /api/v1/admin/servers reflect custom name and slug
                        val adminList =
                            MiruJson.decodeFromString<AdminServersResponse>(
                                client.get("/api/v1/admin/servers") { header("X-Api-Key", auth.adminKey) }.bodyAsText(),
                            )
                        val plexAdmin = adminList.servers.first { it.id == plexRespDto.serverId }
                        plexAdmin.name shouldBe "Home Plex 4K"
                        plexAdmin.slug shouldBe "plex-main"
                        plexAdmin.reachable shouldBe true

                        val jfAdmin = adminList.servers.first { it.id == jfRespDto.serverId }
                        jfAdmin.name shouldBe "Studio Jellyfin"
                        jfAdmin.slug shouldBe "studio-jellyfin"
                        jfAdmin.reachable shouldBe true
                    }

                    // 4. Persisted tokens are AES-GCM encrypted (never plaintext) and decrypt cleanly with machineId AAD
                    val storedPlex = h.serverRepo.findById(plexRespDto.serverId).shouldBeRight().shouldNotBeNull()
                    val encPlex = storedPlex.encryptedToken.shouldNotBeNull()
                    encPlex shouldNotContain VALID_PLEX_TOKEN
                    CredentialCrypto
                        .decrypt(encPlex, CONNECT_ENC_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "plex-mid-101")
                        .shouldBeRight() shouldBe VALID_PLEX_TOKEN

                    val storedJf = h.serverRepo.findById(jfRespDto.serverId).shouldBeRight().shouldNotBeNull()
                    val encJf = storedJf.encryptedToken.shouldNotBeNull()
                    encJf shouldNotContain VALID_JF_API_KEY
                    CredentialCrypto
                        .decrypt(encJf, CONNECT_ENC_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "jf-mid-202")
                        .shouldBeRight() shouldBe VALID_JF_API_KEY

                    // 5. Audit logs contain action metadata and zero raw tokens
                    val logs = logAppender.list.map { it.formattedMessage }
                    logs.any {
                        it.contains("action=connect_manual") &&
                            it.contains("serverId=${plexRespDto.serverId}") &&
                            it.contains("slug=plex-main")
                    } shouldBe true
                    logs.none { it.contains(VALID_PLEX_TOKEN) || it.contains(VALID_JF_API_KEY) } shouldBe true
                    (statusNotifications.get() >= 2) shouldBe true

                    // 6. Fresh runtime instances survive restart by booting from encrypted DB rows
                    val restartedPlex =
                        ServerInstanceRuntime(
                            provider = PlexMediaServerProvider(httpClientEngineFactory = { MockEngine { respond("{}") } }),
                            options = PlexConfig(websocketEnabled = false).toRuntimeOptions(),
                            databaseHandle = h.handle,
                            mediaServerRepository = h.serverRepo,
                            secretDecryptor = mediaServerSecretDecryptor(CONNECT_ENC_KEY),
                        )
                    try {
                        restartedPlex.initialize().shouldBeRight() shouldBe true
                        restartedPlex.currentMachineId() shouldBe "plex-mid-101"
                        restartedPlex.cachedServerIdOrNull() shouldBe plexRespDto.serverId
                    } finally {
                        restartedPlex.stop()
                    }
                } finally {
                    statusCollector.cancel()
                    onboardingLogger.detachAppender(logAppender)
                }
            }
        }

        test("POST /api/v1/admin/servers/connect reconnects existing machineId in place and enforces slug uniqueness") {
            createManualConnectHarness().use { h ->
                val auth = h.seedAuth()
                testApplication {
                    h.setupInto(this)

                    // Initial Plex + Jellyfin connections (Plex with custom display name)
                    val firstPlex =
                        MiruJson.decodeFromString<ConnectMediaServerResponse>(
                            client.post("/api/v1/admin/servers/connect") {
                                header("X-Api-Key", auth.adminKey)
                                contentType(ContentType.Application.Json)
                                setBody(
                                    MiruJson.encodeToString(
                                        ConnectMediaServerRequest(
                                            serverType = "plex",
                                            baseUrl = "http://plex-1.lan:32400",
                                            token = VALID_PLEX_TOKEN,
                                            externalUrl = "https://plex.example.com",
                                            slug = "plex-primary",
                                            name = "Living Room Plex",
                                        ),
                                    ),
                                )
                            }.also { it.status shouldBe HttpStatusCode.OK }.bodyAsText(),
                        )
                    firstPlex.serverName shouldBe "Living Room Plex"
                    val firstJf =
                        MiruJson.decodeFromString<ConnectMediaServerResponse>(
                            client.post("/api/v1/admin/servers/connect") {
                                header("X-Api-Key", auth.adminKey)
                                contentType(ContentType.Application.Json)
                                setBody(
                                    MiruJson.encodeToString(
                                        ConnectMediaServerRequest(
                                            serverType = "jellyfin",
                                            baseUrl = "http://jf-1.lan:8096",
                                            token = VALID_JF_API_KEY,
                                            slug = "jf-primary",
                                        ),
                                    ),
                                )
                            }.also { it.status shouldBe HttpStatusCode.OK }.bodyAsText(),
                        )

                    // Reconnect Plex with rotated token & new baseUrl, omitting name, slug & externalUrl
                    // -> preserves custom name, id, slug, externalUrl
                    val reconnected =
                        MiruJson.decodeFromString<ConnectMediaServerResponse>(
                            client.post("/api/v1/admin/servers/connect") {
                                header("X-Api-Key", auth.adminKey)
                                contentType(ContentType.Application.Json)
                                setBody(
                                    MiruJson.encodeToString(
                                        ConnectMediaServerRequest(
                                            serverType = "plex",
                                            baseUrl = "http://plex-2.lan:32400",
                                            token = "plex-rotated-token-444",
                                        ),
                                    ),
                                )
                            }.also { it.status shouldBe HttpStatusCode.OK }.bodyAsText(),
                        )
                    reconnected.serverId shouldBe firstPlex.serverId
                    reconnected.serverName shouldBe "Living Room Plex"
                    reconnected.slug shouldBe "plex-primary"
                    reconnected.baseUrl shouldBe "http://plex-2.lan:32400"
                    reconnected.externalUrl shouldBe "https://plex.example.com"
                    h.serverRepo.findAll().shouldBeRight() shouldHaveSize 2

                    // Reconnect Plex with explicit new slug and explicit new name -> updates both in place
                    val renamedSlug =
                        MiruJson.decodeFromString<ConnectMediaServerResponse>(
                            client.post("/api/v1/admin/servers/connect") {
                                header("X-Api-Key", auth.adminKey)
                                contentType(ContentType.Application.Json)
                                setBody(
                                    MiruJson.encodeToString(
                                        ConnectMediaServerRequest(
                                            serverType = "plex",
                                            baseUrl = "http://plex-2.lan:32400",
                                            token = "plex-rotated-token-444",
                                            slug = "plex-renamed",
                                            name = "Theater Plex",
                                        ),
                                    ),
                                )
                            }.also { it.status shouldBe HttpStatusCode.OK }.bodyAsText(),
                        )
                    renamedSlug.serverId shouldBe firstPlex.serverId
                    renamedSlug.serverName shouldBe "Theater Plex"
                    renamedSlug.slug shouldBe "plex-renamed"

                    // Reconnect Plex attempting to claim Jellyfin's slug -> 409 Conflict
                    val conflictResp =
                        client.post("/api/v1/admin/servers/connect") {
                            header("X-Api-Key", auth.adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    ConnectMediaServerRequest(
                                        serverType = "plex",
                                        baseUrl = "http://plex-2.lan:32400",
                                        token = "plex-rotated-token-444",
                                        slug = firstJf.slug,
                                    ),
                                ),
                            )
                        }
                    conflictResp.shouldBeProblem(HttpStatusCode.Conflict).detail shouldContain "already in use"
                    h.serverRepo.findById(firstPlex.serverId).shouldBeRight()?.slug shouldBe "plex-renamed"
                }
            }
        }

        test("POST /api/v1/admin/servers/connect enforces RBAC, input validation, SSRF blocks, and encryption key requirement") {
            createManualConnectHarness().use { h ->
                val auth = h.seedAuth()
                testApplication {
                    h.setupInto(this)

                    // 1. Unauthenticated -> 401; non-admin USER -> 403
                    client.post("/api/v1/admin/servers/connect") {
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(ConnectMediaServerRequest("plex", "http://plex.lan:32400", VALID_PLEX_TOKEN)))
                    }.status shouldBe HttpStatusCode.Unauthorized

                    client.post("/api/v1/admin/servers/connect") {
                        header("X-Api-Key", auth.viewerKey)
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(ConnectMediaServerRequest("plex", "http://plex.lan:32400", VALID_PLEX_TOKEN)))
                    }.status shouldBe HttpStatusCode.Forbidden

                    // 2. Invalid serverType, blank/control-char token, bad externalUrl, reserved slug, bad name -> 400
                    val multiInvalid =
                        client.post("/api/v1/admin/servers/connect") {
                            header("X-Api-Key", auth.adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    ConnectMediaServerRequest(
                                        serverType = "emby",
                                        baseUrl = "ftp://user:pass@plex.lan:32400?q=1",
                                        token = "bad\r\nheader-secret",
                                        externalUrl = "javascript:alert(1)",
                                        slug = "tautulli",
                                        name = "bad\u0000name",
                                    ),
                                ),
                            )
                        }
                    val multiProblem = multiInvalid.shouldBeProblem(HttpStatusCode.BadRequest)
                    multiProblem.errors.shouldNotBeNull().apply {
                        shouldContainKey("serverType")
                        shouldContainKey("baseUrl")
                        shouldContainKey("token")
                        shouldContainKey("externalUrl")
                        shouldContainKey("slug")
                        shouldContainKey("name")
                    }
                    multiProblem.detail shouldNotContain "header-secret"

                    // 3. SSRF-blocked literal IP, metadata hostname, and DNS-rebound IMDS IP -> 400 without probing upstream
                    val ssrfUrls =
                        listOf(
                            "http://169.254.169.254/latest/meta-data",
                            "http://metadata.google.internal",
                            "http://ssrf-rebind.internal:32400",
                        )
                    for (url in ssrfUrls) {
                        val resp =
                            client.post("/api/v1/admin/servers/connect") {
                                header("X-Api-Key", auth.adminKey)
                                contentType(ContentType.Application.Json)
                                setBody(MiruJson.encodeToString(ConnectMediaServerRequest("plex", url, VALID_PLEX_TOKEN)))
                            }
                        resp.shouldBeProblem(HttpStatusCode.BadRequest).errors.shouldNotBeNull() shouldContainKey "baseUrl"
                    }
                    h.probeCount.get() shouldBe 0

                    // 4. Unresolvable DNS host -> 502 Bad Gateway
                    client.post("/api/v1/admin/servers/connect") {
                        header("X-Api-Key", auth.adminKey)
                        contentType(ContentType.Application.Json)
                        setBody(
                            MiruJson.encodeToString(
                                ConnectMediaServerRequest("plex", "http://missing.invalid:32400", VALID_PLEX_TOKEN),
                            ),
                        )
                    }.shouldBeProblem(HttpStatusCode.BadGateway)
                    h.probeCount.get() shouldBe 0
                }
            }

            // 5. Missing MIRU_ENCRYPTION_KEY fails closed with 400 before probing upstream
            createManualConnectHarness(encryptionKey = null).use { h ->
                val auth = h.seedAuth()
                testApplication {
                    h.setupInto(this)
                    val resp =
                        client.post("/api/v1/admin/servers/connect") {
                            header("X-Api-Key", auth.adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    ConnectMediaServerRequest("plex", "http://plex.lan:32400", VALID_PLEX_TOKEN),
                                ),
                            )
                        }
                    resp.shouldBeProblem(HttpStatusCode.BadRequest)
                    h.probeCount.get() shouldBe 0
                }
            }
        }

        test("POST /api/v1/admin/servers/connect rejects invalid credentials, unknown machineId, rate limits, and follower mode") {
            val nowMs = AtomicLong(1_700_000_000_000L)
            val limiter = AdminProbeRateLimiter(maxRequestsPerWindow = 2, windowMs = 60_000L, clock = { nowMs.get() })

            // 1. Invalid credentials (401) -> 502 UpstreamAuthError, nothing persisted, token redacted
            createManualConnectHarness(probeRateLimiter = limiter).use { h ->
                val auth = h.seedAuth()
                testApplication {
                    h.setupInto(this)

                    val badToken = "wrong-secret-token-xyz"
                    val badAuthResp =
                        client.post("/api/v1/admin/servers/connect") {
                            header("X-Api-Key", auth.adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ConnectMediaServerRequest("plex", "http://plex.lan:32400", badToken)))
                        }
                    badAuthResp.status shouldBe HttpStatusCode.BadGateway
                    val badAuthText = badAuthResp.bodyAsText()
                    badAuthText shouldNotContain badToken
                    val badAuthProblem = MiruJson.decodeFromString<ProblemDetails>(badAuthText)
                    badAuthProblem.type shouldBe "https://miru.hononeko.app/errors/upstream-auth"
                    h.serverRepo.findAll().shouldBeRight() shouldHaveSize 0

                    // 2. Second probe also hits bad creds (consumes 2nd token in rate limit window)
                    client.post("/api/v1/admin/servers/connect") {
                        header("X-Api-Key", auth.adminKey)
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(ConnectMediaServerRequest("jellyfin", "http://jf.lan:8096", "wrong-jf-key")))
                    }.status shouldBe HttpStatusCode.BadGateway
                    val probesBeforeLimit = h.probeCount.get()

                    // 3. Third request within window -> 429 TooManyRequests with Retry-After, no upstream probe
                    val throttled =
                        client.post("/api/v1/admin/servers/connect") {
                            header("X-Api-Key", auth.adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ConnectMediaServerRequest("plex", "http://plex.lan:32400", VALID_PLEX_TOKEN)))
                        }
                    throttled.shouldBeProblem(HttpStatusCode.TooManyRequests)
                    throttled.headers[HttpHeaders.RetryAfter].shouldNotBeNull()
                    h.probeCount.get() shouldBe probesBeforeLimit
                }
            }

            // 4. Upstream missing machineIdentifier -> 502 UpstreamUnavailable, nothing persisted
            createManualConnectHarness(
                plexHandler = {
                    respond(
                        """{"MediaContainer":{"friendlyName":"Broken Plex"}}""",
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                },
            ).use { h ->
                val auth = h.seedAuth()
                testApplication {
                    h.setupInto(this)
                    val resp =
                        client.post("/api/v1/admin/servers/connect") {
                            header("X-Api-Key", auth.adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ConnectMediaServerRequest("plex", "http://plex.lan:32400", VALID_PLEX_TOKEN)))
                        }
                    resp.shouldBeProblem(HttpStatusCode.BadGateway).type shouldBe
                        "https://miru.hononeko.app/errors/upstream-unavailable"
                    h.serverRepo.findAll().shouldBeRight() shouldHaveSize 0
                }
            }

            // 5. Follower standby returns 503 + Retry-After before probing
            createManualConnectHarness().use { h ->
                val auth = h.seedAuth()
                val followerState =
                    object : LeadershipState {
                        private val flow = MutableStateFlow(false).asStateFlow()
                        override val isLeader: Boolean = false
                        override val state: StateFlow<Boolean> = flow
                    }
                testApplication {
                    h.setupInto(this, leadershipState = followerState)
                    val resp =
                        client.post("/api/v1/admin/servers/connect") {
                            header("X-Api-Key", auth.adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ConnectMediaServerRequest("plex", "http://plex.lan:32400", VALID_PLEX_TOKEN)))
                        }
                    resp.shouldBeProblem(HttpStatusCode.ServiceUnavailable)
                    resp.headers[HttpHeaders.RetryAfter].shouldNotBeNull()
                    h.probeCount.get() shouldBe 0
                }
            }
        }

        test("POST /api/v1/admin/servers/connect stores encrypted credentials with hotReloaded=false when env override is active") {
            val envPlex = PlexConfig(baseUrl = "http://plex-env.lan:32400", token = "env-plex-token", websocketEnabled = false)
            createManualConnectHarness(plexConfig = envPlex).use { h ->
                val auth = h.seedAuth()
                testApplication {
                    h.setupInto(this)
                    val resp =
                        client.post("/api/v1/admin/servers/connect") {
                            header("X-Api-Key", auth.adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ConnectMediaServerRequest("plex", "http://plex.lan:32400", VALID_PLEX_TOKEN)))
                        }
                    resp.status shouldBe HttpStatusCode.OK
                    val dto = MiruJson.decodeFromString<ConnectMediaServerResponse>(resp.bodyAsText())
                    dto.hotReloaded shouldBe false
                    dto.reachable shouldBe true
                    dto.machineId shouldBe "plex-mid-101"
                    h.serverRepo.findByMachineId("plex-mid-101").shouldBeRight().shouldNotBeNull()
                }
            }
        }
    })
