package app.hononeko.miru.adapter

import app.hononeko.miru.adapter.http.createHardenedMediaServerEngine
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.ServerOriginViolationException
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.http.webSocketAllowedOrigins
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerAdapter
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.jellyfin.KtorJellyfinNotificationConnector
import app.hononeko.miru.adapter.jellyfin.createJellyfinHttpClient
import app.hononeko.miru.adapter.jellyfin.jellyfinAllowedRestOrigins
import app.hononeko.miru.adapter.plex.KtorPlexNotificationConnector
import app.hononeko.miru.adapter.plex.PlexMediaServerAdapter
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.adapter.plex.createPlexWebSocketClient
import app.hononeko.miru.adapter.plex.plexAllowedRestOrigins
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.adapter.jellyfin.JellyfinConfig
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

private data class RecordedHit(
    val path: String,
    val cookieHeader: String?,
    val plexToken: String?,
    val authorization: String?,
)

private class TestUpstreamNode(
    private val server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>,
    val port: Int,
    val hits: CopyOnWriteArrayList<RecordedHit>,
    val wsHandshakes: AtomicInteger,
) : AutoCloseable {
    val baseUrl: String = "http://127.0.0.1:$port"
    val wsBaseUrl: String = "ws://127.0.0.1:$port"

    override fun close() {
        server.stop(50, 250)
    }
}

private fun CopyOnWriteArrayList<RecordedHit>.recordHit(
    path: String,
    headers: io.ktor.http.Headers,
) {
    add(
        RecordedHit(
            path = path,
            cookieHeader = headers[HttpHeaders.Cookie],
            plexToken = headers["X-Plex-Token"],
            authorization = headers[HttpHeaders.Authorization],
        ),
    )
}

private suspend fun startTestUpstreamNode(
    name: String,
    redirectTarget: () -> String = { "" },
    setCookieValue: String? = null,
): TestUpstreamNode {
    val hits = CopyOnWriteArrayList<RecordedHit>()
    val wsHandshakes = AtomicInteger(0)
    val server =
        embeddedServer(
            factory = Netty,
            configure = {
                connector {
                    host = "127.0.0.1"
                    port = 0
                }
            },
        ) {
            install(WebSockets)
            routing {
                get("/") {
                    hits.recordHit("/", call.request.headers)
                    if (setCookieValue != null) {
                        call.response.header(HttpHeaders.SetCookie, "$setCookieValue; Path=/")
                    }
                    call.respondText(
                        """{"MediaContainer":{"friendlyName":"$name","machineIdentifier":"id-$name","version":"1.40"}}""",
                        ContentType.Application.Json,
                    )
                }
                get("/System/Info") {
                    hits.recordHit("/System/Info", call.request.headers)
                    if (setCookieValue != null) {
                        call.response.header(HttpHeaders.SetCookie, "$setCookieValue; Path=/")
                    }
                    call.respondText(
                        """{"Id":"jf-$name","ServerName":"$name","Version":"10.10.0"}""",
                        ContentType.Application.Json,
                    )
                }
                get("/redirect") {
                    hits.recordHit("/redirect", call.request.headers)
                    call.respondRedirect(redirectTarget(), permanent = false)
                }
                get("/status/sessions") {
                    hits.recordHit("/status/sessions", call.request.headers)
                    val target = redirectTarget()
                    if (target.isNotEmpty()) {
                        call.respondRedirect(target, permanent = false)
                    } else {
                        call.respondText("""{"MediaContainer":{"size":0,"Metadata":[]}}""", ContentType.Application.Json)
                    }
                }
                get("/Sessions") {
                    hits.recordHit("/Sessions", call.request.headers)
                    val target = redirectTarget()
                    if (target.isNotEmpty()) {
                        call.respondRedirect(target, permanent = false)
                    } else {
                        call.respondText("[]", ContentType.Application.Json)
                    }
                }
                get("/api/v2/user") {
                    hits.recordHit("/api/v2/user", call.request.headers)
                    call.respondText("""{"id":1,"username":"owner","email":"owner@example.com"}""", ContentType.Application.Json)
                }
                get("/ping") {
                    hits.recordHit("/ping", call.request.headers)
                    if (setCookieValue != null) {
                        call.response.header(HttpHeaders.SetCookie, "$setCookieValue; Path=/")
                    }
                    call.respondText("pong-$name")
                }
                webSocket("/:/websockets/notifications") {
                    wsHandshakes.incrementAndGet()
                    send(Frame.Text("""{"NotificationContainer":{"type":"hello","name":"$name"}}"""))
                }
                webSocket("/socket") {
                    wsHandshakes.incrementAndGet()
                    send(Frame.Text("""{"MessageType":"ForceKeepAlive","Data":30}"""))
                }
            }
        }
    server.start(wait = false)
    val port = server.engine.resolvedConnectors().first().port
    return TestUpstreamNode(server = server, port = port, hits = hits, wsHandshakes = wsHandshakes)
}

private fun countJavaHttpClientSelectorThreads(): Int =
    Thread
        .getAllStackTraces()
        .keys
        .count { thread -> thread.isAlive && thread.name.startsWith("HttpClient-") && thread.name.endsWith("-SelectorManager") }

class MediaServerHttpBoundaryTest :
    FunSpec({
        test("ServerOrigin normalizes default ports, case, trailing dot, IPv6, and rejects malformed or userinfo URLs") {
            ServerOrigin.fromHttpUrl("http://Plex.Local") shouldBe ServerOrigin("http", "plex.local", 80)
            ServerOrigin.fromHttpUrl("http://plex.local:80/") shouldBe ServerOrigin("http", "plex.local", 80)
            ServerOrigin.fromHttpUrl("http://plex.local.:80") shouldBe ServerOrigin("http", "plex.local", 80)
            ServerOrigin.fromHttpUrl("https://PLEX.TV") shouldBe ServerOrigin("https", "plex.tv", 443)
            ServerOrigin.fromHttpUrl("https://plex.tv:443/api/v2/user") shouldBe ServerOrigin("https", "plex.tv", 443)
            ServerOrigin.fromHttpUrl("http://[::1]:32400") shouldBe ServerOrigin.fromHttpUrl("http://[0:0:0:0:0:0:0:1]:32400")
            ServerOrigin.fromHttpUrl("http://plex.local:32400")?.toOriginString() shouldBe "http://plex.local:32400"
            ServerOrigin.fromHttpUrl("https://plex.tv:443")?.toOriginString() shouldBe "https://plex.tv"
            ServerOrigin.fromHttpUrl("http://[::1]:32400")?.toOriginString() shouldBe "http://[0:0:0:0:0:0:0:1]:32400"

            ServerOrigin.fromWebSocketBaseUrl("http://plex.local:32400") shouldBe ServerOrigin("ws", "plex.local", 32400)
            ServerOrigin.fromWebSocketBaseUrl("https://plex.local") shouldBe ServerOrigin("wss", "plex.local", 443)
            ServerOrigin.fromWebSocketBaseUrl("wss://plex.local:8443/socket") shouldBe ServerOrigin("wss", "plex.local", 8443)

            // Reject userinfo, non-http schemes, invalid ports, whitespace, control characters
            ServerOrigin.fromHttpUrl("http://user:pass@plex.local:32400") shouldBe null
            ServerOrigin.fromHttpUrl("http://allowed.local@evil.local:32400") shouldBe null
            ServerOrigin.fromHttpUrl("ftp://plex.local:21") shouldBe null
            ServerOrigin.fromHttpUrl("ws://plex.local:32400") shouldBe null
            ServerOrigin.fromHttpUrl("http://plex.local:70000") shouldBe null
            ServerOrigin.fromHttpUrl("http://plex.local:0") shouldBe null
            ServerOrigin.fromHttpUrl("http://plex.local\r\n") shouldBe null
            ServerOrigin.fromHttpUrl("") shouldBe null
            ServerOrigin.fromHttpUrl("http://[not-ipv6]:32400") shouldBe null

            // Fail closed when primary baseUrl is invalid even if plexTvBaseUrl is valid
            plexAllowedRestOrigins("not a url", "https://plex.tv").shouldBeEmpty()
            jellyfinAllowedRestOrigins("ftp://invalid").shouldBeEmpty()
        }

        test("SharedMediaServerHttpEngine initializes lazily, survives per-server client close, and rejects access after close") {
            val factoryCalls = AtomicInteger(0)
            val shared =
                SharedMediaServerHttpEngine(
                    engineFactory = {
                        factoryCalls.incrementAndGet()
                        createHardenedMediaServerEngine()
                    },
                )
            shared.isInitialized shouldBe false
            shared.isClosed shouldBe false

            val nodeA = startTestUpstreamNode("alpha")
            val nodeB = startTestUpstreamNode("beta")
            try {
                val clientA =
                    createPlexHttpClient(
                        engine = shared.engine,
                        allowedOrigins = plexAllowedRestOrigins(nodeA.baseUrl, null),
                    )
                val clientB =
                    createJellyfinHttpClient(
                        engine = shared.engine,
                        allowedOrigins = jellyfinAllowedRestOrigins(nodeB.baseUrl),
                    )
                shared.isInitialized shouldBe true
                factoryCalls.get() shouldBe 1

                clientA.get("${nodeA.baseUrl}/ping").bodyAsText() shouldBe "pong-alpha"
                clientB.get("${nodeB.baseUrl}/ping").bodyAsText() shouldBe "pong-beta"

                // Closing Server A's client must NOT close the shared engine or disrupt Server B
                clientA.close()
                shared.isClosed shouldBe false
                clientB.get("${nodeB.baseUrl}/ping").bodyAsText() shouldBe "pong-beta"

                clientB.close()
                shared.close()
                shared.isClosed shouldBe true

                shouldThrow<IllegalStateException> {
                    shared.engine
                }
            } finally {
                shared.close()
                nodeA.close()
                nodeB.close()
            }
        }

        test("ServerOriginGuard blocks cross-server requests before hitting the wire and enforces empty allowlist fail-closed") {
            val shared = SharedMediaServerHttpEngine()
            val nodeA = startTestUpstreamNode("server-a")
            val nodeB = startTestUpstreamNode("server-b")
            try {
                val clientA =
                    createPlexHttpClient(
                        engine = shared.engine,
                        allowedOrigins = plexAllowedRestOrigins(nodeA.baseUrl, null),
                    )
                val failClosedClient =
                    createJellyfinHttpClient(
                        engine = shared.engine,
                        allowedOrigins = emptySet(),
                    )
                try {
                    // Valid origin succeeds
                    clientA.get("${nodeA.baseUrl}/ping").status shouldBe HttpStatusCode.OK

                    // Cross-server origin (Server B) is blocked before leaving the process
                    val violation =
                        shouldThrow<ServerOriginViolationException> {
                            clientA.get("${nodeB.baseUrl}/ping") {
                                header("X-Plex-Token", "secret-token-a")
                            }
                        }
                    violation.targetOrigin shouldBe nodeB.baseUrl
                    nodeB.hits.shouldBeEmpty()

                    // Scheme downgrade/upgrade to same host+port is blocked
                    shouldThrow<ServerOriginViolationException> {
                        clientA.get("https://127.0.0.1:${nodeA.port}/ping")
                    }

                    // Embedded userinfo attack is blocked
                    shouldThrow<ServerOriginViolationException> {
                        clientA.get("http://127.0.0.1@127.0.0.1:${nodeB.port}/ping")
                    }
                    nodeB.hits.shouldBeEmpty()

                    // Empty allowlist fails closed even on valid URLs
                    shouldThrow<ServerOriginViolationException> {
                        failClosedClient.get("${nodeA.baseUrl}/ping")
                    }
                } finally {
                    clientA.close()
                    failClosedClient.close()
                }
            } finally {
                shared.close()
                nodeA.close()
                nodeB.close()
            }
        }

        test("3xx redirects returned by Server A pointing to Server B are never followed and never forward credentials") {
            val shared = SharedMediaServerHttpEngine()
            val nodeB = startTestUpstreamNode("server-b")
            val nodeA = startTestUpstreamNode("server-a", redirectTarget = { "${nodeB.baseUrl}/ping" })
            try {
                val plexClient =
                    createPlexHttpClient(
                        engine = shared.engine,
                        allowedOrigins = plexAllowedRestOrigins(nodeA.baseUrl, null),
                    )
                val jfClient =
                    createJellyfinHttpClient(
                        engine = shared.engine,
                        allowedOrigins = jellyfinAllowedRestOrigins(nodeA.baseUrl),
                    )
                try {
                    val plexAdapter =
                        PlexMediaServerAdapter(
                            config = PlexConfig(baseUrl = nodeA.baseUrl, token = "plex-secret-a"),
                            httpClient = plexClient,
                        )
                    val jfAdapter =
                        JellyfinMediaServerAdapter(
                            config = JellyfinConfig(baseUrl = nodeA.baseUrl, apiKey = "jf-secret-a"),
                            httpClient = jfClient,
                        )

                    val plexResult = plexAdapter.fetchActiveSessions().shouldBeLeft()
                    plexResult.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    plexResult.message shouldContain "302"

                    val jfResult = jfAdapter.fetchActiveSessions().shouldBeLeft()
                    jfResult.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    jfResult.message shouldContain "302"

                    // Direct client call also returns 302 without following
                    val rawRedirect = plexClient.get("${nodeA.baseUrl}/redirect")
                    rawRedirect.status shouldBe HttpStatusCode.Found

                    // Server B must have received ZERO requests and ZERO leaked credentials
                    nodeB.hits.shouldBeEmpty()
                } finally {
                    plexClient.close()
                    jfClient.close()
                }
            } finally {
                shared.close()
                nodeA.close()
                nodeB.close()
            }
        }

        test("Cookies set by Server A are never stored or sent to Server B or back to Server A, and Cookie headers are stripped") {
            val shared = SharedMediaServerHttpEngine()
            val nodeA = startTestUpstreamNode("cookie-a", setCookieValue = "SID=server-a-secret-cookie")
            val nodeB = startTestUpstreamNode("cookie-b")
            try {
                val clientA =
                    createPlexHttpClient(
                        engine = shared.engine,
                        allowedOrigins = plexAllowedRestOrigins(nodeA.baseUrl, null),
                    )
                val clientB =
                    createJellyfinHttpClient(
                        engine = shared.engine,
                        allowedOrigins = jellyfinAllowedRestOrigins(nodeB.baseUrl),
                    )
                try {
                    // Server A responds with Set-Cookie
                    val respA = clientA.get("${nodeA.baseUrl}/ping")
                    respA.status shouldBe HttpStatusCode.OK
                    respA.headers[HttpHeaders.SetCookie] shouldContain "SID=server-a-secret-cookie"

                    // Request to Server B (same host 127.0.0.1, sharing engine) must NOT carry any Cookie
                    clientB.get("${nodeB.baseUrl}/ping").status shouldBe HttpStatusCode.OK
                    nodeB.hits.last().cookieHeader shouldBe null

                    // Second request to Server A must also NOT carry any stored Cookie
                    clientA.get("${nodeA.baseUrl}/ping").status shouldBe HttpStatusCode.OK
                    nodeA.hits.last().cookieHeader shouldBe null

                    // Even an explicitly attached Cookie header is stripped by ServerOriginGuard
                    clientA.get("${nodeA.baseUrl}/ping") {
                        header(HttpHeaders.Cookie, "forged=leak")
                    }.status shouldBe HttpStatusCode.OK
                    nodeA.hits.last().cookieHeader shouldBe null
                } finally {
                    clientA.close()
                    clientB.close()
                }
            } finally {
                shared.close()
                nodeA.close()
                nodeB.close()
            }
        }

        test("Plex plex.tv allowlist permits only the configured Plex server and plex.tv, never leaking to Jellyfin or WS clients") {
            val shared = SharedMediaServerHttpEngine()
            val plexServer = startTestUpstreamNode("plex-a")
            val mockPlexTv = startTestUpstreamNode("plex-tv")
            val jellyfinServer = startTestUpstreamNode("jf-a")
            try {
                val plexRest =
                    createPlexHttpClient(
                        engine = shared.engine,
                        allowedOrigins = plexAllowedRestOrigins(plexServer.baseUrl, mockPlexTv.baseUrl),
                    )
                val plexWs =
                    createPlexWebSocketClient(
                        engine = shared.engine,
                        allowedOrigins = webSocketAllowedOrigins(plexServer.baseUrl),
                    )
                val jfRest =
                    createJellyfinHttpClient(
                        engine = shared.engine,
                        allowedOrigins = jellyfinAllowedRestOrigins(jellyfinServer.baseUrl),
                    )
                try {
                    // Plex REST can reach its own server and mock plex.tv
                    plexRest.get("${plexServer.baseUrl}/ping").status shouldBe HttpStatusCode.OK
                    plexRest.get("${mockPlexTv.baseUrl}/api/v2/user") {
                        header("X-Plex-Token", "plex-tok")
                    }.status shouldBe HttpStatusCode.OK

                    // Plex REST cannot reach Jellyfin server
                    shouldThrow<ServerOriginViolationException> {
                        plexRest.get("${jellyfinServer.baseUrl}/ping")
                    }
                    jellyfinServer.hits.shouldBeEmpty()

                    // Jellyfin REST sharing the same engine CANNOT reach plex.tv or Plex server
                    shouldThrow<ServerOriginViolationException> {
                        jfRest.get("${mockPlexTv.baseUrl}/api/v2/user")
                    }
                    shouldThrow<ServerOriginViolationException> {
                        jfRest.get("${plexServer.baseUrl}/ping")
                    }
                    mockPlexTv.hits.size shouldBe 1
                    plexServer.hits.size shouldBe 1

                    // Plex WS can connect ONLY to plexServer's WS origin, NOT mockPlexTv or jellyfinServer
                    val wsMessage = CompletableDeferred<String>()
                    withTimeout(5_000L) {
                        plexWs.webSocket("${plexServer.wsBaseUrl}/:/websockets/notifications") {
                            val frame = incoming.receive() as Frame.Text
                            wsMessage.complete(frame.readText())
                        }
                    }
                    wsMessage.await() shouldContain "plex-a"
                    plexServer.wsHandshakes.get() shouldBe 1

                    shouldThrow<ServerOriginViolationException> {
                        plexWs.webSocket("${mockPlexTv.wsBaseUrl}/:/websockets/notifications") {}
                    }
                    shouldThrow<ServerOriginViolationException> {
                        plexWs.webSocket("${jellyfinServer.wsBaseUrl}/socket") {}
                    }
                    mockPlexTv.wsHandshakes.get() shouldBe 0
                    jellyfinServer.wsHandshakes.get() shouldBe 0
                } finally {
                    plexRest.close()
                    plexWs.close()
                    jfRest.close()
                }
            } finally {
                shared.close()
                plexServer.close()
                mockPlexTv.close()
                jellyfinServer.close()
            }
        }

        test("Adapters and WebSocket connectors validate origins before attaching credentials or hitting the wire") {
            val engineHits = AtomicInteger(0)
            val mockEngine =
                MockEngine {
                    engineHits.incrementAndGet()
                    respond("{}", HttpStatusCode.OK)
                }
            val plexAdapter =
                PlexMediaServerAdapter(
                    config = PlexConfig(baseUrl = "http://user:pass@evil.local:32400", token = "secret-plex"),
                    httpClient = createPlexHttpClient(engine = mockEngine),
                )
            val jfAdapter =
                JellyfinMediaServerAdapter(
                    config = JellyfinConfig(baseUrl = "ftp://evil.local:8096", apiKey = "secret-jf"),
                    httpClient = createJellyfinHttpClient(engine = mockEngine),
                )

            plexAdapter.checkHealth().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            jfAdapter.checkHealth().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            engineHits.get() shouldBe 0

            val dummyWsClient = createPlexWebSocketClient()
            try {
                val badPlexConnector =
                    KtorPlexNotificationConnector(
                        httpClient = dummyWsClient,
                        config = PlexConfig(baseUrl = "http://user:pass@127.0.0.1:32400", token = "secret-plex"),
                    )
                shouldThrow<ServerOriginViolationException> {
                    badPlexConnector.connect(onConnected = {}, onFrame = {})
                }

                val badJfConnector =
                    KtorJellyfinNotificationConnector(
                        httpClient = dummyWsClient,
                        config = JellyfinConfig(baseUrl = "http://user:pass@127.0.0.1:8096", apiKey = "secret-jf"),
                    )
                shouldThrow<ServerOriginViolationException> {
                    badJfConnector.connect(onConnected = {}, onFrame = { _, _ -> })
                }
            } finally {
                dummyWsClient.close()
            }
        }

        test("Multiple concurrent Plex and Jellyfin runtimes share a single HTTP engine without leaking selector threads on reload") {
            val dir = Files.createTempDirectory("miru-shared-engine-multi-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val sharedEngine = SharedMediaServerHttpEngine()
            val nodes = (1..4).map { idx -> startTestUpstreamNode("node-$idx") }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val plexProvider = PlexMediaServerProvider(sharedHttpEngine = sharedEngine, plexTvBaseUrl = null)
                val jfProvider = JellyfinMediaServerProvider(sharedHttpEngine = sharedEngine)

                // Open 2 Plex + 2 Jellyfin connections (8 HttpClients total: 4 REST + 4 WS) on ONE shared engine
                val connections =
                    listOf(
                        plexProvider.openConnection(
                            ServerInstanceConnectionConfig(nodes[0].baseUrl, "tok-1", 60, websocketEnabled = true),
                            scope,
                        ),
                        plexProvider.openConnection(
                            ServerInstanceConnectionConfig(nodes[1].baseUrl, "tok-2", 60, websocketEnabled = true),
                            scope,
                        ),
                        jfProvider.openConnection(
                            ServerInstanceConnectionConfig(nodes[2].baseUrl, "key-3", 60, websocketEnabled = true),
                            scope,
                        ),
                        jfProvider.openConnection(
                            ServerInstanceConnectionConfig(nodes[3].baseUrl, "key-4", 60, websocketEnabled = true),
                            scope,
                        ),
                    )
                try {
                    connections.forEachIndexed { idx, conn ->
                        val identity = conn.adapter.checkHealth().shouldBeRight()
                        identity.friendlyName shouldBe "node-${idx + 1}"
                    }
                    val selectorsAfterInitialOpen = countJavaHttpClientSelectorThreads()

                    // Simulate repeated hot-reload / disconnect cycles: closing & reopening must not spawn new selector threads
                    repeat(3) {
                        val transient =
                            plexProvider.openConnection(
                                ServerInstanceConnectionConfig(nodes[0].baseUrl, "tok-reload", 60, websocketEnabled = true),
                                scope,
                            )
                        transient.adapter.checkHealth().shouldBeRight().friendlyName shouldBe "node-1"
                        transient.onClose()
                    }
                    val selectorsAfterReloads = countJavaHttpClientSelectorThreads()
                    selectorsAfterReloads shouldBeLessThanOrEqual selectorsAfterInitialOpen

                    // Sibling connections remain healthy after closing one connection
                    connections[0].onClose()
                    connections[1].adapter.checkHealth().shouldBeRight().friendlyName shouldBe "node-2"
                    connections[2].adapter.checkHealth().shouldBeRight().friendlyName shouldBe "node-3"
                    connections[3].adapter.checkHealth().shouldBeRight().friendlyName shouldBe "node-4"
                } finally {
                    connections.forEach { it.onClose() }
                }
            } finally {
                scope.cancel()
                sharedEngine.close()
                nodes.forEach { it.close() }
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
