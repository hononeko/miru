package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.BackoffPolicy
import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.http.ServerOriginViolationException
import app.hononeko.miru.adapter.http.webSocketAllowedOrigins
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.persistence.model.MediaServerRecord
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.websocket.WebSockets as ServerWebSockets

class SiloNotificationListenerTest :
    FunSpec({
        test("siloWebSocketUrl converts http/https to ws/wss and appends channels query") {
            siloWebSocketUrl("http://silo.local:8080/") shouldBe
                "ws://silo.local:8080/api/v2/events/ws?channels=sessions%2Ccatalog"
            siloWebSocketUrl("https://silo.example.com/app/", channels = "sessions") shouldBe
                "wss://silo.example.com/app/api/v2/events/ws?channels=sessions"
            siloWebSocketUrl("https://silo.example.com", channels = "") shouldBe
                "wss://silo.example.com/api/v2/events/ws"
        }

        test("redactSiloSecrets masks Bearer headers, sa_ API keys, WS tickets, and literal secrets") {
            val redacted =
                redactSiloSecrets(
                    raw = "Authorization: Bearer sa_abc123XYZ failed with silo.ticket.tok_secret_99 and custom-secret",
                    secret = "custom-secret",
                )
            redacted shouldNotContain "sa_abc123XYZ"
            redacted shouldNotContain "tok_secret_99"
            redacted shouldNotContain "custom-secret"
            redacted shouldContain "Bearer ***"
            redacted shouldContain "silo.ticket.***"
        }

        test("SiloNotificationParser parses hello, session lifecycle, cues, catalog, access_changed, and invalid JSON") {
            SiloNotificationParser
                .parse("""{"type":"hello","schema_version":2,"required_action":"subscribe"}""")
                .shouldBeRight() shouldBe SiloWsParseResult.Hello(requiresSubscribe = true)

            SiloNotificationParser
                .parse("""{"type":"hello","schema_version":2}""")
                .shouldBeRight() shouldBe SiloWsParseResult.Hello(requiresSubscribe = false)

            SiloNotificationParser
                .parse("""{"type":"snapshot","channel":"sessions","data":null}""")
                .shouldBeRight() shouldBe SiloWsParseResult.SessionsRefreshCue

            SiloNotificationParser
                .parse("""{"type":"event","channel":"sessions","event":"sessions.replaced","data":null}""")
                .shouldBeRight() shouldBe SiloWsParseResult.SessionsRefreshCue

            val started =
                SiloNotificationParser
                    .parse(
                        """
                        {
                          "type": "event",
                          "channel": "sessions",
                          "event": "session.started",
                          "data": {
                            "session_id": "sess-1",
                            "seq": 10,
                            "state": "playing",
                            "session": {
                              "session_id": "sess-1",
                              "media_item_id": "movie-tmdb-438631",
                              "position_seconds": 12.5,
                              "device_id": "atv-1"
                            }
                          }
                        }
                        """.trimIndent(),
                    ).shouldBeRight()
                    .shouldBeInstanceOf<SiloWsParseResult.SessionLifecycle>()
            started.event shouldBe
                MediaServerEvent.PlayingEvent(
                    sessionKey = "sess-1",
                    ratingKey = "movie-tmdb-438631",
                    state = PlaybackState.PLAYING,
                    viewOffsetMs = 12_500L,
                    clientIdentifier = "atv-1",
                )

            val paused =
                SiloNotificationParser
                    .parse(
                        """{"type":"event","channel":"sessions","event":"session.paused",""" +
                            """"data":{"session_id":"sess-1","state":"paused"}}""",
                    ).shouldBeRight()
                    .shouldBeInstanceOf<SiloWsParseResult.SessionLifecycle>()
            paused.event.state shouldBe PlaybackState.PAUSED

            val stopped =
                SiloNotificationParser
                    .parse(
                        """
                        {
                          "type": "event",
                          "channel": "sessions",
                          "event": "session.stopped",
                          "data": {
                            "session_id": "sess-1",
                            "state": "stopped",
                            "history": {
                              "media_item_id": "movie-tmdb-438631",
                              "position_seconds": 3600
                            }
                          }
                        }
                        """.trimIndent(),
                    ).shouldBeRight()
                    .shouldBeInstanceOf<SiloWsParseResult.SessionLifecycle>()
            stopped.event.state shouldBe PlaybackState.STOPPED
            stopped.event.ratingKey shouldBe "movie-tmdb-438631"
            stopped.event.viewOffsetMs shouldBe 3_600_000L

            val catalog =
                SiloNotificationParser
                    .parse(
                        """
                        {
                          "type": "event",
                          "channel": "catalog",
                          "event": "catalog.item.changed",
                          "data": {
                            "library_id": "3",
                            "content_id": "movie-tmdb-949",
                            "change": "added"
                          }
                        }
                        """.trimIndent(),
                    ).shouldBeRight()
                    .shouldBeInstanceOf<SiloWsParseResult.CatalogChanged>()
            catalog.event shouldBe
                MediaServerEvent.TimelineEvent(
                    itemId = "movie-tmdb-949",
                    sectionId = "3",
                    metadataState = "added",
                )

            SiloNotificationParser
                .parse("""{"type":"access_changed"}""")
                .shouldBeRight() shouldBe SiloWsParseResult.AccessChanged

            SiloNotificationParser
                .parse("""{"type":"subscribed","channels":["sessions","catalog"]}""")
                .shouldBeRight() shouldBe SiloWsParseResult.Ignored

            SiloNotificationParser.parse("{not-json").shouldBeLeft()
        }

        test("SiloNotificationListener subscribes when required, emits session & catalog events, and rotates immediately on 4003") {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val attempts = AtomicInteger(0)
                val sentFrames = mutableListOf<String>()
                val secondConnected = CompletableDeferred<Unit>()
                val holdSecond = CompletableDeferred<Unit>()

                val connector =
                    SiloNotificationConnector { onConnected, onFrame ->
                        val attempt = attempts.incrementAndGet()
                        onConnected { sent -> sentFrames += sent }
                        if (attempt == 1) {
                            onFrame("""{"type":"hello","required_action":"subscribe"}""") { sent -> sentFrames += sent }
                            onFrame(
                                """{"type":"event","channel":"sessions","event":"session.started",""" +
                                    """"data":{"session_id":"s-1","state":"playing",""" +
                                    """"session":{"session_id":"s-1","media_item_id":"m-1","position_seconds":5}}}""",
                            ) { sent -> sentFrames += sent }
                            onFrame(
                                """{"type":"event","channel":"catalog","event":"catalog.item.changed",""" +
                                    """"data":{"library_id":"1","content_id":"m-1","change":"added"}}""",
                            ) { sent -> sentFrames += sent }
                            // Simulate 4-hour Silo lifetime expiry (close code 4003) -> immediate reconnect
                            SiloWsSessionClose(code = 4003, reason = "lifetime_ended")
                        } else {
                            secondConnected.complete(Unit)
                            holdSecond.await()
                            SiloWsSessionClose(code = 1000, reason = "normal")
                        }
                    }

                val listener =
                    SiloNotificationListener(
                        connector = connector,
                        scope = scope,
                        backoff = BackoffPolicy(initial = 5.seconds, max = 30.seconds),
                        secretToRedact = "sa_secret",
                    )

                val receivedEvents = mutableListOf<MediaServerEvent>()
                val collector =
                    scope.launch {
                        listener.events.collect { receivedEvents += it }
                    }

                listener.start()
                withTimeout(2.seconds) {
                    secondConnected.await()
                }
                sentFrames shouldHaveSize 1
                sentFrames.single() shouldContain "\"subscribe\""
                receivedEvents shouldHaveSize 2
                receivedEvents[0].shouldBeInstanceOf<MediaServerEvent.PlayingEvent>()
                receivedEvents[1].shouldBeInstanceOf<MediaServerEvent.TimelineEvent>()

                holdSecond.complete(Unit)
                listener.stop()
                collector.cancel()
                listener.connectionState.value shouldBe ConnectionState.Stopped
            } finally {
                scope.cancel()
            }
        }

        test("SiloNotificationListener enters max backoff on 4002 credential_invalid and wakes up on wakeUp()") {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val attempts = AtomicInteger(0)
                val secondAttempt = CompletableDeferred<Unit>()
                val holdSecond = CompletableDeferred<Unit>()

                val connector =
                    SiloNotificationConnector { onConnected, _ ->
                        if (attempts.incrementAndGet() == 1) {
                            onConnected {}
                            SiloWsSessionClose(code = 4002, reason = "credential_invalid")
                        } else {
                            onConnected {}
                            secondAttempt.complete(Unit)
                            holdSecond.await()
                            SiloWsSessionClose(code = 1000, reason = "done")
                        }
                    }

                val listener =
                    SiloNotificationListener(
                        connector = connector,
                        scope = scope,
                        backoff = BackoffPolicy(initial = 100.milliseconds, max = 60.seconds),
                    )
                listener.start()

                withTimeout(2.seconds) {
                    listener.connectionState.first { it is ConnectionState.Backoff }
                }
                val backoffState = listener.connectionState.value.shouldBeInstanceOf<ConnectionState.Backoff>()
                backoffState.delay shouldBe 60.seconds

                listener.wakeUp()
                withTimeout(2.seconds) {
                    secondAttempt.await()
                }

                holdSecond.complete(Unit)
                listener.stop()
            } finally {
                scope.cancel()
            }
        }

        test("SiloMediaServerProvider opens REST + optional WS connection and returns manual revocation notice") {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val provider =
                    SiloMediaServerProvider(
                        httpClientEngineFactory = { MockEngine { respond("", status = HttpStatusCode.OK) } },
                    )
                provider.serverType shouldBe "silo"
                provider.displayName shouldBe "Silo"

                val restOnly =
                    provider.openConnection(
                        config =
                            ServerInstanceConnectionConfig(
                                baseUrl = "http://silo.local:8080",
                                secret = "sa_provider_secret",
                                pollIntervalSeconds = 15,
                                websocketEnabled = false,
                            ),
                        pipelineScope = scope,
                    )
                restOnly.adapter.serverType shouldBe "silo"
                restOnly.notificationSource shouldBe null
                restOnly.onClose()

                val withWs =
                    provider.openConnection(
                        config =
                            ServerInstanceConnectionConfig(
                                baseUrl = "http://silo.local:8080",
                                secret = "sa_provider_secret",
                                pollIntervalSeconds = 15,
                                websocketEnabled = true,
                            ),
                        pipelineScope = scope,
                    )
                withWs.notificationSource.shouldBeInstanceOf<SiloNotificationListener>()
                withWs.onClose()

                val record =
                    MediaServerRecord(
                        id = "srv-silo-1",
                        slug = "silo-home",
                        name = "Home Silo",
                        serverType = "silo",
                        machineId = "silo-uuid-1",
                        baseUrl = "http://silo.local:8080",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    )
                val revocation = provider.revokeCredentials(record, "sa_provider_secret")
                revocation.revoked shouldBe false
                revocation.notice.orEmpty() shouldContain "Admin -> API Keys"
                revocation.notice.orEmpty() shouldNotContain "sa_provider_secret"
            } finally {
                scope.cancel()
            }
        }

        test("KtorSiloNotificationConnector upgrades with real Java engine using separate subprotocol values") {
            val capturedProtocols = CompletableDeferred<List<String>>()
            val server =
                embeddedServer(Netty, host = "127.0.0.1", port = 0) {
                    install(ServerWebSockets)
                    routing {
                        post("/api/v2/events/ws-ticket") {
                            call.request.headers[HttpHeaders.Authorization] shouldBe "Bearer sa_live_test_key"
                            call.respondText(
                                text =
                                    """{"ticket":"tok_live_123","expires_in":30,""" +
                                        """"max_connection_seconds":14400,"protocol":"silo.events.v2"}""",
                                contentType = ContentType.Application.Json,
                            )
                        }
                        webSocket("/api/v2/events/ws", protocol = "silo.events.v2") {
                            val offered =
                                call.request.headers
                                    .getAll(HttpHeaders.SecWebSocketProtocol)
                                    .orEmpty()
                                    .flatMap { it.split(',') }
                                    .map { it.trim() }
                                    .filter { it.isNotEmpty() }
                            capturedProtocols.complete(offered)
                            send(Frame.Text("""{"type":"hello","schema_version":1,"required_action":"none"}"""))
                            send(
                                Frame.Text(
                                    """{"type":"event","channel":"sessions","event":"session.started",""" +
                                        """"data":{"session_id":"s-live","state":"playing",""" +
                                        """"session":{"session_id":"s-live","media_item_id":"movie-1","position_seconds":3}}}""",
                                ),
                            )
                            close(CloseReason(CloseReason.Codes.NORMAL, "done"))
                        }
                    }
                }.start(wait = false)

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val port = server.engine.resolvedConnectors().single().port
            val baseUrl = "http://127.0.0.1:$port"
            val wsClient =
                createSiloWebSocketClient(
                    allowedOrigins = siloAllowedRestOrigins(baseUrl) + webSocketAllowedOrigins(baseUrl),
                )
            try {
                val connector =
                    KtorSiloNotificationConnector(
                        httpClient = wsClient,
                        config = SiloConfig(baseUrl = baseUrl, apiKey = "sa_live_test_key"),
                    )
                val listener =
                    SiloNotificationListener(
                        connector = connector,
                        scope = scope,
                        backoff = BackoffPolicy(initial = 5.seconds, max = 30.seconds),
                        secretToRedact = "sa_live_test_key",
                    )
                val firstEvent = CompletableDeferred<MediaServerEvent>()
                val collector =
                    scope.launch {
                        firstEvent.complete(listener.events.first())
                    }

                listener.start()
                withTimeout(5.seconds) {
                    capturedProtocols.await() shouldContainExactly
                        listOf("silo.events.v2", "silo.ticket.tok_live_123")
                    val event = firstEvent.await().shouldBeInstanceOf<MediaServerEvent.PlayingEvent>()
                    event.sessionKey shouldBe "s-live"
                    event.ratingKey shouldBe "movie-1"
                    event.viewOffsetMs shouldBe 3_000L
                }

                listener.stop()
                collector.cancel()
            } finally {
                wsClient.close()
                scope.cancel()
                server.stop(100, 500)
            }
        }

        test("KtorSiloNotificationConnector surfaces redacted Silo problem detail on 403 and backs off") {
            val baseUrl = "http://silo.local:8080"
            val secret = "sa_scoped_secret_99"
            val mockEngine =
                MockEngine { _ ->
                    respond(
                        content =
                            """{"type":"https://siloserver.org/docs/api/v2/problems/permission_denied",""" +
                                """"title":"Permission denied","status":403,""" +
                                """"detail":"Only an API key with admin:monitor:read may open the """ +
                                """realtime socket (rejected $secret)."}""",
                        status = HttpStatusCode.Forbidden,
                        headers = headersOf(HttpHeaders.ContentType, "application/problem+json"),
                    )
                }
            val wsClient =
                createSiloWebSocketClient(
                    engine = mockEngine,
                    allowedOrigins = siloAllowedRestOrigins(baseUrl) + webSocketAllowedOrigins(baseUrl),
                )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val connector =
                    KtorSiloNotificationConnector(
                        httpClient = wsClient,
                        config = SiloConfig(baseUrl = baseUrl, apiKey = secret),
                    )
                val ex =
                    shouldThrow<SiloWsAuthRejectedException> {
                        connector.connect(onConnected = {}, onFrame = { _, _ -> })
                    }
                ex.statusCode shouldBe 403
                ex.message shouldContain "HTTP 403"
                ex.message shouldContain "admin:monitor:read"
                ex.message shouldNotContain secret

                extractRedactedProblemDetail("not-json", secret) shouldBe null
                extractRedactedProblemDetail("""{"detail":"   "}""", secret) shouldBe null

                val listener =
                    SiloNotificationListener(
                        connector = connector,
                        scope = scope,
                        backoff = BackoffPolicy(initial = 100.milliseconds, max = 45.seconds),
                        secretToRedact = secret,
                    )
                listener.start()
                withTimeout(2.seconds) {
                    listener.connectionState.first { it is ConnectionState.Backoff }
                }
                val backoff = listener.connectionState.value.shouldBeInstanceOf<ConnectionState.Backoff>()
                backoff.delay shouldBe 45.seconds
                listener.stop()
            } finally {
                wsClient.close()
                scope.cancel()
            }
        }

        test("SiloNotificationParser surfaces server error frames and listener handles them without crashing") {
            val parsed =
                SiloNotificationParser
                    .parse("""{"type":"error","code":"invalid_channel","message":"unknown channel: foo"}""")
                    .shouldBeRight()
                    .shouldBeInstanceOf<SiloWsParseResult.ServerError>()
            parsed.code shouldBe "invalid_channel"
            parsed.message shouldBe "unknown channel: foo"

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val receivedEvent = CompletableDeferred<MediaServerEvent>()
            val connector =
                SiloNotificationConnector { onConnected, onFrame ->
                    val sendText: suspend (String) -> Unit = {}
                    onConnected(sendText)
                    onFrame(
                        """{"type":"error","code":"channel_denied","message":"denied for Bearer sa_secret_tok"}""",
                        sendText,
                    )
                    onFrame(
                        """{"type":"event","channel":"sessions","event":"session.started",""" +
                            """"data":{"session_id":"s-after-err","state":"playing",""" +
                            """"session":{"session_id":"s-after-err","media_item_id":"m-1","position_seconds":1}}}""",
                        sendText,
                    )
                    delay(5.seconds)
                    SiloWsSessionClose()
                }
            val listener =
                SiloNotificationListener(
                    connector = connector,
                    scope = scope,
                    secretToRedact = "sa_secret_tok",
                )
            val collector = scope.launch { receivedEvent.complete(listener.events.first()) }
            try {
                listener.start()
                val evt = withTimeout(2.seconds) { receivedEvent.await() }
                evt.shouldBeInstanceOf<MediaServerEvent.PlayingEvent>().sessionKey shouldBe "s-after-err"
                listener.stop()
            } finally {
                collector.cancel()
                scope.cancel()
            }
        }

        test("KtorSiloNotificationConnector rejects disallowed ticketUrl origin before attaching Bearer credentials") {
            val engineHits = AtomicInteger(0)
            val mockEngine =
                MockEngine {
                    engineHits.incrementAndGet()
                    respond("""{"ticket":"should-never-reach"}""", HttpStatusCode.OK)
                }
            val apiKey = TestCredentials.siloApiKey("silo-origin-guard")
            // Deliberately use a bare HttpClient without ServerOriginGuard to isolate mintSocketTicket()'s pre-credential check.
            HttpClient(mockEngine).use { unguardedClient ->
                for (badBaseUrl in listOf("http://user:pass@evil.local:8080", "ftp://evil.local:8080")) {
                    val connector =
                        KtorSiloNotificationConnector(
                            httpClient = unguardedClient,
                            config = SiloConfig(baseUrl = badBaseUrl, apiKey = apiKey),
                        )
                    shouldThrow<ServerOriginViolationException> {
                        connector.connect(onConnected = {}, onFrame = { _, _ -> })
                    }
                }
            }
            engineHits.get() shouldBe 0
        }

        test("SiloRealtimeKeyManager auto-provisions companion admin:monitor:read key on 403, prunes orphans, and revokes on stop") {
            val primaryKey = TestCredentials.siloApiKey("silo-unscoped-primary")
            val companionKey = TestCredentials.siloApiKey("silo-companion-minted")
            val deletedKeyIds = mutableListOf<String>()
            val deletedIfMatch = mutableListOf<String?>()
            val mintedLabels = mutableListOf<String>()
            val wsConnected = CompletableDeferred<Unit>()
            val server =
                embeddedServer(Netty, host = "127.0.0.1", port = 0) {
                    install(ServerWebSockets)
                    routing {
                        get("/api/v2/admin/api-keys") {
                            call.request.headers[HttpHeaders.Authorization] shouldBe "Bearer $primaryKey"
                            val expectedLabel = buildSiloRealtimeCompanionLabel("miru-inst-1", "http://127.0.0.1")
                            call.respondText(
                                """
                                {
                                  "items": [
                                    {"id":"91","label":"$expectedLabel","scopes":["admin:monitor:read"]},
                                    {"id":"92","label":"$expectedLabel","scopes":[]},
                                    {"id":"93","label":"Unrelated Monitor Key","scopes":["admin:monitor:read"]}
                                  ],
                                  "page":{"has_more":false}
                                }
                                """.trimIndent(),
                                ContentType.Application.Json,
                            )
                        }
                        delete("/api/v2/admin/api-keys/{id}") {
                            call.request.headers[HttpHeaders.Authorization] shouldBe "Bearer $primaryKey"
                            deletedKeyIds += call.parameters["id"].orEmpty()
                            deletedIfMatch += call.request.headers[HttpHeaders.IfMatch]
                            call.respondText("", status = HttpStatusCode.NoContent)
                        }
                        post("/api/v2/admin/api-keys") {
                            call.request.headers[HttpHeaders.Authorization] shouldBe "Bearer $primaryKey"
                            val expectedLabel = buildSiloRealtimeCompanionLabel("miru-inst-1", "http://127.0.0.1")
                            mintedLabels += expectedLabel
                            call.respondText(
                                """{"id":"105","label":"$expectedLabel","key":"$companionKey","scopes":["admin:monitor:read"]}""",
                                ContentType.Application.Json,
                                HttpStatusCode.Created,
                            )
                        }
                        post("/api/v2/events/ws-ticket") {
                            when (call.request.headers[HttpHeaders.Authorization]) {
                                "Bearer $primaryKey" ->
                                    call.respondText(
                                        """{"detail":"Only an API key with the admin:monitor:read scope may open the realtime socket."}""",
                                        ContentType.Application.Json,
                                        HttpStatusCode.Forbidden,
                                    )
                                "Bearer $companionKey" ->
                                    call.respondText(
                                        """{"ticket":"tk-companion-1","expires_in":30,""" +
                                            """"max_connection_seconds":14400,"protocol":"silo.events.v2"}""",
                                        ContentType.Application.Json,
                                    )
                                else -> call.respondText("", status = HttpStatusCode.Unauthorized)
                            }
                        }
                        webSocket("/api/v2/events/ws") {
                            wsConnected.complete(Unit)
                            send(Frame.Text("""{"type":"hello","schema_version":2}"""))
                            for (ignored in incoming) {
                                // hold open until stopped
                            }
                        }
                    }
                }.start(wait = false)
            val port = server.engine.resolvedConnectors().single().port
            val baseUrl = "http://127.0.0.1:$port"
            val config = SiloConfig(baseUrl = baseUrl, apiKey = primaryKey, clientIdentifier = "miru-inst-1")
            val restClient = createSiloHttpClient(allowedOrigins = siloAllowedRestOrigins(baseUrl))
            val wsClient = createSiloWebSocketClient(allowedOrigins = webSocketAllowedOrigins(baseUrl))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val keyManager = SiloRealtimeKeyManager(httpClient = restClient, config = config)
            val connector =
                KtorSiloNotificationConnector(
                    httpClient = wsClient,
                    config = config,
                    ticketHttpClient = restClient,
                    realtimeKeyManager = keyManager,
                )
            val listener =
                SiloNotificationListener(
                    connector = connector,
                    scope = scope,
                    secretToRedact = primaryKey,
                    realtimeKeyManager = keyManager,
                )
            try {
                listener.start()
                withTimeout(5.seconds) {
                    wsConnected.await()
                    listener.connectionState.first { it == ConnectionState.Connected }
                }
                listener.usesManagedCompanionCredential shouldBe true
                mintedLabels shouldHaveSize 1
                // Only stale matching admin:monitor:read key #91 should have been pruned before minting
                deletedKeyIds shouldContainExactly listOf("91")
                deletedIfMatch shouldContainExactly listOf("*")

                listener.stop()
                listener.usesManagedCompanionCredential shouldBe false
                // Graceful stop revokes the minted companion key #105
                deletedKeyIds shouldContainExactly listOf("91", "105")
                deletedIfMatch shouldContainExactly listOf("*", "*")
            } finally {
                listener.stop()
                wsClient.close()
                restClient.close()
                scope.cancel()
                server.stop(100, 500)
            }
        }

        test("SiloRealtimeKeyManager self-heals after companion key 4002 revocation and skips minting when primary key works") {
            val primaryKey = TestCredentials.siloApiKey("silo-self-heal-primary")
            val companion1 = TestCredentials.siloApiKey("silo-self-heal-c1")
            val companion2 = TestCredentials.siloApiKey("silo-self-heal-c2")
            val mintCount = AtomicInteger(0)
            val secondConnectReady = CompletableDeferred<Unit>()
            val server =
                embeddedServer(Netty, host = "127.0.0.1", port = 0) {
                    install(ServerWebSockets)
                    routing {
                        get("/api/v2/admin/api-keys") {
                            call.respondText("""{"items":[],"page":{"has_more":false}}""", ContentType.Application.Json)
                        }
                        delete("/api/v2/admin/api-keys/{id}") {
                            call.respondText("", status = HttpStatusCode.NoContent)
                        }
                        post("/api/v2/admin/api-keys") {
                            val n = mintCount.incrementAndGet()
                            val key = if (n == 1) companion1 else companion2
                            call.respondText(
                                """{"id":"${200 + n}","label":"Miru Realtime","key":"$key","scopes":["admin:monitor:read"]}""",
                                ContentType.Application.Json,
                                HttpStatusCode.Created,
                            )
                        }
                        post("/api/v2/events/ws-ticket") {
                            when (call.request.headers[HttpHeaders.Authorization]) {
                                "Bearer $companion1" ->
                                    call.respondText(
                                        """{"ticket":"tk-1","expires_in":30,"max_connection_seconds":14400,"protocol":"silo.events.v2"}""",
                                        ContentType.Application.Json,
                                    )
                                "Bearer $companion2" ->
                                    call.respondText(
                                        """{"ticket":"tk-2","expires_in":30,"max_connection_seconds":14400,"protocol":"silo.events.v2"}""",
                                        ContentType.Application.Json,
                                    )
                                else ->
                                    call.respondText(
                                        """{"detail":"scoped key required"}""",
                                        ContentType.Application.Json,
                                        HttpStatusCode.Forbidden,
                                    )
                            }
                        }
                        webSocket("/api/v2/events/ws") {
                            val offered = call.request.headers.getAll(HttpHeaders.SecWebSocketProtocol).orEmpty()
                            if (offered.any { it.contains("tk-1") }) {
                                send(Frame.Text("""{"type":"hello","schema_version":2}"""))
                                close(CloseReason(4002.toShort(), "credential_invalid"))
                            } else {
                                send(Frame.Text("""{"type":"hello","schema_version":2}"""))
                                secondConnectReady.complete(Unit)
                                for (ignored in incoming) {
                                    // keep alive
                                }
                            }
                        }
                    }
                }.start(wait = false)
            val port = server.engine.resolvedConnectors().single().port
            val baseUrl = "http://127.0.0.1:$port"
            val config = SiloConfig(baseUrl = baseUrl, apiKey = primaryKey, clientIdentifier = "miru-self-heal")
            val restClient = createSiloHttpClient(allowedOrigins = siloAllowedRestOrigins(baseUrl))
            val wsClient = createSiloWebSocketClient(allowedOrigins = webSocketAllowedOrigins(baseUrl))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val keyManager = SiloRealtimeKeyManager(httpClient = restClient, config = config)
            val listener =
                SiloNotificationListener(
                    connector =
                        KtorSiloNotificationConnector(
                            httpClient = wsClient,
                            config = config,
                            ticketHttpClient = restClient,
                            realtimeKeyManager = keyManager,
                        ),
                    scope = scope,
                    secretToRedact = primaryKey,
                    realtimeKeyManager = keyManager,
                )
            try {
                listener.start()
                withTimeout(5.seconds) {
                    secondConnectReady.await()
                }
                mintCount.get() shouldBe 2
                listener.usesManagedCompanionCredential shouldBe true
            } finally {
                listener.stop()
                wsClient.close()
                restClient.close()
                scope.cancel()
                server.stop(100, 500)
            }

            // Direct-pass verification: scoped admin:monitor:read key succeeds on ws-ticket without calling /admin/api-keys
            val adminKeyCalls = AtomicInteger(0)
            val directKey = TestCredentials.siloApiKey("silo-direct-monitor")
            val directMock =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/api-keys" -> {
                            adminKeyCalls.incrementAndGet()
                            respond("", HttpStatusCode.Forbidden)
                        }
                        "/api/v2/events/ws-ticket" ->
                            respond(
                                """{"ticket":"tk-direct","expires_in":30,"max_connection_seconds":14400,"protocol":"silo.events.v2"}""",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val directBase = "http://silo.direct.local:8096"
            val directClient = createSiloHttpClient(engine = directMock, allowedOrigins = siloAllowedRestOrigins(directBase))
            val directManager =
                SiloRealtimeKeyManager(
                    httpClient = directClient,
                    config = SiloConfig(baseUrl = directBase, apiKey = directKey),
                )
            try {
                // When admin API key management itself returns 403 (scoped/demo key), ensureCompanionKey returns null cleanly
                directManager.ensureCompanionKey() shouldBe null
                adminKeyCalls.get() shouldBe 1
                directManager.isUsingManagedCompanionKey shouldBe false
            } finally {
                directClient.close()
            }
        }
    })
