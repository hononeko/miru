package app.hononeko.miru.adapter.navidrome

import app.hononeko.miru.adapter.BackoffPolicy
import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class NavidromeNotificationListenerTest :
    FunSpec({
        test("NavidromeSseParser converts real Navidrome camelCase and legacy snake_case SSE frames") {
            val scanRunning =
                NavidromeSseParser.parse(
                    NavidromeSseFrame(
                        event = "scanStatus",
                        data = """{"scanning":true,"count":42,"folderCount":3,"elapsedTime":1200}""",
                    ),
                )
            scanRunning shouldHaveSize 1
            val actRunning = scanRunning.first().shouldBeInstanceOf<MediaServerEvent.ActivityEvent>()
            actRunning.event shouldBe "started"
            actRunning.subtitle shouldBe "42 items, 3 folders"

            val scanDone =
                NavidromeSseParser.parse(
                    NavidromeSseFrame(
                        event = "scan_progress",
                        data = """{"scanning":false,"count":100,"folderCount":5}""",
                    ),
                    defaultSectionId = "1",
                )
            scanDone shouldHaveSize 2
            scanDone[0].shouldBeInstanceOf<MediaServerEvent.ActivityEvent>().event shouldBe "ended"
            val doneTimeline = scanDone[1].shouldBeInstanceOf<MediaServerEvent.TimelineEvent>()
            doneTimeline.metadataState shouldBe "finished"
            doneTimeline.sectionId shouldBe "1"

            val refresh =
                NavidromeSseParser.parse(
                    NavidromeSseFrame(
                        event = "refreshResource",
                        data = """{"artist":["ar-1"],"album":["al-2"],"song":["tr-3"]}""",
                    ),
                )
            refresh shouldHaveSize 3
            refresh.map { (it as MediaServerEvent.TimelineEvent).itemType } shouldBe
                listOf(LibraryItemType.ARTIST, LibraryItemType.ALBUM, LibraryItemType.TRACK)

            // Real Navidrome wildcard payload: {"*":"*"} (JSON string, not array)
            val wildcardString =
                NavidromeSseParser.parse(
                    NavidromeSseFrame(event = "refreshResource", data = """{"*":"*"}"""),
                )
            wildcardString shouldHaveSize 1
            wildcardString.first().shouldBeInstanceOf<MediaServerEvent.TimelineEvent>().itemId shouldBe "*"

            val wildcardArray =
                NavidromeSseParser.parse(
                    NavidromeSseFrame(event = "refresh_resource", data = """{"*":["*"]}"""),
                )
            wildcardArray shouldHaveSize 1
            wildcardArray.first().shouldBeInstanceOf<MediaServerEvent.TimelineEvent>().itemId shouldBe "*"

            val serverStart =
                NavidromeSseParser.parse(
                    NavidromeSseFrame(
                        event = "serverStart",
                        data = """{"startTime":"2026-01-01T00:00:00Z","version":"0.55.2"}""",
                    ),
                )
            serverStart shouldHaveSize 1
            serverStart.first().shouldBeInstanceOf<MediaServerEvent.ActivityEvent>().subtitle shouldBe "0.55.2"

            val nowPlaying =
                NavidromeSseParser.parse(
                    NavidromeSseFrame(event = "nowPlayingCount", data = """{"count":2}"""),
                )
            nowPlaying shouldHaveSize 1
            nowPlaying.first().shouldBeInstanceOf<MediaServerEvent.PlayingEvent>()

            NavidromeSseParser.parse(NavidromeSseFrame(event = "keepAlive", data = "{}")).shouldBeEmpty()
            NavidromeSseParser.parse(NavidromeSseFrame(event = "scanStatus", data = "{bad")).shouldBeEmpty()
        }

        test(
            "KtorNavidromeSseConnector authenticates via header, retries once on 401, captures rotated JWT, " +
                "and rejects non-SSE responses",
        ) {
            var loginCalls = 0
            var sseCalls = 0
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/auth/login" -> {
                            loginCalls++
                            val tok = if (loginCalls == 1) "jwt-first-secret" else "jwt-second-secret"
                            respond(
                                """{"id":"u1","username":"alice","isAdmin":true,"token":"$tok"}""",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }

                        "/api/events" -> {
                            sseCalls++
                            req.url.parameters["jwt"] shouldBe null
                            if (sseCalls == 1) {
                                req.headers[NAVIDROME_AUTH_HEADER] shouldBe "Bearer jwt-first-secret"
                                respond("", HttpStatusCode.Unauthorized)
                            } else {
                                req.headers[NAVIDROME_AUTH_HEADER] shouldBe "Bearer jwt-second-secret"
                                val ssePayload =
                                    """
                                    : comment
                                    event: scanStatus
                                    data: {"scanning":false,"count":12}

                                    event: serverStart
                                    data: {"version":"0.55.2"}

                                    event: scanStatus
                                    data: {"scanning":true,"truncated":true}
                                    """.trimIndent()
                                respond(
                                    ssePayload,
                                    HttpStatusCode.OK,
                                    headersOf(
                                        HttpHeaders.ContentType to listOf(ContentType.Text.EventStream.toString()),
                                        NAVIDROME_AUTH_HEADER to listOf("Bearer jwt-rotated-sse"),
                                    ),
                                )
                            }
                        }

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val client = createNavidromeSseClient(engine = engine)
            val authSession =
                NavidromeAuthSession(
                    baseUrl = "http://navidrome.local:4533",
                    credentials = ServerCredentials.UsernamePassword("alice", "pw"),
                    httpClient = client,
                )
            val connector = KtorNavidromeSseConnector(httpClient = client, authSession = authSession)

            val frames = mutableListOf<NavidromeSseFrame>()
            var connected = false
            connector.connect(
                onConnected = { connected = true },
                onFrame = { frames += it },
            )
            connected shouldBe true
            frames shouldHaveSize 2
            frames[0].event shouldBe "scanStatus"
            frames[1].event shouldBe "serverStart"
            loginCalls shouldBe 2
            sseCalls shouldBe 2
            authSession.currentJwt().getOrNull() shouldBe "jwt-rotated-sse"
            client.close()
        }

        test(
            "KtorNavidromeSseConnector rejects persistent 401 and HTML responses with typed exceptions",
        ) {
            val badCredsEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/auth/login" -> respond("", HttpStatusCode.Unauthorized)
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val badClient = createNavidromeSseClient(engine = badCredsEngine)
            val badAuthSession =
                NavidromeAuthSession(
                    baseUrl = "http://navidrome.local:4533",
                    credentials = ServerCredentials.UsernamePassword("alice", "wrong-pw"),
                    httpClient = badClient,
                )
            val badErr =
                shouldThrow<NavidromeSseAuthRejectedException> {
                    KtorNavidromeSseConnector(httpClient = badClient, authSession = badAuthSession)
                        .connect(onConnected = {}, onFrame = {})
                }
            badErr.message.orEmpty() shouldNotContain "wrong-pw"
            badClient.close()

            val htmlEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/auth/login" ->
                            respond(
                                """{"id":"u1","username":"alice","isAdmin":true,"token":"jwt-ok"}""",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )

                        "/api/events" ->
                            respond(
                                "<html><body>Navidrome SPA</body></html>",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString()),
                            )

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val htmlClient = createNavidromeSseClient(engine = htmlEngine)
            val htmlSession =
                NavidromeAuthSession(
                    baseUrl = "http://navidrome.local:4533",
                    credentials = ServerCredentials.UsernamePassword("alice", "pw"),
                    httpClient = htmlClient,
                )
            shouldThrow<IllegalStateException> {
                KtorNavidromeSseConnector(httpClient = htmlClient, authSession = htmlSession)
                    .connect(onConnected = {}, onFrame = {})
            }
            htmlClient.close()
        }

        test("NavidromeNotificationListener emits events, reconnects after transient failure, and stops cleanly") {
            val attempts = AtomicInteger(0)
            val reconnectedDeferred = CompletableDeferred<Unit>()
            val eventDeferred = CompletableDeferred<MediaServerEvent>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

            val connector =
                NavidromeSseConnector { onConnected, onFrame ->
                    when (attempts.incrementAndGet()) {
                        1 -> {
                            onConnected()
                            onFrame(NavidromeSseFrame("server_start", """{"version":"0.55.2"}"""))
                            throw IOException("Stream drop on /api/events?jwt=secret-jwt-999")
                        }

                        2 -> {
                            onConnected()
                            reconnectedDeferred.await()
                        }

                        else -> Unit
                    }
                }

            val listener =
                NavidromeNotificationListener(
                    connector = connector,
                    scope = scope,
                    backoff = BackoffPolicy(initial = 10.milliseconds, max = 50.milliseconds),
                )

            val eventJob =
                scope.launch {
                    listener.events.collect { event ->
                        if (!eventDeferred.isCompleted) eventDeferred.complete(event)
                    }
                }
            val reconnectJob =
                scope.launch {
                    listener.reconnected.collect {
                        if (!reconnectedDeferred.isCompleted) reconnectedDeferred.complete(Unit)
                    }
                }

            listener.start()
            withTimeout(5_000) {
                val firstEvent = eventDeferred.await()
                firstEvent.shouldBeInstanceOf<MediaServerEvent.ActivityEvent>().subtitle shouldBe "0.55.2"
                reconnectedDeferred.await()
            }

            listener.stop()
            listener.connectionState.value shouldBe ConnectionState.Stopped
            eventJob.cancel()
            reconnectJob.cancel()
        }

        test("NavidromeMediaServerProvider wires SSE listener in USERNAME_PASSWORD mode when websocketEnabled is true") {
            val engine = MockEngine { respond("", HttpStatusCode.NotFound) }
            val provider = NavidromeMediaServerProvider(httpClientEngineFactory = { engine })
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            val openedWithSse =
                provider.openConnection(
                    config =
                        ServerInstanceConnectionConfig(
                            baseUrl = "http://navidrome.local:4533",
                            credentials = ServerCredentials.UsernamePassword("alice", "pw"),
                            pollIntervalSeconds = 15,
                            websocketEnabled = true,
                        ),
                    pipelineScope = scope,
                )
            openedWithSse.notificationSource.shouldNotBeNull()
            openedWithSse.onClose()

            val openedWithoutSse =
                provider.openConnection(
                    config =
                        ServerInstanceConnectionConfig(
                            baseUrl = "http://navidrome.local:4533",
                            credentials = ServerCredentials.UsernamePassword("alice", "pw"),
                            pollIntervalSeconds = 15,
                            websocketEnabled = false,
                        ),
                    pipelineScope = scope,
                )
            openedWithoutSse.notificationSource shouldBe null
            openedWithoutSse.onClose()
        }
    })
