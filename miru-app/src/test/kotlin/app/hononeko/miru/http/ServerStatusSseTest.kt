package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.runtime.ServerInstanceRuntime
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.jellyfin.toRuntimeOptions
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.toRuntimeOptions
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.auth.mediaServerSecretDecryptor
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.adapter.jellyfin.JellyfinConfig
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.service.MediaServerManagementService
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.session.event.SessionEvent
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.request.cookie
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.readLine
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.MediaRouteDeps
import app.hononeko.miru.runtime.StreamingRouteDeps

private const val SSE_ENC_KEY = "server-status-sse-encryption-key-32"
private const val SSE_SESSION_SECRET = "server-status-sse-session-secret-32"

private data class ServerStatusSseFrame(
    val event: String,
    val data: String,
)

private class SseSubscriber(
    val token: String,
    val query: String = "",
) {
    val frames = Channel<ServerStatusSseFrame>(Channel.UNLIMITED)
}

private class ServerStatusSseHarness(
    val dir: Path,
    val handle: DatabaseHandle,
    val plexOnline: AtomicBoolean,
    val jfOnline: AtomicBoolean,
    val plexRuntime: ServerInstanceRuntime,
    val jfRuntime: ServerInstanceRuntime,
    val registry: MediaServerRegistry,
    val statusService: MediaServerStatusService,
    val authService: AuthService,
    val userRepo: ExposedUserRepository,
    val streamsService: StreamsAndUsersService,
    val managementService: MediaServerManagementService,
    val appConfig: AppConfig,
) : AutoCloseable {
    fun runtimesReady(): Boolean {
        val plexReady = plexRuntime.isConfigured() && plexRuntime.lastReconcileHealth() != null
        val jfReady = jfRuntime.isConfigured() && jfRuntime.lastReconcileHealth() != null
        return plexReady && jfReady
    }

    override fun close() {
        handle.close()
        dir.toFile().deleteRecursively()
    }
}

private fun createServerStatusSseHarness(): ServerStatusSseHarness {
    val dir = Files.createTempDirectory("miru-server-status-sse-")
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val serverRepo = CachingMediaServerRepository(ExposedMediaServerRepository(handle))
    val userRepo = ExposedUserRepository(handle)
    val accountRepo = ExposedAuthAccountRepository(handle)
    val activeSessionRepo = ExposedActiveSessionRepository(handle)
    val historyRepo = ExposedPlaybackHistoryRepository(handle)
    val plexOnline = AtomicBoolean(true)
    val jfOnline = AtomicBoolean(true)
    val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

    fun createPlexEngine() =
        MockEngine { req ->
            when {
                !plexOnline.get() -> respond("down", HttpStatusCode.ServiceUnavailable)
                req.url.encodedPath == "/" ->
                    respond(
                        """{"MediaContainer":{"machineIdentifier":"plex-mid","friendlyName":"Home Plex","version":"1.40"}}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                else -> respond("""{"MediaContainer":{"size":0}}""", HttpStatusCode.OK, jsonHeaders)
            }
        }
    fun createJfEngine() =
        MockEngine { req ->
            when {
                !jfOnline.get() -> respond("down", HttpStatusCode.ServiceUnavailable)
                req.url.encodedPath == "/System/Info" ->
                    respond(
                        """{"Id":"jf-mid","ServerName":"Studio Jellyfin","Version":"10.10.0"}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                else -> respond("""[]""", HttpStatusCode.OK, jsonHeaders)
            }
        }

    val plexConfig =
        PlexConfig(
            baseUrl = "http://plex.local:32400",
            token = "plex-token",
            pollIntervalSeconds = 60,
            websocketEnabled = false,
        )
    val encryptedJf =
        kotlinx.coroutines.runBlocking {
            app.hononeko.miru.auth.CredentialCrypto
                .encrypt("jf-key", SSE_ENC_KEY, app.hononeko.miru.auth.CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "jf-mid")
                .shouldBeRight()
        }
    kotlinx.coroutines.runBlocking {
        serverRepo
            .upsert(
                MediaServerRecord(
                    id = "srv-jf-sse",
                    name = "Studio Jellyfin",
                    serverType = "jellyfin",
                    machineId = "jf-mid",
                    baseUrl = "http://jellyfin.local:8096",
                    encryptedToken = encryptedJf,
                    clientIdentifier = "miru-jf-sse",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
    }
    val jfConfig =
        JellyfinConfig(
            baseUrl = "",
            apiKey = "",
            pollIntervalSeconds = 60,
            websocketEnabled = false,
        )
    val plexRuntime =
        ServerInstanceRuntime(
            provider = PlexMediaServerProvider(httpClientEngineFactory = { createPlexEngine() }),
            options = plexConfig.toRuntimeOptions(),
            databaseHandle = handle,
            mediaServerRepository = serverRepo,
            secretDecryptor = mediaServerSecretDecryptor(SSE_ENC_KEY),
            userRepository = userRepo,
            playbackHistoryRepository = historyRepo,
        )
    val jfRuntime =
        ServerInstanceRuntime(
            provider = JellyfinMediaServerProvider(httpClientEngineFactory = { createJfEngine() }),
            options = jfConfig.toRuntimeOptions(),
            databaseHandle = handle,
            mediaServerRepository = serverRepo,
            secretDecryptor = mediaServerSecretDecryptor(SSE_ENC_KEY),
            userRepository = userRepo,
            playbackHistoryRepository = historyRepo,
        )
    val registry = MediaServerRegistry(listOf(plexRuntime, jfRuntime), serverRepo)
    val statusService = MediaServerStatusService(registry, serverRepo, userRepo)
    val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = SSE_SESSION_SECRET)
    val authService =
        AuthService(
            accountRepository = accountRepo,
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = userRepo,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = authConfig,
        )
    val streamsService =
        StreamsAndUsersService(
            activeSessionRepository = activeSessionRepo,
            userRepository = userRepo,
            playbackHistoryRepository = historyRepo,
            mediaServerRepository = serverRepo,
            authAccountRepository = accountRepo,
        )
    val managementService = MediaServerManagementService(registry, serverRepo, statusService, encryptionKey = SSE_ENC_KEY)
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 0),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth = authConfig,
        )
    return ServerStatusSseHarness(
        dir, handle, plexOnline, jfOnline, plexRuntime, jfRuntime, registry, statusService,
        authService, userRepo, streamsService, managementService, appConfig,
    )
}

private fun CoroutineScope.subscribeSse(
    client: HttpClient,
    sub: SseSubscriber,
): Job =
    launch {
        client
            .prepareGet("/api/v1/streams/events${sub.query}") {
                cookie(SESSION_COOKIE_NAME, sub.token)
            }.execute { response ->
                response.status shouldBe HttpStatusCode.OK
                val ch = response.bodyAsChannel()
                var currentEvent: String? = null
                val dataLines = mutableListOf<String>()
                while (!ch.isClosedForRead) {
                    val line = ch.readLine() ?: break
                    when {
                        line.startsWith("event:") -> currentEvent = line.removePrefix("event:").trim()
                        line.startsWith("data:") -> dataLines += line.removePrefix("data:").trim()
                        line.isEmpty() && currentEvent != null -> {
                            if (currentEvent != "heartbeat") {
                                sub.frames.trySend(ServerStatusSseFrame(currentEvent, dataLines.joinToString("\n")))
                            }
                            currentEvent = null
                            dataLines.clear()
                        }
                    }
                }
            }
    }

private fun startMockRestartJellyfin(
    httpOnline: AtomicBoolean,
    dropSocket: CompletableDeferred<Unit>,
    wsConnections: AtomicInteger,
    sessionsCalls: AtomicInteger,
): EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> =
    embeddedServer(Netty, host = "127.0.0.1", port = 0) {
        install(ServerWebSockets)
        routing {
            get("/System/Info") {
                if (!httpOnline.get()) {
                    call.respondText("down", status = HttpStatusCode.ServiceUnavailable)
                } else {
                    call.respondText(
                        """{"Id":"jf-rt-mid","ServerName":"Restart JF","Version":"10.10"}""",
                        ContentType.Application.Json,
                    )
                }
            }
            get("/Sessions") {
                sessionsCalls.incrementAndGet()
                if (!httpOnline.get()) {
                    call.respondText("down", status = HttpStatusCode.ServiceUnavailable)
                } else {
                    call.respondText("[]", ContentType.Application.Json)
                }
            }
            webSocket("/socket") {
                if (wsConnections.incrementAndGet() == 1) {
                    dropSocket.await()
                    close(CloseReason(CloseReason.Codes.GOING_AWAY, "restarting"))
                } else {
                    while (incoming.receiveCatching().isSuccess) {
                        // keep open
                    }
                }
            }
        }
    }.start(wait = false)

private fun startMockRestartPlex(
    httpOnline: AtomicBoolean,
    wsEnabled: AtomicBoolean,
): EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> =
    embeddedServer(Netty, host = "127.0.0.1", port = 0) {
        install(ServerWebSockets)
        routing {
            get("/") {
                if (!httpOnline.get()) {
                    call.respondText("down", status = HttpStatusCode.ServiceUnavailable)
                } else {
                    val body =
                        """{"MediaContainer":{"machineIdentifier":"plex-rt-mid","friendlyName":"Restart Plex","version":"1.40"}}"""
                    call.respondText(body, ContentType.Application.Json)
                }
            }
            get("/status/sessions") {
                if (!httpOnline.get()) {
                    call.respondText("down", status = HttpStatusCode.ServiceUnavailable)
                } else {
                    call.respondText("""{"MediaContainer":{"size":0}}""", ContentType.Application.Json)
                }
            }
            webSocket("/:/websockets/notifications") {
                if (!wsEnabled.get()) {
                    close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "booting"))
                    return@webSocket
                }
                while (incoming.receiveCatching().isSuccess) {
                    // keep open
                }
            }
        }
    }.start(wait = false)

class ServerStatusSseTest :
    FunSpec({
        test("GET /api/v1/streams/events delivers scoped server_status on connect, deduplicates, and pushes live changes") {
            createServerStatusSseHarness().use { h ->
                try {
                    h.registry.start()
                    withTimeout(5.seconds) {
                        while (!h.runtimesReady()) {
                            delay(20.milliseconds)
                        }
                    }
                    val plexId = h.plexRuntime.serverIdProvider().shouldBeRight()
                    val jfId = h.jfRuntime.serverIdProvider().shouldBeRight()

                    val adminLogin = h.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                    h.userRepo
                        .upsert(UserRecord("u-plex", plexId, "ext-p1", "plexviewer", createdAtMs = 1L, updatedAtMs = 1L))
                        .shouldBeRight()
                    h.userRepo
                        .upsert(UserRecord("u-jf", jfId, "ext-j1", "jfviewer", createdAtMs = 1L, updatedAtMs = 1L))
                        .shouldBeRight()
                    h.authService
                        .createAccount("plexuser", "Viewer-password-123", role = MiruRole.USER, linkedMediaUserIds = setOf("u-plex"))
                        .shouldBeRight()
                    val plexLogin = h.authService.login("plexuser", "Viewer-password-123").shouldBeRight()
                    h.authService
                        .createAccount("jfuser", "Viewer-password-123", role = MiruRole.USER, linkedMediaUserIds = setOf("u-jf"))
                        .shouldBeRight()
                    val jfLogin = h.authService.login("jfuser", "Viewer-password-123").shouldBeRight()
                    h.authService.createAccount("unlinked", "Viewer-password-123", role = MiruRole.USER).shouldBeRight()
                    val unlinkedLogin = h.authService.login("unlinked", "Viewer-password-123").shouldBeRight()

                    testApplication {
                        application {
                            miruModule(
                                config = h.appConfig,
                                serverOptions = HttpServerOptions(sseKeepaliveInterval = 30.seconds),
                                auth = AuthRouteDeps(authService = h.authService),
                                media =
                                    MediaRouteDeps(
                                    mediaServerRegistry = h.registry,
                                    mediaServerStatusService = h.statusService,
                                    mediaServerManagementService = h.managementService,
                                    ),
                                streaming =
                                    StreamingRouteDeps(
                                    streamsAndUsersService = h.streamsService,
                                    sessionEvents = MutableSharedFlow<SessionEvent>(extraBufferCapacity = 16),
                                    ),
                            )
                        }

                        val adminSub = SseSubscriber(adminLogin.signedToken)
                        val adminFilteredSub = SseSubscriber(adminLogin.signedToken, "?serverId=$jfId")
                        val plexUserSub = SseSubscriber(plexLogin.signedToken)
                        val jfUserSub = SseSubscriber(jfLogin.signedToken)
                        val unlinkedSub = SseSubscriber(unlinkedLogin.signedToken)
                        val subs = listOf(adminSub, adminFilteredSub, plexUserSub, jfUserSub, unlinkedSub)
                        val jobs = subs.map { subscribeSse(client, it) }

                        withTimeout(10.seconds) {
                            subs.forEach { it.frames.receive().event shouldBe "snapshot" }

                            val adminInit = adminSub.frames.receive()
                            adminInit.event shouldBe "server_status"
                            val adminInitBody = MiruJson.decodeFromString<MediaServersResponse>(adminInit.data)
                            adminInitBody.servers shouldHaveSize 2
                            adminInitBody.servers.all { it.reachable } shouldBe true

                            MiruJson.decodeFromString<MediaServersResponse>(adminFilteredSub.frames.receive().data)
                                .servers.map { it.id } shouldBe listOf(jfId)
                            MiruJson.decodeFromString<MediaServersResponse>(plexUserSub.frames.receive().data)
                                .servers.map { it.id } shouldBe listOf(plexId)
                            MiruJson.decodeFromString<MediaServersResponse>(jfUserSub.frames.receive().data)
                                .servers.map { it.id } shouldBe listOf(jfId)
                            withTimeoutOrNull(250.milliseconds) { unlinkedSub.frames.receive() }.shouldBeNull()

                            // Duplicate notification with unchanged state must not emit extra frames
                            h.registry.notifyServerStatusChanged()
                            withTimeoutOrNull(250.milliseconds) { adminSub.frames.receive() }.shouldBeNull()

                            // Live admin health check updates sidebar state via SSE without skewing webhook reconcileHealth
                            val webhookSignals = mutableListOf<Boolean>()
                            val webhookCollector =
                                launch(start = CoroutineStart.UNDISPATCHED) {
                                    h.registry.reconcileHealth.collect { webhookSignals += it.reachable }
                                }
                            h.jfOnline.set(false)
                            h.statusService.listAdminServers()
                            delay(50.milliseconds)
                            webhookSignals shouldHaveSize 0
                            webhookCollector.cancel()

                            val adminOffline = MiruJson.decodeFromString<MediaServersResponse>(adminSub.frames.receive().data)
                            adminOffline.servers.first { it.id == jfId }.reachable shouldBe false
                            adminOffline.servers.first { it.id == plexId }.reachable shouldBe true
                            MiruJson.decodeFromString<MediaServersResponse>(adminFilteredSub.frames.receive().data)
                                .servers.single().reachable shouldBe false
                            MiruJson.decodeFromString<MediaServersResponse>(jfUserSub.frames.receive().data)
                                .servers.single().reachable shouldBe false

                            // Plex-only viewer and unlinked user stay silent when Jellyfin changes
                            withTimeoutOrNull(250.milliseconds) { plexUserSub.frames.receive() }.shouldBeNull()
                            withTimeoutOrNull(250.milliseconds) { unlinkedSub.frames.receive() }.shouldBeNull()

                            // External URL update via management service pushes server_status
                            h.managementService.updateExternalUrl(adminLogin.principal, jfId, "https://jf.example.com").shouldBeRight()
                            val adminUrl = MiruJson.decodeFromString<MediaServersResponse>(adminSub.frames.receive().data)
                            adminUrl.servers.first { it.id == jfId }.externalUrl shouldBe "https://jf.example.com"
                        }

                        jobs.forEach { it.cancelAndJoin() }
                    }
                } finally {
                    h.registry.stop()
                }
            }
        }

        test("runtimes reconcile on WS disconnect, wake WS on HTTP recovery, and reconcile on initial WS connect") {
            val dir = Files.createTempDirectory("miru-runtime-restart-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = CachingMediaServerRepository(ExposedMediaServerRepository(handle))

            val jfHttpOnline = AtomicBoolean(true)
            val jfDropSocket = CompletableDeferred<Unit>()
            val jfWsConnections = AtomicInteger(0)
            val jfSessionsCalls = AtomicInteger(0)
            val jfServer = startMockRestartJellyfin(jfHttpOnline, jfDropSocket, jfWsConnections, jfSessionsCalls)

            val plexHttpOnline = AtomicBoolean(false)
            val plexWsEnabled = AtomicBoolean(false)
            val plexServer = startMockRestartPlex(plexHttpOnline, plexWsEnabled)

            val jfPort = jfServer.engine.resolvedConnectors().first().port
            val plexPort = plexServer.engine.resolvedConnectors().first().port

            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = "srv-plex-rt",
                        name = "Restart Plex",
                        serverType = "plex",
                        machineId = "plex-rt-mid",
                        baseUrl = "http://127.0.0.1:$plexPort",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            val jfRuntime =
                ServerInstanceRuntime(
                    provider =
                        JellyfinMediaServerProvider(
                            wsClientFactory = { HttpClient { install(ClientWebSockets) } },
                        ),
                    options =
                        JellyfinConfig(
                            baseUrl = "http://127.0.0.1:$jfPort",
                            apiKey = "jf-rt-key",
                            pollIntervalSeconds = 60,
                            websocketEnabled = true,
                        ).toRuntimeOptions(),
                    databaseHandle = handle,
                    mediaServerRepository = serverRepo,
                )
            val plexRuntime =
                ServerInstanceRuntime(
                    provider =
                        PlexMediaServerProvider(
                            wsClientFactory = { HttpClient { install(ClientWebSockets) } },
                        ),
                    options =
                        PlexConfig(
                            baseUrl = "http://127.0.0.1:$plexPort",
                            token = "plex-rt-token",
                            pollIntervalSeconds = 60,
                            websocketEnabled = true,
                        ).toRuntimeOptions(),
                    databaseHandle = handle,
                    mediaServerRepository = serverRepo,
                )
            val registry = MediaServerRegistry(listOf(plexRuntime, jfRuntime), serverRepo)

            try {
                registry.start()

                withTimeout(5.seconds) {
                    while (jfRuntime.connectionState() != ConnectionState.Connected ||
                        jfRuntime.lastReconcileHealth()?.reachable != true
                    ) {
                        delay(25.milliseconds)
                    }
                    while (plexRuntime.lastReconcileHealth()?.reachable != false) {
                        delay(25.milliseconds)
                    }
                }

                // Jellyfin WS drop + HTTP down triggers immediate DISCONNECT reconcile well before 60s poll,
                // emitting raw reconcileHealth=false while hysteresis keeps public reachability true on a single failure.
                val disconnectFailure =
                    async(start = CoroutineStart.UNDISPATCHED) { jfRuntime.reconcileHealth.first { !it.reachable } }
                val statusChange =
                    async(start = CoroutineStart.UNDISPATCHED) { registry.serverStatusChanges.first() }
                jfHttpOnline.set(false)
                jfDropSocket.complete(Unit)
                withTimeout(5.seconds) {
                    disconnectFailure.await().reachable shouldBe false
                    statusChange.await()
                }
                (jfSessionsCalls.get() >= 2) shouldBe true
                jfRuntime.lastReconcileHealth()?.reachable shouldBe true

                // Jellyfin HTTP recovery via recordHealthCheck clears pending failure state and wakes WS from backoff
                jfHttpOnline.set(true)
                jfRuntime.recordHealthCheck(Either.Right(ServerIdentity("jf-rt-mid", "Restart JF", "10.10")))
                jfRuntime.lastReconcileHealth()?.reachable shouldBe true
                withTimeout(5.seconds) {
                    while (jfRuntime.connectionState() != ConnectionState.Connected) {
                        delay(25.milliseconds)
                    }
                }

                // Plex starts offline -> bringing HTTP + WS up triggers initial WS connect reconcile and flips reachable=true
                val plexInitialReconcile =
                    async(start = CoroutineStart.UNDISPATCHED) { plexRuntime.reconcileHealth.first { it.reachable } }
                plexHttpOnline.set(true)
                plexWsEnabled.set(true)
                plexRuntime.recordHealthCheck(Either.Right(ServerIdentity("plex-rt-mid", "Restart Plex", "1.40")))
                withTimeout(5.seconds) {
                    plexInitialReconcile.await()
                    while (plexRuntime.connectionState() != ConnectionState.Connected ||
                        plexRuntime.lastReconcileHealth()?.reachable != true
                    ) {
                        delay(25.milliseconds)
                    }
                }

                // recordHealthCheck failure flips reachable=false
                plexHttpOnline.set(false)
                plexRuntime.recordHealthCheck(Either.Left(MiruError.UpstreamUnavailable("plex", "rebooting")))
                plexRuntime.lastReconcileHealth()?.reachable shouldBe false
            } finally {
                registry.stop()
                jfServer.stop(0, 1_000)
                plexServer.stop(0, 1_000)
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
