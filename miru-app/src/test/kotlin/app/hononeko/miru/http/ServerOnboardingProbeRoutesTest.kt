package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.OpenedServerConnection
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.runtime.ServerRuntimeFactory
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.mediaServerSecretDecryptor
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.DeclaredMediaServerConfig
import app.hononeko.miru.config.MediaServersConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.leadership.LeadershipState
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
import app.hononeko.miru.service.MediaServerOnboardingService
import app.hononeko.miru.service.MediaServerStatusService
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.MediaRouteDeps

private const val PROBE_ENC_KEY = "probe-routes-encryption-key-32-chars!"
private const val PROBE_SESSION_SECRET = "probe-routes-session-secret-32-chars!"
private const val PROBE_PLEX_URL = "http://192.168.1.80:32400"
private const val PROBE_PLEX_TOKEN = "super-secret-plex-probe-token"

private class ProbeTestHarness(
    val dir: Path,
    val handle: DatabaseHandle,
    val serverRepo: ExposedMediaServerRepository,
    val exclusionRepo: ExposedLibraryExclusionRepository,
    val authService: AuthService,
    val registry: MediaServerRegistry,
    val statusService: MediaServerStatusService,
    val onboardingService: MediaServerOnboardingService,
    val appConfig: AppConfig,
    val failSections: AtomicBoolean,
    val exclusionsChangedCalls: AtomicInteger,
) : AutoCloseable {
    fun seedAdminAndViewerKeys(): Pair<String, String> =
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
            adminKey to viewerKey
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
        runCatching { runBlocking { registry.stop() } }
        handle.close()
        dir.toFile().deleteRecursively()
    }
}

private fun createNoLibrariesProvider(): MediaServerProvider =
    object : MediaServerProvider {
        override val serverType: String = "nolib"
        override val displayName: String = "NoLib"
        override val capabilities: MediaServerCapabilities =
            MediaServerCapabilities(
                supportsLibraries = false,
                supportsLibraryAccess = false,
                supportsUserRoster = false,
                supportsTermination = false,
                supportsRealtime = false,
                supportsDeepLinks = false,
            )

        override fun openConnection(
            config: ServerInstanceConnectionConfig,
            pipelineScope: CoroutineScope,
        ): OpenedServerConnection {
            val providerCaps = capabilities
            val adapter =
                object : app.hononeko.miru.adapter.MediaServerAdapter {
                    override val serverType: String = "nolib"
                    override val capabilities: MediaServerCapabilities = providerCaps

                    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
                        Either.Right(ServerIdentity(machineIdentifier = "nolib-mach-1", friendlyName = "Live TV Box", version = "1.0.0"))

                    override suspend fun fetchActiveSessions() = Either.Right(emptyList<app.hononeko.miru.adapter.ActiveStreamSnapshot>())

                    override suspend fun fetchUsers() = Either.Right(emptyList<app.hononeko.miru.adapter.MediaUser>())

                    override suspend fun fetchLibrarySections() =
                        Either.Left(MiruError.UpstreamUnavailable("nolib", "Libraries unsupported"))

                    override suspend fun fetchLibraryCount(
                        sectionKey: String,
                        itemType: app.hononeko.miru.adapter.LibraryItemType?,
                    ) = Either.Right(0)

                    override suspend fun fetchLibraryItems(
                        sectionKey: String,
                        start: Int,
                        size: Int,
                        itemType: app.hononeko.miru.adapter.LibraryItemType?,
                    ) = Either.Right(app.hononeko.miru.adapter.LibraryItemsPage(totalSize = 0, offset = 0, items = emptyList()))

                    override suspend fun fetchMediaDetails(ratingKey: String) =
                        Either.Left(MiruError.NotFound("Media", ratingKey))

                    override suspend fun fetchArtwork(
                        path: String,
                        width: Int?,
                        height: Int?,
                    ) = Either.Left(MiruError.NotFound("Artwork", path))

                    override fun mediaArtworkPath(
                        ratingKey: String,
                        isBackdrop: Boolean,
                    ): String? = null

                    override suspend fun terminateSession(
                        sessionId: String,
                        reason: String,
                    ) = Either.Right(Unit)
                }
            return OpenedServerConnection(adapter = adapter)
        }
    }

@Suppress("LongMethod")
private fun createProbeHarness(
    mediaServersConfig: MediaServersConfig = MediaServersConfig(websocketEnabled = false),
    includeNoLibProvider: Boolean = false,
    enabledFeatures: Set<MiruFeature> = setOf(MiruFeature.MUSIC),
): ProbeTestHarness {
    val dir = Files.createTempDirectory("miru-probe-routes-test-")
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val serverRepo = ExposedMediaServerRepository(handle)
    val exclusionRepo = ExposedLibraryExclusionRepository(handle)
    val userRepo = ExposedUserRepository(handle)
    val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = PROBE_SESSION_SECRET)
    val authService =
        AuthService(
            accountRepository = ExposedAuthAccountRepository(handle),
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = userRepo,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(iterations = 1, memoryKb = 1024, parallelism = 1)),
            authConfig = authConfig,
        )

    val failSections = AtomicBoolean(false)
    val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
    val plexEngine =
        MockEngine { req ->
            when (req.url.encodedPath) {
                "/" -> {
                    if (req.headers["X-Plex-Token"] != PROBE_PLEX_TOKEN) {
                        respond("Unauthorized", HttpStatusCode.Unauthorized)
                    } else {
                        respond(
                            """{"MediaContainer":{"machineIdentifier":"probe-plex-mid","friendlyName":"Lab Plex","version":"1.41.0"}}""",
                            HttpStatusCode.OK,
                            jsonHeaders,
                        )
                    }
                }
                "/library/sections" ->
                    if (failSections.get()) {
                        respond("Internal error", HttpStatusCode.InternalServerError)
                    } else {
                        respond(
                            """
                            {
                              "MediaContainer": {
                                "Directory": [
                                  {"key":"1","title":"Movies","type":"movie"},
                                  {"key":"2","title":"TV Shows","type":"show"},
                                  {"key":"3","title":"Music","type":"artist"},
                                  {"key":"4","title":"Test Empty","type":"movie"}
                                ]
                              }
                            }
                            """.trimIndent(),
                            HttpStatusCode.OK,
                            jsonHeaders,
                        )
                    }
                "/library/sections/1/all" ->
                    respond("""{"MediaContainer":{"totalSize":120,"size":0}}""", HttpStatusCode.OK, jsonHeaders)
                "/library/sections/2/all" -> {
                    val expected = if (req.url.parameters["type"] == "2") 24 else 999
                    respond("""{"MediaContainer":{"totalSize":$expected,"size":0}}""", HttpStatusCode.OK, jsonHeaders)
                }
                "/library/sections/3/all" -> {
                    val expected = if (req.url.parameters["type"] == "8") 18 else 999
                    respond("""{"MediaContainer":{"totalSize":$expected,"size":0}}""", HttpStatusCode.OK, jsonHeaders)
                }
                "/library/sections/4/all" ->
                    respond("""{"MediaContainer":{"totalSize":0,"size":0}}""", HttpStatusCode.OK, jsonHeaders)
                "/status/sessions" ->
                    respond("""{"MediaContainer":{"size":0,"Metadata":[]}}""", HttpStatusCode.OK, jsonHeaders)
                else -> respond("Not found", HttpStatusCode.NotFound)
            }
        }

    val plexProvider = PlexMediaServerProvider(httpClientEngineFactory = { plexEngine })
    val providers =
        buildMap<String, MediaServerProvider> {
            put(plexProvider.serverType, plexProvider)
            if (includeNoLibProvider) {
                val noLib = createNoLibrariesProvider()
                put(noLib.serverType, noLib)
            }
        }
    val secretDecryptor = mediaServerSecretDecryptor(PROBE_ENC_KEY)
    val registry =
        MediaServerRegistry(
            mediaServerRepository = serverRepo,
            providers = providers,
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
                        targetServerId = targetServerId,
                        runtimeKey = runtimeKey,
                        onServerIdResolved = onServerIdResolved,
                    )
                },
            enabledFeatures = enabledFeatures,
        )
    val statusService =
        MediaServerStatusService(
            mediaServerRegistry = registry,
            mediaServerRepository = serverRepo,
            userRepository = userRepo,
            encryptionKey = PROBE_ENC_KEY,
            libraryExclusionRepository = exclusionRepo,
        )
    val exclusionsChangedCalls = AtomicInteger(0)
    val onboardingService =
        MediaServerOnboardingService(
            mediaServerRegistry = registry,
            mediaServerRepository = serverRepo,
            encryptionKey = PROBE_ENC_KEY,
            libraryExclusionRepository = exclusionRepo,
            onExclusionsChanged = { exclusionsChangedCalls.incrementAndGet() },
            dnsResolver = DnsResolver { listOf(InetAddress.getByName("192.168.1.80")) },
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(dbPath),
            mediaServers = mediaServersConfig,
            session = SessionConfig(),
            auth = authConfig,
            security = SecurityConfig(encryptionKey = PROBE_ENC_KEY),
        )
    return ProbeTestHarness(
        dir = dir,
        handle = handle,
        serverRepo = serverRepo,
        exclusionRepo = exclusionRepo,
        authService = authService,
        registry = registry,
        statusService = statusService,
        onboardingService = onboardingService,
        appConfig = appConfig,
        failSections = failSections,
        exclusionsChangedCalls = exclusionsChangedCalls,
    )
}

class ServerOnboardingProbeRoutesTest :
    FunSpec({
        test("probes libraries with fast primary counts without saving, persists exclusions on connect, and pre-populates on reconnect") {
            createProbeHarness().use { harness ->
                val (adminKey, viewerKey) = harness.seedAdminAndViewerKeys()
                testApplication {
                    harness.setupInto(this)

                    // 1. Auth & RBAC enforcement
                    client
                        .post("/api/v1/admin/servers/probe") {
                            contentType(ContentType.Application.Json)
                            setBody("""{"serverType":"plex","baseUrl":"$PROBE_PLEX_URL","token":"$PROBE_PLEX_TOKEN"}""")
                        }.status shouldBe HttpStatusCode.Unauthorized
                    client
                        .post("/api/v1/admin/servers/probe") {
                            header("X-Api-Key", viewerKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"serverType":"plex","baseUrl":"$PROBE_PLEX_URL","token":"$PROBE_PLEX_TOKEN"}""")
                        }.status shouldBe HttpStatusCode.Forbidden

                    // 2. Probe discovers sections + primary item counts (shows=type 2, artists=type 8) without saving
                    val probeRes =
                        client.post("/api/v1/admin/servers/probe") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                """{"serverType":"plex","baseUrl":"$PROBE_PLEX_URL","token":"$PROBE_PLEX_TOKEN","name":"Custom Lab"}""",
                            )
                        }
                    probeRes.status shouldBe HttpStatusCode.OK
                    val probeBody = probeRes.bodyAsText()
                    probeBody shouldNotContain PROBE_PLEX_TOKEN
                    val probed = MiruJson.decodeFromString<ProbeMediaServerResponse>(probeBody)
                    probed.serverName shouldBe "Custom Lab"
                    probed.machineId shouldBe "probe-plex-mid"
                    probed.supportsLibraries shouldBe true
                    probed.librariesFetchUnavailable shouldBe false
                    probed.existingExcludedSectionKeys shouldBe emptyList()
                    probed.libraries.map { Triple(it.sectionKey, it.sectionType, it.itemCount) } shouldContainExactlyInAnyOrder
                        listOf(
                            Triple("1", "movie", 120),
                            Triple("2", "show", 24),
                            Triple("3", "artist", 18),
                            Triple("4", "movie", 0),
                        )
                    harness.serverRepo.findAll().shouldBeRight() shouldHaveSize 0

                    // 3. Invalid excludedSectionKeys rejected with 400
                    val badKeysBody =
                        """{"serverType":"plex","baseUrl":"$PROBE_PLEX_URL",""" +
                            """"token":"$PROBE_PLEX_TOKEN","excludedSectionKeys":["  "]}"""
                    client
                        .post("/api/v1/admin/servers/connect") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(badKeysBody)
                        }.status shouldBe HttpStatusCode.BadRequest

                    // 4. Connect persists exclusions before activating runtime
                    val connectBody =
                        """{"serverType":"plex","baseUrl":"$PROBE_PLEX_URL",""" +
                            """"token":"$PROBE_PLEX_TOKEN","excludedSectionKeys":["4","3"]}"""
                    val connectRes =
                        client.post("/api/v1/admin/servers/connect") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(connectBody)
                        }
                    connectRes.status shouldBe HttpStatusCode.OK
                    val connected = MiruJson.decodeFromString<ConnectMediaServerResponse>(connectRes.bodyAsText())
                    connected.excludedLibraryCount shouldBe 2
                    harness.exclusionRepo.findByServer(connected.serverId).shouldBeRight() shouldBe setOf("3", "4")
                    harness.exclusionsChangedCalls.get() shouldBe 1

                    // 5. Reconnect probe returns existingExcludedSectionKeys sorted
                    val reconnectProbe =
                        MiruJson.decodeFromString<ProbeMediaServerResponse>(
                            client
                                .post("/api/v1/admin/servers/probe") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"serverType":"plex","baseUrl":"$PROBE_PLEX_URL","token":"$PROBE_PLEX_TOKEN"}""")
                                }.bodyAsText(),
                        )
                    reconnectProbe.existingExcludedSectionKeys shouldBe listOf("3", "4")

                    // 6. Reconnect without excludedSectionKeys preserves existing exclusions (backward-compatible)
                    val preserveRes =
                        MiruJson.decodeFromString<ConnectMediaServerResponse>(
                            client
                                .post("/api/v1/admin/servers/connect") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"serverType":"plex","baseUrl":"$PROBE_PLEX_URL","token":"$PROBE_PLEX_TOKEN"}""")
                                }.bodyAsText(),
                        )
                    preserveRes.excludedLibraryCount shouldBe 2
                    harness.exclusionRepo.findByServer(connected.serverId).shouldBeRight() shouldBe setOf("3", "4")

                    // 7. Graceful fallback when upstream library listing fails while health succeeds
                    harness.failSections.set(true)
                    val degradedRes =
                        client.post("/api/v1/admin/servers/probe") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"serverType":"plex","baseUrl":"$PROBE_PLEX_URL","token":"$PROBE_PLEX_TOKEN"}""")
                        }
                    degradedRes.status shouldBe HttpStatusCode.OK
                    val degraded = MiruJson.decodeFromString<ProbeMediaServerResponse>(degradedRes.bodyAsText())
                    degraded.librariesFetchUnavailable shouldBe true
                    degraded.libraries shouldBe emptyList()
                    degraded.existingExcludedSectionKeys shouldBe listOf("3", "4")
                }

                // 8. Follower rejects /probe with 503 leaderOnly
                val followerState =
                    object : LeadershipState {
                        override val isLeader: Boolean = false
                        override val state: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
                    }
                testApplication {
                    harness.setupInto(this, leadershipState = followerState)
                    client
                        .post("/api/v1/admin/servers/probe") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"serverType":"plex","baseUrl":"$PROBE_PLEX_URL","token":"$PROBE_PLEX_TOKEN"}""")
                        }.status shouldBe HttpStatusCode.ServiceUnavailable
                }
            }
        }

        test("probe surfaces env-managed and slug conflicts early and reports supportsLibraries=false for non-library providers") {
            val envConfig =
                MediaServersConfig(
                    websocketEnabled = false,
                    servers =
                        listOf(
                            DeclaredMediaServerConfig(
                                key = "MAIN",
                                serverType = "plex",
                                baseUrl = PROBE_PLEX_URL,
                                token = PROBE_PLEX_TOKEN,
                            ),
                        ),
                )
            createProbeHarness(mediaServersConfig = envConfig, includeNoLibProvider = true).use { harness ->
                val (adminKey, _) = harness.seedAdminAndViewerKeys()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-other",
                            slug = "taken-slug",
                            name = "Other Server",
                            serverType = "plex",
                            machineId = "other-mid",
                            baseUrl = "http://192.168.1.99:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                testApplication {
                    harness.setupInto(this)

                    // Env-managed server rejected early with 409 during probe
                    client
                        .post("/api/v1/admin/servers/probe") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"serverType":"plex","baseUrl":"$PROBE_PLEX_URL","token":"$PROBE_PLEX_TOKEN"}""")
                        }.status shouldBe HttpStatusCode.Conflict

                    // Non-library provider returns supportsLibraries=false and skips library scan
                    val noLibRes =
                        client.post("/api/v1/admin/servers/probe") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"serverType":"nolib","baseUrl":"$PROBE_PLEX_URL","token":"any-key"}""")
                        }
                    noLibRes.status shouldBe HttpStatusCode.OK
                    val noLib = MiruJson.decodeFromString<ProbeMediaServerResponse>(noLibRes.bodyAsText())
                    noLib.supportsLibraries shouldBe false
                    noLib.librariesFetchUnavailable shouldBe false
                    noLib.libraries shouldBe emptyList()

                    // Duplicate slug rejected early with 409 during probe
                    client
                        .post("/api/v1/admin/servers/probe") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"serverType":"nolib","baseUrl":"$PROBE_PLEX_URL","token":"any-key","slug":"taken-slug"}""")
                        }.status shouldBe HttpStatusCode.Conflict
                }
            }
        }

        test("probe omits artist libraries when ENABLE_MUSIC is false") {
            createProbeHarness(enabledFeatures = emptySet()).use { harness ->
                val (adminKey, _) = harness.seedAdminAndViewerKeys()
                testApplication {
                    harness.setupInto(this)
                    val probeRes =
                        client.post("/api/v1/admin/servers/probe") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"serverType":"plex","baseUrl":"$PROBE_PLEX_URL","token":"$PROBE_PLEX_TOKEN"}""")
                        }
                    probeRes.status shouldBe HttpStatusCode.OK
                    val probed = MiruJson.decodeFromString<ProbeMediaServerResponse>(probeRes.bodyAsText())
                    probed.libraries.map { Triple(it.sectionKey, it.sectionType, it.itemCount) } shouldContainExactlyInAnyOrder
                        listOf(
                            Triple("1", "movie", 120),
                            Triple("2", "show", 24),
                            Triple("4", "movie", 0),
                        )
                }
            }
        }
    })
