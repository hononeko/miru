@file:OptIn(ExperimentalCoroutinesApi::class)

package app.hononeko.miru.adapter.dispatcharr

import app.hononeko.miru.adapter.BackoffPolicy
import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.http.ServerOriginGuard
import app.hononeko.miru.adapter.http.ServerOriginViolationException
import app.hononeko.miru.adapter.http.webSocketAllowedOrigins
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.server.websocket.WebSockets as ServerWebSockets

private fun wsJsonHeaders() = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

private inline fun captureDispatcharrListenerLogs(block: () -> Unit): List<ILoggingEvent> {
    val logger = LoggerFactory.getLogger(DispatcharrNotificationListener::class.java) as Logger
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    logger.addAppender(appender)
    try {
        block()
    } finally {
        logger.detachAppender(appender)
    }
    return appender.list.toList()
}

private fun jwtAuthSession(
    accessTokens: List<String>,
    refreshToken: String,
    password: String,
    failTokenStatus: HttpStatusCode? = null,
): DispatcharrAuthSession {
    val tokenIndex = AtomicInteger(0)
    val httpClient =
        createDispatcharrHttpClient(
            engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/api/accounts/token/" ->
                            if (failTokenStatus != null) {
                                respond("""{"detail":"Invalid credentials"}""", failTokenStatus, wsJsonHeaders())
                            } else {
                                val tok = accessTokens[tokenIndex.getAndIncrement().coerceAtMost(accessTokens.lastIndex)]
                                respond("""{"access":"$tok","refresh":"$refreshToken"}""", HttpStatusCode.OK, wsJsonHeaders())
                            }

                        "/api/accounts/token/refresh/" -> {
                            val tok = accessTokens[tokenIndex.getAndIncrement().coerceAtMost(accessTokens.lastIndex)]
                            respond("""{"access":"$tok"}""", HttpStatusCode.OK, wsJsonHeaders())
                        }

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                },
        )
    return DispatcharrAuthSession(
        baseUrl = "http://localhost",
        credentials = ServerCredentials.UsernamePassword("admin", password),
        httpClient = httpClient,
    )
}

class DispatcharrNotificationListenerTest :
    FunSpec({
        test("DispatcharrNotificationParser classifies session telemetry frames and ignores non-session traffic") {
            DispatcharrNotificationParser.parse("""{"type":"connection_established","data":{"success":true}}""") shouldBe
                DispatcharrWsParseResult.ConnectionEstablished

            listOf("channel_stats", "vod_stats", "timeshift_stats", "vod_started", "vod_stopped").forEach { eventType ->
                DispatcharrNotificationParser.parse("""{"type":"update","data":{"type":"$eventType","stats":"{}"}}""") shouldBe
                    DispatcharrWsParseResult.SessionsInvalidated(eventType)
            }

            DispatcharrNotificationParser.parse("""{"data":{"type":"ip_lookup_complete"}}""") shouldBe
                DispatcharrWsParseResult.Ignored
            DispatcharrNotificationParser.parse("""{"type":"update","data":{"type":"m3u_refresh"}}""") shouldBe
                DispatcharrWsParseResult.Ignored
            DispatcharrNotificationParser.parse("{}") shouldBe DispatcharrWsParseResult.Ignored
            DispatcharrNotificationParser.parse("{not-json") shouldBe DispatcharrWsParseResult.Ignored
        }

        test("dispatcharrWebSocketUrl converts http/https schemes and URL-encodes JWT query parameter") {
            dispatcharrWebSocketUrl("http://dispatcharr.local:9191", "tok+1/2=3") shouldBe
                "ws://dispatcharr.local:9191/ws/?token=tok%2B1%2F2%3D3"
            dispatcharrWebSocketUrl("https://tv.example.com/dispatcharr/", "jwt-abc") shouldBe
                "wss://tv.example.com/dispatcharr/ws/?token=jwt-abc"
            createDispatcharrWebSocketClient(engine = MockEngine { respond("", HttpStatusCode.OK) }).close()
        }

        test("DispatcharrNotificationListener emits SessionsInvalidated cues, handles auth backoff cap, and redacts secrets") {
            val secret = TestCredentials.jwt(seed = "disp-ws-secret")
            val attempt = AtomicInteger(0)
            val receivedEvents = mutableListOf<MediaServerEvent>()

            val logs =
                captureDispatcharrListenerLogs {
                    runTest {
                        val connector =
                            DispatcharrNotificationConnector { onConnected, onFrame ->
                                when (attempt.incrementAndGet()) {
                                    1 -> {
                                        onConnected()
                                        onFrame("""{"type":"connection_established","data":{"success":true}}""")
                                        onFrame("""{"type":"update","data":{"type":"channel_stats","stats":"{}"}}""")
                                        onFrame("""{"type":"update","data":{"type":"vod_started"}}""")
                                        onFrame("""{"type":"update","data":{"type":"m3u_refresh"}}""")
                                        DispatcharrWsSessionClose(
                                            code = 1000,
                                            reason = "expired token=$secret",
                                            receivedAnyFrame = true,
                                        )
                                    }

                                    2 -> throw DispatcharrWsAuthRejectedException("rejected Bearer $secret")
                                    else -> {
                                        onConnected()
                                        awaitCancellation()
                                    }
                                }
                            }

                        val listener =
                            DispatcharrNotificationListener(
                                connector = connector,
                                scope = backgroundScope,
                                backoff = BackoffPolicy(initial = 1.seconds, max = 30.seconds, resetAfter = 60.seconds),
                                random = Random(1),
                                timeSource = testScheduler.timeSource,
                                sanitizer = { text -> text.replace(secret, "[REDACTED]") },
                            )

                        val collector = launch { listener.events.take(2).toList(receivedEvents) }
                        listener.start()
                        runCurrent()

                        // Attempt 1 returned cleanly with countFrameAsStable=false -> normal backoff
                        listener.connectionState.value.shouldBeInstanceOf<ConnectionState.Backoff>()
                        advanceTimeBy(2.seconds)
                        runCurrent()

                        // Attempt 2 threw DispatcharrWsAuthRejectedException -> capped at backoff.max (30s)
                        listener.connectionState.value shouldBe ConnectionState.Backoff(2, 30.seconds)

                        advanceTimeBy(30.seconds)
                        runCurrent()
                        listener.connectionState.value shouldBe ConnectionState.Connected

                        collector.cancel()
                        listener.stop()
                    }
                }

            receivedEvents shouldContainExactly
                listOf(
                    MediaServerEvent.SessionsInvalidated(reason = "channel_stats"),
                    MediaServerEvent.SessionsInvalidated(reason = "vod_started"),
                )
            val allLogs = logs.joinToString("\n") { it.formattedMessage }
            allLogs shouldNotContain secret
        }

        test("KtorDispatcharrNotificationConnector refreshes JWT once after 0-frame close and delivers live frames") {
            val pw = TestCredentials.password(seed = "disp-ws-ktor-pw")
            val tok1 = TestCredentials.jwt(seed = "disp-ws-ktor-1")
            val tok2 = TestCredentials.jwt(seed = "disp-ws-ktor-2")
            val ref = TestCredentials.token(prefix = "ref", seed = "disp-ws-ktor-ref")
            val seenTokens = CopyOnWriteArrayList<String>()

            testApplication {
                install(ServerWebSockets)
                routing {
                    webSocket("/ws/") {
                        val token = call.request.queryParameters["token"].orEmpty()
                        seenTokens += token
                        if (token == tok1) {
                            // Simulate expired JWT: Dispatcharr closes immediately before connection_established
                            close(CloseReason(CloseReason.Codes.NORMAL, ""))
                            return@webSocket
                        }
                        send(Frame.Text("""{"type":"connection_established","data":{"success":true}}"""))
                        send(Frame.Text("""{"type":"update","data":{"type":"channel_stats","stats":"{}"}}"""))
                        send(Frame.Text("""{"type":"update","data":{"type":"timeshift_stats","stats":"{}"}}"""))
                        close(CloseReason(CloseReason.Codes.NORMAL, "done"))
                    }
                }

                val wsClient =
                    createClient {
                        install(ClientWebSockets)
                        install(ServerOriginGuard) {
                            allowedOrigins = webSocketAllowedOrigins("http://localhost")
                        }
                    }
                val authSession = jwtAuthSession(accessTokens = listOf(tok1, tok2), refreshToken = ref, password = pw)
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val listener =
                        DispatcharrNotificationListener(
                            connector = KtorDispatcharrNotificationConnector(wsClient, authSession),
                            scope = scope,
                            backoff = BackoffPolicy(initial = 20.milliseconds, max = 100.milliseconds),
                        )
                    val eventsDeferred = scope.async(start = CoroutineStart.UNDISPATCHED) { listener.events.take(2).toList() }
                    listener.start()
                    val collected = withTimeout(5.seconds) { eventsDeferred.await() }
                    collected shouldContainExactly
                        listOf(
                            MediaServerEvent.SessionsInvalidated(reason = "channel_stats"),
                            MediaServerEvent.SessionsInvalidated(reason = "timeshift_stats"),
                        )
                    withTimeout(5.seconds) {
                        listener.connectionState.first { it == ConnectionState.Connected || it is ConnectionState.Backoff }
                    }
                    listener.stop()
                    listener.connectionState.value shouldBe ConnectionState.Stopped
                } finally {
                    scope.cancel()
                }
            }

            seenTokens.take(2) shouldContainExactly listOf(tok1, tok2)
        }

        test("KtorDispatcharrNotificationConnector throws auth rejection on double 0-frame close or 401 token failure") {
            val pw = TestCredentials.password(seed = "disp-ws-rej-pw")
            val tok1 = TestCredentials.jwt(seed = "disp-ws-rej-1")
            val tok2 = TestCredentials.jwt(seed = "disp-ws-rej-2")
            val ref = TestCredentials.token(prefix = "ref", seed = "disp-ws-rej-ref")

            testApplication {
                install(ServerWebSockets)
                routing {
                    webSocket("/ws/") {
                        close(CloseReason(CloseReason.Codes.NORMAL, ""))
                    }
                }
                val wsClient =
                    createClient {
                        install(ClientWebSockets)
                        install(ServerOriginGuard) {
                            allowedOrigins = webSocketAllowedOrigins("http://localhost")
                        }
                    }
                val authSession = jwtAuthSession(accessTokens = listOf(tok1, tok2), refreshToken = ref, password = pw)
                val connector = KtorDispatcharrNotificationConnector(wsClient, authSession)

                shouldThrow<DispatcharrWsAuthRejectedException> {
                    connector.connect(onConnected = {}, onFrame = {})
                }
            }

            val badCredsSession =
                jwtAuthSession(
                    accessTokens = emptyList(),
                    refreshToken = ref,
                    password = pw,
                    failTokenStatus = HttpStatusCode.Unauthorized,
                )
            val dummyWsClient = createDispatcharrWebSocketClient(engine = MockEngine { respond("", HttpStatusCode.OK) })
            shouldThrow<DispatcharrWsAuthRejectedException> {
                KtorDispatcharrNotificationConnector(dummyWsClient, badCredsSession).connect(onConnected = {}, onFrame = {})
            }

            val apiKeySession =
                DispatcharrAuthSession(
                    baseUrl = "http://localhost",
                    credentials = ServerCredentials.Token(TestCredentials.apiKey(seed = "disp-ws-conflict")),
                    httpClient = createDispatcharrHttpClient(engine = MockEngine { respond("", HttpStatusCode.OK) }),
                )
            shouldThrow<IOException> {
                KtorDispatcharrNotificationConnector(dummyWsClient, apiKeySession).connect(onConnected = {}, onFrame = {})
            }
            dummyWsClient.close()
        }

        test("WebSocket ServerOriginGuard pins ws/wss origin and rejects foreign WebSocket origins") {
            val guarded =
                createDispatcharrWebSocketClient(
                    engine = MockEngine { respond("", HttpStatusCode.OK) },
                    allowedOrigins = webSocketAllowedOrigins("http://dispatcharr.local:9191"),
                )
            val pw = TestCredentials.password(seed = "disp-ws-origin-pw")
            val tok = TestCredentials.jwt(seed = "disp-ws-origin-tok")
            val ref = TestCredentials.token(prefix = "ref", seed = "disp-ws-origin-ref")
            val foreignSession =
                DispatcharrAuthSession(
                    baseUrl = "http://evil.example:9191",
                    credentials = ServerCredentials.UsernamePassword("admin", pw),
                    httpClient =
                        createDispatcharrHttpClient(
                            engine =
                                MockEngine {
                                    respond("""{"access":"$tok","refresh":"$ref"}""", HttpStatusCode.OK, wsJsonHeaders())
                                },
                        ),
                )
            shouldThrow<ServerOriginViolationException> {
                KtorDispatcharrNotificationConnector(guarded, foreignSession).connect(onConnected = {}, onFrame = {})
            }
            guarded.close()
        }

        test("KtorDispatcharrNotificationConnector refreshes JWT once on quoted OkHttp HTTP 401") {
            val pw = TestCredentials.password(seed = "disp-ws-401-pw")
            val tok1 = TestCredentials.jwt(seed = "disp-ws-401-1")
            val tok2 = TestCredentials.jwt(seed = "disp-ws-401-2")
            val tok3 = TestCredentials.jwt(seed = "disp-ws-401-3")
            val ref = TestCredentials.token(prefix = "ref", seed = "disp-ws-401-ref")
            val authSession = jwtAuthSession(accessTokens = listOf(tok1, tok2, tok3), refreshToken = ref, password = pw)

            val seenTokens = mutableListOf<String>()
            val failingWsClient =
                createDispatcharrWebSocketClient(
                    engine =
                        MockEngine { req ->
                            seenTokens += req.url.parameters["token"].orEmpty()
                            throw java.net.ProtocolException("Expected HTTP 101 response but was '401 Unauthorized'")
                        },
                    allowedOrigins = webSocketAllowedOrigins("http://localhost"),
                )
            shouldThrow<DispatcharrWsAuthRejectedException> {
                KtorDispatcharrNotificationConnector(failingWsClient, authSession).connect(onConnected = {}, onFrame = {})
            }
            // Initial tok1 failed 401 -> refreshed once to tok2 -> also failed 401 -> invalidated tok2
            seenTokens shouldBe listOf(tok1, tok2)
            authSession.currentJwtLease().shouldBeRight().accessToken shouldBe tok3
            failingWsClient.close()
        }

        test("ReconnectingNotificationListener.isDefaultAuthFailure matches OkHttp quoted 401 and 403 messages") {
            app.hononeko.miru.adapter.http.ReconnectingNotificationListener.isDefaultAuthFailure(
                java.net.ProtocolException("Expected HTTP 101 response but was '401 Unauthorized'"),
            ) shouldBe true
            app.hononeko.miru.adapter.http.ReconnectingNotificationListener.isDefaultAuthFailure(
                java.net.ProtocolException("Expected HTTP 101 response but was '403 Forbidden'"),
            ) shouldBe true
            app.hononeko.miru.adapter.http.ReconnectingNotificationListener.isDefaultAuthFailure(
                java.net.ProtocolException("Expected HTTP 101 response but was '502 Bad Gateway'"),
            ) shouldBe false
        }

        test("DispatcharrAuthSession exposes JWT lease lifecycle only in UsernamePassword mode") {
            val apiKey = TestCredentials.apiKey(seed = "disp-ws-apikey")
            val tokenSession =
                DispatcharrAuthSession(
                    baseUrl = "http://dispatcharr.local:9191",
                    credentials = ServerCredentials.Token(apiKey),
                    httpClient = createDispatcharrHttpClient(engine = MockEngine { respond("", HttpStatusCode.OK) }),
                )
            tokenSession.isJwtAuth shouldBe false
            tokenSession.currentJwtLease().shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

            val pw = TestCredentials.password(seed = "disp-ws-pw")
            val tok1 = TestCredentials.jwt(seed = "disp-ws-tok-1")
            val tok2 = TestCredentials.jwt(seed = "disp-ws-tok-2")
            val ref = TestCredentials.token(prefix = "ref", seed = "disp-ws-ref")
            val jwtSession = jwtAuthSession(accessTokens = listOf(tok1, tok2), refreshToken = ref, password = pw)
            jwtSession.isJwtAuth shouldBe true
            val lease1 = jwtSession.currentJwtLease().shouldBeRight()
            lease1.accessToken shouldBe tok1
            val lease2 = jwtSession.refreshJwtAfterUnauthorized(lease1).shouldBeRight()
            lease2.accessToken shouldBe tok2
            jwtSession.invalidateJwtToken(tok2)
        }
    })
