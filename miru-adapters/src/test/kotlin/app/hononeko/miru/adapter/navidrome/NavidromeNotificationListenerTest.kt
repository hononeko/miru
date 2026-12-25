package app.hononeko.miru.adapter.navidrome

import app.hononeko.miru.adapter.BackoffPolicy
import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.auth.TestCredentials
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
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
import io.ktor.utils.io.ByteChannel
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
            val invalidated = nowPlaying.first().shouldBeInstanceOf<MediaServerEvent.SessionsInvalidated>()
            invalidated.reason shouldBe "nowPlayingCount=2"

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

        test("stalled SSE stream triggers readTimeout, transitions to Backoff, and reconnects without killing listener") {
            val password = TestCredentials.password(seed = "nd-sse-timeout-pw")
            val jwt = TestCredentials.jwt(subject = "alice", seed = "nd-sse-timeout-jwt")
            val sseAttempts = AtomicInteger(0)
            val stalledFirst = ByteChannel(autoFlush = true)
            val stalledAfterReconnect = ByteChannel(autoFlush = true)
            val sawBackoff = CompletableDeferred<ConnectionState.Backoff>()
            val reconnectedDeferred = CompletableDeferred<Unit>()
            val eventDeferred = CompletableDeferred<MediaServerEvent>()

            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/auth/login" ->
                            respond(
                                """{"id":"u1","username":"alice","isAdmin":true,"token":"$jwt"}""",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )

                        "/api/events" ->
                            when (sseAttempts.incrementAndGet()) {
                                1 ->
                                    respond(
                                        content = stalledFirst,
                                        status = HttpStatusCode.OK,
                                        headers = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
                                    )

                                2 ->
                                    respond(
                                        content =
                                            """
                                            event: serverStart
                                            data: {"version":"0.55.2"}

                                            """.trimIndent() + "\n",
                                        status = HttpStatusCode.OK,
                                        headers = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
                                    )

                                else ->
                                    respond(
                                        content = stalledAfterReconnect,
                                        status = HttpStatusCode.OK,
                                        headers = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
                                    )
                            }

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val client = createNavidromeSseClient(engine = engine)
            val authSession =
                NavidromeAuthSession(
                    baseUrl = "http://navidrome.local:4533",
                    credentials = ServerCredentials.UsernamePassword("alice", password),
                    httpClient = client,
                )
            val connector =
                KtorNavidromeSseConnector(
                    httpClient = client,
                    authSession = authSession,
                    readTimeout = 50.milliseconds,
                )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val listener =
                NavidromeNotificationListener(
                    connector = connector,
                    scope = scope,
                    backoff = BackoffPolicy(initial = 15.milliseconds, max = 50.milliseconds),
                )

            val stateJob =
                scope.launch {
                    listener.connectionState.collect { state ->
                        if (state is ConnectionState.Backoff && !sawBackoff.isCompleted) {
                            sawBackoff.complete(state)
                        }
                    }
                }
            val reconnectJob =
                scope.launch {
                    listener.reconnected.collect {
                        if (!reconnectedDeferred.isCompleted) reconnectedDeferred.complete(Unit)
                    }
                }
            val eventJob =
                scope.launch {
                    listener.events.collect { event ->
                        if (!eventDeferred.isCompleted) eventDeferred.complete(event)
                    }
                }

            try {
                listener.start()
                withTimeout(5_000) {
                    sawBackoff.await()
                    reconnectedDeferred.await()
                    val event = eventDeferred.await().shouldBeInstanceOf<MediaServerEvent.ActivityEvent>()
                    event.subtitle shouldBe "0.55.2"
                }
                (sseAttempts.get() >= 2) shouldBe true
            } finally {
                listener.stop()
                stateJob.cancel()
                reconnectJob.cancel()
                eventJob.cancel()
                stalledFirst.cancel(IOException("test cleanup"))
                stalledAfterReconnect.cancel(IOException("test cleanup"))
                client.close()
            }
        }

        test("KtorNavidromeSseConnector coalesces 401 onto concurrent rotated JWT and re-authenticates if rotated token fails") {
            val password = TestCredentials.password(seed = "nd-sse-gen-pw")
            val jwtGen1Initial = TestCredentials.jwt(subject = "alice", seed = "nd-sse-gen1-a")
            val jwtGen1Rotated = TestCredentials.jwt(subject = "alice", seed = "nd-sse-gen1-b")
            val jwtGen2Fresh = TestCredentials.jwt(subject = "alice", seed = "nd-sse-gen2")
            var loginCalls = 0
            val sseAuthHeaders = mutableListOf<String?>()
            lateinit var authSession: NavidromeAuthSession

            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/auth/login" -> {
                            loginCalls++
                            val tok = if (loginCalls == 1) jwtGen1Initial else jwtGen2Fresh
                            respond(
                                """{"id":"u1","username":"alice","isAdmin":true,"token":"$tok"}""",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }

                        NavidromeMediaServerAdapter.KEEPALIVE_PATH ->
                            respond(
                                """{"response":"ok","id":"keepalive"}""",
                                HttpStatusCode.OK,
                                headersOf(
                                    HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                                    NAVIDROME_AUTH_HEADER to listOf("Bearer $jwtGen1Rotated"),
                                ),
                            )

                        "/api/events" -> {
                            val auth = req.headers[NAVIDROME_AUTH_HEADER]
                            sseAuthHeaders += auth
                            if (sseAuthHeaders.size == 1) {
                                authSession.getNativeJson(NavidromeMediaServerAdapter.KEEPALIVE_PATH).shouldBeRight()
                                authSession.currentJwt().shouldBeRight() shouldBe jwtGen1Rotated
                                respond("", HttpStatusCode.Unauthorized)
                            } else {
                                respond(
                                    """
                                    event: serverStart
                                    data: {"version":"0.55.2"}

                                    """.trimIndent() + "\n",
                                    HttpStatusCode.OK,
                                    headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
                                )
                            }
                        }

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val client = createNavidromeSseClient(engine = engine)
            authSession =
                NavidromeAuthSession(
                    baseUrl = "http://navidrome.local:4533",
                    credentials = ServerCredentials.UsernamePassword("alice", password),
                    httpClient = client,
                )
            val connector = KtorNavidromeSseConnector(httpClient = client, authSession = authSession)

            var connected = false
            connector.connect(onConnected = { connected = true }, onFrame = {})

            connected shouldBe true
            // Rotating jwtGen1Initial -> jwtGen1Rotated bumped generation (1 -> 2), so SSE retried with jwtGen1Rotated without re-login.
            loginCalls shouldBe 1
            sseAuthHeaders shouldContainExactly listOf("Bearer $jwtGen1Initial", "Bearer $jwtGen1Rotated")
            authSession.currentJwtLease().shouldBeRight() shouldBe NavidromeJwtLease(jwtGen1Rotated, generation = 2L)

            // If the rotated token itself (gen 2) later receives 401, refreshJwtAfterUnauthorized triggers /auth/login (gen 3).
            val relogged = authSession.refreshJwtAfterUnauthorized(NavidromeJwtLease(jwtGen1Rotated, generation = 2L)).shouldBeRight()
            relogged shouldBe NavidromeJwtLease(jwtGen2Fresh, generation = 3L)
            loginCalls shouldBe 2

            // A stale generation-1 or generation-2 lease refreshes by reusing generation 3 without another /auth/login.
            val deduped = authSession.refreshJwtAfterUnauthorized(NavidromeJwtLease(jwtGen1Initial, generation = 1L)).shouldBeRight()
            deduped shouldBe NavidromeJwtLease(jwtGen2Fresh, generation = 3L)
            loginCalls shouldBe 2
            client.close()
        }

        test("KtorNavidromeSseConnector keeps cached JWT on HTTP 403 Forbidden and invalidates it on persistent HTTP 401") {
            val password = TestCredentials.password(seed = "nd-sse-403-pw")
            val jwt403 = TestCredentials.jwt(subject = "alice", seed = "nd-sse-403-jwt")
            var loginCalls403 = 0
            val forbiddenEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/auth/login" -> {
                            loginCalls403++
                            respond(
                                """{"id":"u1","username":"alice","isAdmin":false,"token":"$jwt403"}""",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }

                        "/api/events" -> respond("", HttpStatusCode.Forbidden)
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val forbiddenClient = createNavidromeSseClient(engine = forbiddenEngine)
            val forbiddenSession =
                NavidromeAuthSession(
                    baseUrl = "http://navidrome.local:4533",
                    credentials = ServerCredentials.UsernamePassword("alice", password),
                    httpClient = forbiddenClient,
                )
            val forbiddenErr =
                shouldThrow<NavidromeSseAuthRejectedException> {
                    KtorNavidromeSseConnector(httpClient = forbiddenClient, authSession = forbiddenSession)
                        .connect(onConnected = {}, onFrame = {})
                }
            forbiddenErr.statusCode shouldBe HttpStatusCode.Forbidden.value
            forbiddenSession.currentJwt().shouldBeRight() shouldBe jwt403
            loginCalls403 shouldBe 1
            forbiddenClient.close()

            val jwt401First = TestCredentials.jwt(subject = "alice", seed = "nd-sse-401-a")
            val jwt401Second = TestCredentials.jwt(subject = "alice", seed = "nd-sse-401-b")
            val jwt401Third = TestCredentials.jwt(subject = "alice", seed = "nd-sse-401-c")
            var loginCalls401 = 0
            val unauthEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/auth/login" -> {
                            loginCalls401++
                            val token =
                                when (loginCalls401) {
                                    1 -> jwt401First
                                    2 -> jwt401Second
                                    else -> jwt401Third
                                }
                            respond(
                                """{"id":"u1","username":"alice","isAdmin":true,"token":"$token"}""",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }

                        "/api/events" -> respond("", HttpStatusCode.Unauthorized)
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val unauthClient = createNavidromeSseClient(engine = unauthEngine)
            val unauthSession =
                NavidromeAuthSession(
                    baseUrl = "http://navidrome.local:4533",
                    credentials = ServerCredentials.UsernamePassword("alice", password),
                    httpClient = unauthClient,
                )
            val unauthErr =
                shouldThrow<NavidromeSseAuthRejectedException> {
                    KtorNavidromeSseConnector(httpClient = unauthClient, authSession = unauthSession)
                        .connect(onConnected = {}, onFrame = {})
                }
            unauthErr.statusCode shouldBe HttpStatusCode.Unauthorized.value
            loginCalls401 shouldBe 2
            unauthSession.currentJwt().shouldBeRight() shouldBe jwt401Third
            loginCalls401 shouldBe 3
            unauthClient.close()
        }
    })
