package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.BackoffPolicy
import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.persistence.model.MediaServerRecord
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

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
    })
