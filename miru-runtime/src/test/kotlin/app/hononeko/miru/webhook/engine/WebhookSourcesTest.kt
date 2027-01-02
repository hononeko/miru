package app.hononeko.miru.webhook.engine

import app.hononeko.miru.adapter.RealtimeConnectionSignal
import app.hononeko.miru.adapter.ReconcileHealthSignal
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.session.event.SessionEvent
import app.hononeko.miru.session.event.StopReason
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.time.Duration.Companion.milliseconds
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.RecordingWebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import app.hononeko.miru.webhook.WebhookServerPayload
import app.hononeko.miru.webhook.WebhookUserPayload
import app.hononeko.miru.webhook.testActiveSession
import app.hononeko.miru.webhook.testPlaybackHistory
import app.hononeko.miru.webhook.testWebhookTarget

/**
 * Helper that pairs a [SessionWebhookSource] with an in-memory [WebhookRail] and drains every
 * emitted event synchronously so source + rail rules can be asserted without DB, HTTP, or sleeps.
 */
private class SynchronousSessionRailHarness(
    targets: List<WebhookTargetRecord>,
    resolver: WebhookContextResolver =
        FakeWebhookContextResolver(
            servers =
                mapOf(
                    "srv-1" to WebhookServerPayload("srv-1", "Main Plex", "https://plex.example.com"),
                    "srv-2" to WebhookServerPayload("srv-2", "Studio Jellyfin", null),
                ),
            users =
                mapOf(
                    "u-1" to WebhookUserPayload("u-1", "alice", "Alice"),
                    "u-2" to WebhookUserPayload("u-2", "bob", "Bob"),
                ),
        ),
    watchedThresholdPercent: Int = 85,
    deviceSeenChecker: (suspend (userId: String, playerMachineId: String) -> Boolean?)? = null,
    supportsUserIdentityProvider: suspend (serverId: String) -> Boolean = { true },
    isAnonymousUserProvider: suspend (userId: String) -> Boolean = { false },
) {
    private val pendingCommands = mutableListOf<suspend () -> List<OutboundWebhookMatch>>()
    val emitter = RecordingWebhookEmitter()
    val rail: WebhookRail
    val sink: RecordingWebhookDeliverySink

    init {
        val (r, s, _) = createInMemoryWebhookRail(targets = targets, resolver = resolver)
        rail = r
        sink = s
    }

    val source =
        SessionWebhookSource(
            emitter =
                WebhookEmitter { event ->
                    emitter.emit(event)
                    pendingCommands += { rail.process(event) }
                    true
                },
            watchedThresholdPercent = watchedThresholdPercent,
            onConcurrentStreamsChanged = { userId, count, isStop ->
                pendingCommands += {
                    rail.syncConcurrentStreamsNow(userId = userId, streamCount = count, isStop = isStop)
                    emptyList()
                }
            },
            onBandwidthChanged = { serverId, wanKbps, totalKbps ->
                pendingCommands += {
                    rail.syncBandwidthNow(serverId = serverId, wanBandwidthKbps = wanKbps, totalBandwidthKbps = totalKbps)
                    emptyList()
                }
            },
            deviceSeenChecker = deviceSeenChecker,
            supportsUserIdentityProvider = supportsUserIdentityProvider,
            isAnonymousUserProvider = isAnonymousUserProvider,
        )

    suspend fun handle(
        event: SessionEvent,
        activeSessions: List<ActiveSessionRecord>,
    ): List<OutboundWebhookMatch> {
        pendingCommands.clear()
        source.onSessionEvent(event, activeSessions)
        val commands = pendingCommands.toList()
        pendingCommands.clear()
        return commands.flatMap { it() }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class WebhookSourcesTest :
    FunSpec({
        test("SessionWebhookSource emits transcode.started once per video transcode transition and honors transcode4kOnly + cooldown") {
            val allTarget = testWebhookTarget(id = "wh-all", events = listOf(WebhookEventType.TRANSCODE_STARTED), cooldownSeconds = 60)
            val only4kTarget =
                testWebhookTarget(
                    id = "wh-4k",
                    events = listOf(WebhookEventType.TRANSCODE_STARTED),
                    cooldownSeconds = 60,
                    transcode4kOnly = true,
                )
            val disabledTarget = testWebhookTarget(id = "wh-off", enabled = false, events = listOf(WebhookEventType.TRANSCODE_STARTED))
            val harness = SynchronousSessionRailHarness(listOf(allTarget, only4kTarget, disabledTarget))

            // 1080p direct play -> no transcode.started emitted
            val directSession = testActiveSession(videoDecision = "direct_play", streamDecision = "direct_play", videoResolution = "1080p")
            harness
                .handle(SessionEvent.SessionStarted("srv-1", directSession.key, 10_000L, directSession), listOf(directSession))
                .shouldBeEmpty()
            harness.emitter.eventsOf<WebhookEvent.TranscodeStarted>().shouldBeEmpty()

            // Transition into 1080p video transcode -> fires only wh-all
            val transcode1080 =
                directSession.copy(
                    streamTech =
                        directSession.streamTech.copy(
                            streamDecision = "transcode",
                            videoDecision = "transcode",
                            transcodeVideoCodec = "h264",
                            hwTranscode = true,
                        ),
                )
            val firstMatches =
                harness.handle(
                    SessionEvent.SessionUpdated("srv-1", transcode1080.key, 20_000L, transcode1080, "playing", "direct_play", true),
                    listOf(transcode1080),
                )
            firstMatches shouldHaveSize 1
            firstMatches[0].target.id shouldBe "wh-all"
            firstMatches[0].payload.event shouldBe "transcode.started"
            firstMatches[0].payload.details["hwTranscode"]?.jsonPrimitive?.boolean shouldBe true
            firstMatches[0].payload.details["is4k"]?.jsonPrimitive?.boolean shouldBe false

            // Subsequent update still transcoding -> deduplicated at source
            harness
                .handle(
                    SessionEvent.SessionUpdated("srv-1", transcode1080.key, 30_000L, transcode1080, "playing", "transcode", false),
                    listOf(transcode1080),
                ).shouldBeEmpty()

            // Flaps back to direct play, then transcode within 60s cooldown -> suppressed by rail cooldown
            harness
                .handle(
                    SessionEvent.SessionUpdated("srv-1", directSession.key, 40_000L, directSession, "playing", "transcode", true),
                    listOf(directSession),
                ).shouldBeEmpty()
            harness
                .handle(
                    SessionEvent.SessionUpdated("srv-1", transcode1080.key, 50_000L, transcode1080, "playing", "direct_play", true),
                    listOf(transcode1080),
                ).shouldBeEmpty()

            // 4K video transcode on a new session -> fires both wh-all and wh-4k
            val transcode4k =
                testActiveSession(
                    sessionKey = "11",
                    ratingKey = "rk-4k",
                    streamDecision = "transcode",
                    videoDecision = "transcode",
                    videoResolution = "4k",
                )
            val fourKMatches =
                harness.handle(
                    SessionEvent.SessionStarted("srv-1", transcode4k.key, 55_000L, transcode4k),
                    listOf(transcode1080, transcode4k),
                )
            fourKMatches.map { it.target.id } shouldBe listOf("wh-all", "wh-4k")
            fourKMatches[1].payload.details["is4k"]?.jsonPrimitive?.boolean shouldBe true
        }

        test(
            "stream.concurrent_limit fires when active user streams exceed threshold, respects cooldown, " +
                "and supports per-target thresholds",
        ) {
            val lowTarget =
                testWebhookTarget(
                    id = "wh-2",
                    events = listOf(WebhookEventType.STREAM_CONCURRENT_LIMIT),
                    concurrentStreamThreshold = 2,
                    cooldownSeconds = 60,
                )
            val highTarget =
                testWebhookTarget(
                    id = "wh-3",
                    events = listOf(WebhookEventType.STREAM_CONCURRENT_LIMIT),
                    concurrentStreamThreshold = 3,
                    cooldownSeconds = 60,
                )
            val harness = SynchronousSessionRailHarness(listOf(lowTarget, highTarget))
            val s1 = testActiveSession(sessionKey = "1", ratingKey = "m1")
            val s2 = testActiveSession(sessionKey = "2", ratingKey = "m2")
            val s3 = testActiveSession(sessionKey = "3", ratingKey = "m3")
            val s4 = testActiveSession(sessionKey = "4", ratingKey = "m4")

            // 2 active streams (equal to min threshold) -> no concurrent_limit emitted
            harness.handle(SessionEvent.SessionStarted("srv-1", s2.key, 10_000L, s2), listOf(s1, s2)).shouldBeEmpty()
            harness.emitter.eventsOf<WebhookEvent.StreamConcurrentLimit>().shouldBeEmpty()

            // 3 active streams -> fires only wh-2
            val fired = harness.handle(SessionEvent.SessionStarted("srv-1", s3.key, 20_000L, s3), listOf(s1, s2, s3))
            fired.map { it.target.id } shouldBe listOf("wh-2")
            fired[0].payload.event shouldBe "stream.concurrent_limit"
            fired[0].payload.details["activeStreamCount"]?.jsonPrimitive?.int shouldBe 3
            fired[0].payload.details["threshold"]?.jsonPrimitive?.int shouldBe 2

            // Same 3 streams updated -> no repeat
            harness
                .handle(SessionEvent.SessionUpdated("srv-1", s3.key, 30_000L, s3, "playing", "direct_play", false), listOf(s1, s2, s3))
                .shouldBeEmpty()

            // 4th stream at t=50s -> wh-2 suppressed by 60s cooldown, wh-3 (> threshold 3) fires!
            val fourthMatches =
                harness.handle(SessionEvent.SessionStarted("srv-1", s4.key, 50_000L, s4), listOf(s1, s2, s3, s4))
            fourthMatches.map { it.target.id } shouldBe listOf("wh-3")
            fourthMatches[0].payload.details["activeStreamCount"]?.jsonPrimitive?.int shouldBe 4
            fourthMatches[0].payload.details["threshold"]?.jsonPrimitive?.int shouldBe 3

            // Stop s4 and s3, then exceed threshold 2 again after cooldown -> wh-2 fires again
            harness.handle(
                SessionEvent.SessionStopped("srv-1", s4.key, 60_000L, s4, null, false, StopReason.EXPLICIT_STOP),
                listOf(s1, s2, s3),
            )
            harness.handle(
                SessionEvent.SessionStopped("srv-1", s3.key, 65_000L, s3, null, false, StopReason.EXPLICIT_STOP),
                listOf(s1, s2),
            )
            val firedAgain = harness.handle(SessionEvent.SessionStarted("srv-1", s3.key, 100_000L, s3), listOf(s1, s2, s3))
            firedAgain.map { it.target.id } shouldBe listOf("wh-2")
        }

        test("stream.concurrent_limit ignores streams with missedPolls and does not re-alert across transient poll hiccups") {
            val target =
                testWebhookTarget(
                    events = listOf(WebhookEventType.STREAM_CONCURRENT_LIMIT),
                    concurrentStreamThreshold = 2,
                    cooldownSeconds = 0,
                )
            val harness = SynchronousSessionRailHarness(listOf(target))
            val s1 = testActiveSession(sessionKey = "1", ratingKey = "m1")
            val s2 = testActiveSession(sessionKey = "2", ratingKey = "m2")
            val s3 = testActiveSession(sessionKey = "3", ratingKey = "m3")

            suspend fun onUpdate(
                session: ActiveSessionRecord,
                vararg activeSessions: ActiveSessionRecord,
            ) = harness.handle(
                SessionEvent.SessionUpdated("srv-1", session.key, 10_000L, session, "playing", "direct_play", false),
                activeSessions.toList(),
            )

            // Viewer switched title: s1 missed a poll -> only 2 active streams
            onUpdate(s3, s1.copy(missedPolls = 1), s2, s3).shouldBeEmpty()

            // Hiccup resolved -> 3 active streams -> fires
            onUpdate(s3, s1, s2, s3) shouldHaveSize 1

            // Another hiccup does not reset the watermark
            onUpdate(s3, s1.copy(missedPolls = 1), s2, s3).shouldBeEmpty()
            onUpdate(s3, s1, s2, s3).shouldBeEmpty()

            // Once s1 actually ends, returning to 3 streams fires again
            onUpdate(s3, s2, s3).shouldBeEmpty()
            onUpdate(s3, s1, s2, s3) shouldHaveSize 1
        }

        test("stream.buffering_spike triggers per-target sliding window and threshold and clears on SessionStopped") {
            val strictTarget =
                testWebhookTarget(
                    id = "wh-strict",
                    events = listOf(WebhookEventType.STREAM_BUFFERING_SPIKE),
                    bufferingSpikeThreshold = 3,
                    bufferingWindowSeconds = 60,
                    cooldownSeconds = 30,
                )
            val looseTarget =
                testWebhookTarget(
                    id = "wh-loose",
                    events = listOf(WebhookEventType.STREAM_BUFFERING_SPIKE),
                    bufferingSpikeThreshold = 2,
                    bufferingWindowSeconds = 60,
                    cooldownSeconds = 60,
                )
            val harness = SynchronousSessionRailHarness(listOf(strictTarget, looseTarget))
            val buffering = testActiveSession(state = "buffering")

            // Buffer #1 at t=10s (outside later 60s window at t=100s) -> nothing
            harness
                .handle(
                    SessionEvent.SessionUpdated("srv-1", buffering.key, 10_000L, buffering, "playing", "direct_play", false),
                    listOf(buffering),
                ).shouldBeEmpty()

            // Duplicate buffering -> buffering update ignored
            harness
                .handle(
                    SessionEvent.SessionUpdated("srv-1", buffering.key, 15_000L, buffering, "buffering", "direct_play", false),
                    listOf(buffering),
                ).shouldBeEmpty()

            // Buffer #2 at t=80s -> only 1 inside [20s..80s] -> neither target fires
            harness
                .handle(
                    SessionEvent.SessionUpdated("srv-1", buffering.key, 80_000L, buffering, "playing", "direct_play", false),
                    listOf(buffering),
                ).shouldBeEmpty()

            // Buffer #3 at t=90s -> 2 inside [30s..90s] -> wh-loose fires (threshold 2), wh-strict does not (threshold 3)
            val looseSpiked =
                harness.handle(
                    SessionEvent.SessionUpdated("srv-1", buffering.key, 90_000L, buffering, "playing", "direct_play", false),
                    listOf(buffering),
                )
            looseSpiked.map { it.target.id } shouldBe listOf("wh-loose")
            looseSpiked[0].payload.details["bufferingCount"]?.jsonPrimitive?.int shouldBe 2

            // Buffer #4 at t=100s -> 3 inside [40s..100s] -> wh-strict fires (wh-loose in 60s cooldown)
            val strictSpiked =
                harness.handle(
                    SessionEvent.SessionUpdated("srv-1", buffering.key, 100_000L, buffering, "playing", "direct_play", false),
                    listOf(buffering),
                )
            strictSpiked.map { it.target.id } shouldBe listOf("wh-strict")
            strictSpiked[0].payload.event shouldBe "stream.buffering_spike"
            strictSpiked[0].payload.details["bufferingCount"]?.jsonPrimitive?.int shouldBe 3
            strictSpiked[0].payload.details["windowSeconds"]?.jsonPrimitive?.int shouldBe 60

            // Within 30s cooldown -> suppressed
            harness
                .handle(
                    SessionEvent.SessionUpdated("srv-1", buffering.key, 110_000L, buffering, "playing", "direct_play", false),
                    listOf(buffering),
                ).shouldBeEmpty()

            // Session stop clears buffering history
            harness.handle(
                SessionEvent.SessionStopped("srv-1", buffering.key, 120_000L, buffering, null, false, StopReason.EXPLICIT_STOP),
                emptyList(),
            )
            harness.handle(SessionEvent.SessionStarted("srv-1", buffering.key, 150_000L, buffering), listOf(buffering)).shouldBeEmpty()
        }

        test(
            "playback.watched fires only when newlyWatched with history, uses peak streamTech, omits nulls, scopes cooldown, " +
                "and cleans transcode state",
        ) {
            val watchedTarget =
                testWebhookTarget(
                    id = "wh-watched",
                    events = listOf(WebhookEventType.PLAYBACK_WATCHED, WebhookEventType.TRANSCODE_STARTED),
                    cooldownSeconds = 60,
                )
            val otherTarget = testWebhookTarget(id = "wh-other", events = listOf(WebhookEventType.SERVER_RECOVERED))
            val disabledTarget = testWebhookTarget(id = "wh-off", enabled = false, events = listOf(WebhookEventType.PLAYBACK_WATCHED))
            val harness = SynchronousSessionRailHarness(listOf(watchedTarget, otherTarget, disabledTarget), watchedThresholdPercent = 85)

            val session =
                testActiveSession(
                    sessionKey = "42",
                    ratingKey = "ep-1",
                    userId = "u-1",
                    state = "playing",
                    streamDecision = "transcode",
                    videoDecision = "transcode",
                    hwTranscode = true,
                )
            // Start transcoding so we can also assert stop cleans up live transcode state
            harness.handle(SessionEvent.SessionStarted("srv-1", session.key, 10_000L, session), listOf(session)) shouldHaveSize 1

            val richHistory = testPlaybackHistory(id = "hist-1", serverId = "srv-1", userId = "u-1")

            // newlyWatched = false or null history -> suppressed
            harness
                .handle(
                    SessionEvent.SessionStopped("srv-1", session.key, 100_000L, session, richHistory, false, StopReason.VANISHED, false),
                    emptyList(),
                ).shouldBeEmpty()
            harness
                .handle(
                    SessionEvent.SessionStopped("srv-1", session.key, 100_000L, session, null, false, StopReason.VANISHED, true),
                    emptyList(),
                ).shouldBeEmpty()

            // newlyWatched = true with history -> fires playback.watched
            val matches =
                harness.handle(
                    SessionEvent.SessionStopped("srv-1", session.key, 100_000L, session, richHistory, false, StopReason.VANISHED, true),
                    emptyList(),
                )
            matches shouldHaveSize 1
            val payload = matches[0].payload
            payload.event shouldBe "playback.watched"
            payload.user.shouldNotBeNull().displayName shouldBe "Alice"
            val payloadSession = payload.session.shouldNotBeNull()
            payloadSession.state shouldBe "stopped"
            payloadSession.streamDecision shouldBe "transcode"
            payloadSession.hwTranscode shouldBe true
            payloadSession.title shouldBe "Half Loop"
            payloadSession.grandparentTitle shouldBe "Severance"
            payload.details["historyId"]?.jsonPrimitive?.content shouldBe "hist-1"
            payload.details["ratingKey"]?.jsonPrimitive?.content shouldBe "ep-1"
            payload.details["parentTitle"]?.jsonPrimitive?.content shouldBe "Season 1"
            payload.details["parentIndex"]?.jsonPrimitive?.int shouldBe 1
            payload.details["mediaIndex"]?.jsonPrimitive?.int shouldBe 2
            payload.details["year"]?.jsonPrimitive?.int shouldBe 2022
            payload.details["librarySectionKey"]?.jsonPrimitive?.content shouldBe "2"
            payload.details["durationMs"]?.jsonPrimitive?.long shouldBe 3_000_000L
            payload.details["viewOffsetMs"]?.jsonPrimitive?.long shouldBe 2_775_000L
            payload.details["watchedDurationSec"]?.jsonPrimitive?.int shouldBe 2_760
            payload.details["pausedDurationSec"]?.jsonPrimitive?.int shouldBe 45
            payload.details["completionPercent"]?.jsonPrimitive?.double shouldBe 92.5
            payload.details["watchedThresholdPercent"]?.jsonPrimitive?.int shouldBe 85
            payload.details["startedAtMs"]?.jsonPrimitive?.long shouldBe 1_000L
            payload.details["stoppedAtMs"]?.jsonPrimitive?.long shouldBe 100_000L
            payload.details["stopReason"]?.jsonPrimitive?.content shouldBe "VANISHED"

            // Restarting the same transcoding session after cooldown fires transcode.started again because stop cleaned up state
            val restarted = harness.handle(SessionEvent.SessionStarted("srv-1", session.key, 110_000L, session), listOf(session))
            restarted.map { it.payload.event } shouldBe listOf("transcode.started")

            // Same (serverId, userId, ratingKey) within 60s cooldown -> suppressed
            harness
                .handle(
                    SessionEvent.SessionStopped(
                        "srv-1",
                        session.key,
                        120_000L,
                        session,
                        richHistory,
                        false,
                        StopReason.EXPLICIT_STOP,
                        true,
                    ),
                    emptyList(),
                ).shouldBeEmpty()

            // Another user on the same item -> fires
            val bobSession = session.copy(userId = "u-2")
            val bobHistory = richHistory.copy(id = "hist-2", userId = "u-2")
            harness.handle(
                SessionEvent.SessionStopped(
                    "srv-1",
                    bobSession.key,
                    125_000L,
                    bobSession,
                    bobHistory,
                    false,
                    StopReason.EXPLICIT_STOP,
                    true,
                ),
                emptyList(),
            ) shouldHaveSize 1

            // Same user on next episode -> fires and omits null optional fields
            val nextSession = testActiveSession(sessionKey = "43", ratingKey = "ep-2", userId = "u-1")
            val bareHistory =
                richHistory.copy(
                    id = "hist-3",
                    media = MediaMetadataRecord(ratingKey = "ep-2", mediaType = "movie", title = "Arrival", durationMs = 6_000_000L),
                )
            val nextMatches =
                harness.handle(
                    SessionEvent.SessionStopped(
                        "srv-1",
                        nextSession.key,
                        130_000L,
                        nextSession,
                        bareHistory,
                        false,
                        StopReason.CRASH_RECOVERY,
                        true,
                    ),
                    emptyList(),
                )
            nextMatches shouldHaveSize 1
            val nextDetails = nextMatches[0].payload.details
            nextDetails shouldNotContainKey "parentTitle"
            nextDetails shouldNotContainKey "parentIndex"
            nextDetails shouldNotContainKey "mediaIndex"
            nextDetails shouldNotContainKey "year"
            nextDetails shouldNotContainKey "librarySectionKey"
            nextDetails["stopReason"]?.jsonPrimitive?.content shouldBe "CRASH_RECOVERY"

            // Same user+item on a different serverId -> fires independently
            val otherServerSession = session.copy(serverId = "srv-2")
            val otherServerHistory = richHistory.copy(id = "hist-4", serverId = "srv-2")
            harness.handle(
                SessionEvent.SessionStopped(
                    "srv-2",
                    otherServerSession.key,
                    135_000L,
                    otherServerSession,
                    otherServerHistory,
                    false,
                    StopReason.EXPLICIT_STOP,
                    true,
                ),
                emptyList(),
            ) shouldHaveSize 1
        }

        test("ServerHealthWebhookSource suppresses transient blips and tracks outage state independently per server") {
            val emitter = RecordingWebhookEmitter()
            val healthSource = ServerHealthWebhookSource(emitter = emitter, unreachableFailureThreshold = 3)

            // 2 failures on srv-1 then recovery -> transient blip, zero events
            healthSource.onHealthSignal(ReconcileHealthSignal(false, "timeout", 1_000L, serverId = "srv-1"))
            healthSource.onHealthSignal(ReconcileHealthSignal(false, "timeout", 21_000L, serverId = "srv-1"))
            healthSource.onHealthSignal(ReconcileHealthSignal(true, null, 41_000L, serverId = "srv-1"))
            emitter.events.shouldBeEmpty()

            // Interleaved healthy signals from srv-2 must NOT reset srv-1's failure counter or outage state
            healthSource.onHealthSignal(ReconcileHealthSignal(false, "conn refused", 100_000L, serverId = "srv-1"))
            healthSource.onHealthSignal(ReconcileHealthSignal(true, null, 110_000L, serverId = "srv-2"))
            healthSource.onHealthSignal(ReconcileHealthSignal(false, "conn refused", 120_000L, serverId = "srv-1"))
            healthSource.onHealthSignal(ReconcileHealthSignal(true, null, 130_000L, serverId = "srv-2"))
            emitter.events.shouldBeEmpty()

            // 3rd failure on srv-1 -> emits server.unreachable for srv-1; 4th failure does not repeat
            healthSource.onHealthSignal(ReconcileHealthSignal(false, "conn refused", 140_000L, serverId = "srv-1"))
            healthSource.onHealthSignal(ReconcileHealthSignal(false, "conn refused", 160_000L, serverId = "srv-1"))
            emitter.events shouldHaveSize 1
            val srv1Down = emitter.events[0] as WebhookEvent.ServerUnreachable
            srv1Down.serverId shouldBe "srv-1"
            srv1Down.consecutiveFailures shouldBe 3
            srv1Down.reason shouldBe "conn refused"

            // Healthy signal from srv-2 while srv-1 is down emits nothing
            healthSource.onHealthSignal(ReconcileHealthSignal(true, null, 170_000L, serverId = "srv-2"))
            emitter.events shouldHaveSize 1

            // Meanwhile srv-2 goes down independently
            healthSource.onHealthSignal(ReconcileHealthSignal(false, "502 bad gateway", 180_000L, serverId = "srv-2"))
            healthSource.onHealthSignal(ReconcileHealthSignal(false, "502 bad gateway", 190_000L, serverId = "srv-2"))
            healthSource.onHealthSignal(ReconcileHealthSignal(false, "502 bad gateway", 200_000L, serverId = "srv-2"))
            emitter.events shouldHaveSize 2
            val srv2Down = emitter.events[1] as WebhookEvent.ServerUnreachable
            srv2Down.serverId shouldBe "srv-2"

            // srv-1 recovers at t=220s -> outageDurationSec = (220_000 - 100_000) / 1000 = 120s
            healthSource.onHealthSignal(ReconcileHealthSignal(true, null, 220_000L, serverId = "srv-1"))
            emitter.events shouldHaveSize 3
            val srv1Up = emitter.events[2] as WebhookEvent.ServerRecovered
            srv1Up.serverId shouldBe "srv-1"
            srv1Up.outageDurationSec shouldBe 120L

            // srv-2 recovers at t=240s -> outageDurationSec = (240_000 - 180_000) / 1000 = 60s
            healthSource.onHealthSignal(ReconcileHealthSignal(true, null, 240_000L, serverId = "srv-2"))
            emitter.events shouldHaveSize 4
            val srv2Up = emitter.events[3] as WebhookEvent.ServerRecovered
            srv2Up.serverId shouldBe "srv-2"
            srv2Up.outageDurationSec shouldBe 60L

            // Subsequent healthy signals emit nothing
            healthSource.onHealthSignal(ReconcileHealthSignal(true, null, 260_000L, serverId = "srv-1"))
            healthSource.onHealthSignal(ReconcileHealthSignal(true, null, 260_000L, serverId = "srv-2"))
            emitter.events shouldHaveSize 4
        }

        test("SessionWebhookSource emits playback lifecycle, stream.decision_changed, bandwidth.threshold, and user.new_device") {
            val target =
                testWebhookTarget(
                    events =
                        listOf(
                            WebhookEventType.PLAYBACK_STARTED,
                            WebhookEventType.PLAYBACK_PAUSED,
                            WebhookEventType.PLAYBACK_RESUMED,
                            WebhookEventType.PLAYBACK_STOPPED,
                            WebhookEventType.STREAM_DECISION_CHANGED,
                            WebhookEventType.BANDWIDTH_THRESHOLD,
                            WebhookEventType.USER_NEW_DEVICE,
                        ),
                    cooldownSeconds = 0,
                    bandwidthThresholdMbps = 20,
                    bandwidthWanOnly = true,
                )
            val seenDevices = mutableSetOf("u-1" to "known-device")
            val harness =
                SynchronousSessionRailHarness(
                    targets = listOf(target),
                    deviceSeenChecker = { uid, machineId -> (uid to machineId) in seenDevices },
                )

            val base = testActiveSession(streamDecision = "direct_play", videoDecision = "direct_play", videoResolution = "1080p")
            val s1 =
                base.copy(
                    viewOffsetMs = 15_000L,
                    player = base.player.copy(location = "wan", playerMachineId = "brand-new-tv", playerProduct = "Plex for Android TV"),
                    streamTech = base.streamTech.copy(bandwidthKbps = 25_000),
                )

            // Start on unseen WAN 25 Mbps device -> playback.started + bandwidth.threshold + user.new_device
            val startMatches = harness.handle(SessionEvent.SessionStarted("srv-1", s1.key, 10_000L, s1), listOf(s1))
            startMatches.map { it.payload.event }.toSet() shouldBe
                setOf("playback.started", "bandwidth.threshold", "user.new_device")
            val newDevice = startMatches.first { it.payload.event == "user.new_device" }.payload
            newDevice.details["playerMachineId"]?.jsonPrimitive?.content shouldBe "brand-new-tv"
            newDevice.details["playerProduct"]?.jsonPrimitive?.content shouldBe "Plex for Android TV"
            newDevice.details["location"]?.jsonPrimitive?.content shouldBe "wan"

            // Second start on same brand-new device before history written -> deduplicated in memory!
            val s1Second = s1.copy(sessionKey = "11", media = s1.media.copy(ratingKey = "rk-2"))
            val secondStart = harness.handle(SessionEvent.SessionStarted("srv-1", s1Second.key, 12_000L, s1Second), listOf(s1, s1Second))
            secondStart.map { it.payload.event } shouldBe listOf("playback.started")

            // Pause + decision change -> playback.paused + stream.decision_changed
            val pausedTranscode =
                s1.copy(
                    state = "paused",
                    pausedDurationSec = 10,
                    streamTech = s1.streamTech.copy(streamDecision = "transcode", videoDecision = "transcode"),
                )
            val pauseMatches =
                harness.handle(
                    SessionEvent.SessionUpdated("srv-1", pausedTranscode.key, 20_000L, pausedTranscode, "playing", "direct_play", true),
                    listOf(pausedTranscode),
                )
            pauseMatches.map { it.payload.event }.toSet() shouldBe setOf("playback.paused", "stream.decision_changed")
            pauseMatches.first { it.payload.event == "stream.decision_changed" }
                .payload.details["previousStreamDecision"]?.jsonPrimitive?.content shouldBe "direct_play"

            // Resume -> playback.resumed
            val resumed = pausedTranscode.copy(state = "playing")
            val resumeMatches =
                harness.handle(
                    SessionEvent.SessionUpdated("srv-1", resumed.key, 30_000L, resumed, "paused", "transcode", false),
                    listOf(resumed),
                )
            resumeMatches.map { it.payload.event } shouldBe listOf("playback.resumed")

            // Stop short/unwatched play (history == null) -> playback.stopped with watched=false & no historyId
            val stopMatches =
                harness.handle(
                    SessionEvent.SessionStopped("srv-1", resumed.key, 40_000L, resumed, null, false, StopReason.EXPLICIT_STOP, false),
                    emptyList(),
                )
            stopMatches.map { it.payload.event } shouldBe listOf("playback.stopped")
            val stoppedDetails = stopMatches[0].payload.details
            stoppedDetails shouldNotContainKey "historyId"
            stoppedDetails["watched"]?.jsonPrimitive?.boolean shouldBe false
            stoppedDetails["stopReason"]?.jsonPrimitive?.content shouldBe "EXPLICIT_STOP"
        }

        test(
            "audio-transcoded music tracks never fire transcode.started and include album " +
                "and audio codecs in session & decision_changed",
        ) {
            val target =
                testWebhookTarget(
                    events =
                        listOf(
                            WebhookEventType.TRANSCODE_STARTED,
                            WebhookEventType.STREAM_DECISION_CHANGED,
                            WebhookEventType.PLAYBACK_STARTED,
                        ),
                    cooldownSeconds = 0,
                )
            val harness = SynchronousSessionRailHarness(targets = listOf(target))

            val trackBase =
                testActiveSession(
                    sessionKey = "trk-1",
                    ratingKey = "rk-feather",
                    streamDecision = "transcode",
                    videoDecision = null,
                    audioDecision = null,
                    videoResolution = null,
                    hwTranscode = false,
                )
            val trackSession =
                trackBase.copy(
                    media =
                        MediaMetadataRecord(
                            ratingKey = "rk-feather",
                            mediaType = "track",
                            title = "Feather",
                            parentTitle = "Modal Soul",
                            grandparentTitle = "Nujabes",
                            durationMs = 180_000L,
                        ),
                    streamTech =
                        trackBase.streamTech.copy(
                            videoCodec = null,
                            transcodeVideoCodec = null,
                            audioCodec = "flac",
                            transcodeAudioCodec = "opus",
                        ),
                )

            val startMatches =
                harness.handle(
                    SessionEvent.SessionStarted("srv-1", trackSession.key, 10_000L, trackSession),
                    listOf(trackSession),
                )
            startMatches.map { it.payload.event } shouldBe listOf("playback.started")
            val sessionPayload = startMatches.single().payload.session.shouldNotBeNull()
            sessionPayload.parentTitle shouldBe "Modal Soul"
            sessionPayload.audioCodec shouldBe "flac"
            sessionPayload.transcodeAudioCodec shouldBe "opus"

            val updateMatches =
                harness.handle(
                    SessionEvent.SessionUpdated("srv-1", trackSession.key, 20_000L, trackSession, "playing", "direct_play", true),
                    listOf(trackSession),
                )
            updateMatches.map { it.payload.event } shouldBe listOf("stream.decision_changed")
            val details = updateMatches.single().payload.details
            details["audioCodec"]?.jsonPrimitive?.content shouldBe "flac"
            details["transcodeAudioCodec"]?.jsonPrimitive?.content shouldBe "opus"
        }

        test("RealtimeConnectionWebhookSource suppresses brief drops, emits degraded/restored per server, and stops cleanly") {
            runTest {
                var nowMs = 10_000L
                val emitter = RecordingWebhookEmitter()
                val source =
                    RealtimeConnectionWebhookSource(
                        emitter = emitter,
                        scope = backgroundScope,
                        degradedThreshold = 60.milliseconds,
                        clock = { nowMs },
                    )

                // Connect srv-1 and drop briefly (< 60ms) -> zero events
                source.onSignal(
                    RealtimeConnectionSignal(connected = true, stateLabel = "CONNECTED", timestampMs = 10_000L, serverId = "srv-1"),
                )
                source.onSignal(
                    RealtimeConnectionSignal(
                        connected = false,
                        stateLabel = "BACKOFF",
                        timestampMs = 11_000L,
                        serverId = "srv-1",
                        reconnectAttempt = 1,
                    ),
                )
                advanceTimeBy(15.milliseconds)
                runCurrent()
                source.onSignal(
                    RealtimeConnectionSignal(connected = true, stateLabel = "CONNECTED", timestampMs = 12_000L, serverId = "srv-1"),
                )
                advanceTimeBy(80.milliseconds)
                runCurrent()
                emitter.events.shouldBeEmpty()

                // Sustained disconnect on srv-1 -> emits server.realtime_degraded
                nowMs = 75_000L
                source.onSignal(
                    RealtimeConnectionSignal(
                        connected = false,
                        stateLabel = "BACKOFF",
                        timestampMs = 15_000L,
                        serverId = "srv-1",
                        reconnectAttempt = 3,
                    ),
                )
                advanceTimeBy(59.milliseconds)
                runCurrent()
                emitter.events.shouldBeEmpty()

                advanceTimeBy(1.milliseconds)
                runCurrent()
                emitter.events shouldHaveSize 1
                val degraded = emitter.events[0] as WebhookEvent.ServerRealtimeDegraded
                degraded.serverId shouldBe "srv-1"
                degraded.state shouldBe "BACKOFF"
                degraded.degradedAfterSec shouldBe 60L
                degraded.reconnectAttempts shouldBe 3

                // Reconnect -> emits server.realtime_restored with total degraded duration
                source.onSignal(
                    RealtimeConnectionSignal(connected = true, stateLabel = "CONNECTED", timestampMs = 135_000L, serverId = "srv-1"),
                )
                emitter.events shouldHaveSize 2
                val restored = emitter.events[1] as WebhookEvent.ServerRealtimeRestored
                restored.serverId shouldBe "srv-1"
                restored.degradedDurationSec shouldBe 120L

                source.stop()
            }
        }

        test("isVideoTranscoding covers audio-only vs null videoDecision and bandwidth drop clears elevated watermark") {
            val stoppedSession = testActiveSession(state = "stopped", streamDecision = "transcode")
            isVideoTranscoding(stoppedSession) shouldBe false

            val audioOnlyTranscode =
                testActiveSession(
                    streamDecision = "transcode",
                    videoDecision = null,
                ).let { it.copy(streamTech = it.streamTech.copy(audioDecision = "transcode")) }
            isVideoTranscoding(audioOnlyTranscode) shouldBe false

            val inferredVideoTranscode =
                testActiveSession(
                    streamDecision = "transcode",
                    videoDecision = null,
                ).let { it.copy(streamTech = it.streamTech.copy(audioDecision = "copy")) }
            isVideoTranscoding(inferredVideoTranscode) shouldBe true

            // Bandwidth drop below threshold clears elevated watermark so a subsequent spike fires again
            val bwTarget =
                testWebhookTarget(
                    events = listOf(WebhookEventType.BANDWIDTH_THRESHOLD),
                    bandwidthThresholdMbps = 10,
                    bandwidthWanOnly = false,
                    cooldownSeconds = 0,
                )
            val harness = SynchronousSessionRailHarness(listOf(bwTarget))
            val highBw = testActiveSession(sessionKey = "bw-1").let { it.copy(streamTech = it.streamTech.copy(bandwidthKbps = 15_000)) }
            val lowBw = testActiveSession(sessionKey = "bw-1").let { it.copy(streamTech = it.streamTech.copy(bandwidthKbps = 2_000)) }
            harness.handle(SessionEvent.SessionStarted("srv-1", highBw.key, 1_000L, highBw), listOf(highBw)) shouldHaveSize 1
            // Drop below threshold clears elevated server state
            harness
                .handle(SessionEvent.SessionUpdated("srv-1", lowBw.key, 2_000L, lowBw, "playing", "direct_play", false), listOf(lowBw))
                .shouldBeEmpty()
            // Spike again triggers anew
            harness
                .handle(
                    SessionEvent.SessionUpdated("srv-1", highBw.key, 3_000L, highBw, "playing", "direct_play", false),
                    listOf(highBw),
                ) shouldHaveSize 1
        }

        test("skips stream.concurrent_limit when supportsUserIdentity is false and emits 0.0 completionPercent for short live_tv stops") {
            val concurrentTarget =
                testWebhookTarget(
                    id = "wh-conc",
                    events = listOf(WebhookEventType.STREAM_CONCURRENT_LIMIT, WebhookEventType.PLAYBACK_STOPPED),
                    concurrentStreamThreshold = 2,
                    cooldownSeconds = 0,
                )
            val harness =
                SynchronousSessionRailHarness(
                    targets = listOf(concurrentTarget),
                    supportsUserIdentityProvider = { serverId -> serverId != "srv-disp" },
                )
            val disp1 =
                testActiveSession(serverId = "srv-disp", sessionKey = "d1", ratingKey = "ch-1")
                    .let { it.copy(media = it.media.copy(mediaType = "live_tv")) }
            val disp2 =
                testActiveSession(serverId = "srv-disp", sessionKey = "d2", ratingKey = "ch-2")
                    .let { it.copy(media = it.media.copy(mediaType = "live_tv")) }
            val disp3 =
                testActiveSession(serverId = "srv-disp", sessionKey = "d3", ratingKey = "ch-3")
                    .let { it.copy(media = it.media.copy(mediaType = "live_tv")) }

            harness.handle(
                SessionEvent.SessionStarted("srv-disp", disp3.key, 10_000L, disp3),
                listOf(disp1, disp2, disp3),
            ).shouldBeEmpty()
            harness.handle(
                SessionEvent.SessionUpdated("srv-disp", disp3.key, 20_000L, disp3, "playing", "direct_play", false),
                listOf(disp1, disp2, disp3),
            ).shouldBeEmpty()
            harness.emitter.eventsOf<WebhookEvent.StreamConcurrentLimit>().shouldBeEmpty()

            // Short/abandoned live_tv stop (historyRecord = null) with EPG viewOffsetMs and durationMs emits completionPercent = 0.0
            val liveTvWithEpgOffset =
                disp1.copy(
                    viewOffsetMs = 1_800_000L,
                    media = disp1.media.copy(durationMs = 3_600_000L),
                )
            harness.handle(
                SessionEvent.SessionStopped(
                    serverId = "srv-disp",
                    key = liveTvWithEpgOffset.key,
                    timestampMs = 30_000L,
                    session = liveTvWithEpgOffset,
                    historyRecord = null,
                    mergedIntoHistory = false,
                    reason = StopReason.EXPLICIT_STOP,
                ),
                listOf(disp2, disp3),
            )
            val stoppedLive = harness.emitter.eventsOf<WebhookEvent.PlaybackStopped>().last()
            stoppedLive.completionPercent shouldBe 0.0

            // Regular server with supportsUserIdentity = true still fires stream.concurrent_limit
            val p1 = testActiveSession(serverId = "srv-1", sessionKey = "p1", ratingKey = "m1")
            val p2 = testActiveSession(serverId = "srv-1", sessionKey = "p2", ratingKey = "m2")
            val p3 = testActiveSession(serverId = "srv-1", sessionKey = "p3", ratingKey = "m3")
            harness.handle(SessionEvent.SessionStarted("srv-1", p3.key, 40_000L, p3), listOf(p1, p2, p3)) shouldHaveSize 1
            harness.emitter.eventsOf<WebhookEvent.StreamConcurrentLimit>() shouldHaveSize 1

            // Hybrid server (supportsUserIdentity = true): anonymous client:* user still skips stream.concurrent_limit
            val hybridHarness =
                SynchronousSessionRailHarness(
                    targets = listOf(concurrentTarget),
                    supportsUserIdentityProvider = { true },
                    isAnonymousUserProvider = { uid -> uid == "u-anon" },
                )
            val a1 = testActiveSession(serverId = "srv-disp", userId = "u-anon", sessionKey = "a1", ratingKey = "ch-1")
            val a2 = testActiveSession(serverId = "srv-disp", userId = "u-anon", sessionKey = "a2", ratingKey = "ch-2")
            val a3 = testActiveSession(serverId = "srv-disp", userId = "u-anon", sessionKey = "a3", ratingKey = "ch-3")
            hybridHarness.handle(SessionEvent.SessionStarted("srv-disp", a3.key, 50_000L, a3), listOf(a1, a2, a3)).shouldBeEmpty()
            hybridHarness.emitter.eventsOf<WebhookEvent.StreamConcurrentLimit>().shouldBeEmpty()
        }

        test("SessionWebhookSource skips DB lookups and event floods when no targets subscribe or below threshold") {
            val emitter = RecordingWebhookEmitter()
            var targets = emptyList<WebhookTargetRecord>()
            var anonChecks = 0
            var deviceChecks = 0
            val source =
                SessionWebhookSource(
                    emitter = emitter,
                    deviceSeenChecker = { _, _ ->
                        deviceChecks += 1
                        false
                    },
                    isAnonymousUserProvider = {
                        anonChecks += 1
                        false
                    },
                    enabledTargetsProvider = { targets },
                )

            val s1 =
                testActiveSession(
                    sessionKey = "1",
                    ratingKey = "rk-1",
                    streamDecision = "transcode",
                    videoDecision = "transcode",
                ).let { it.copy(streamTech = it.streamTech.copy(bandwidthKbps = 15_000)) }
            // With zero targets: 0 events, 0 anonymous checks, 0 device checks, yet transcode state is tracked
            source.onSessionEvent(SessionEvent.SessionStarted("srv-1", s1.key, 10_000L, s1), listOf(s1))
            source.onSessionEvent(
                SessionEvent.SessionUpdated("srv-1", s1.key, 12_000L, s1, "playing", "transcode", false),
                listOf(s1),
            )
            emitter.events.shouldBeEmpty()
            anonChecks shouldBe 0
            deviceChecks shouldBe 0

            // Enable transcode + 50 Mbps bandwidth + concurrent targets mid-stream
            targets =
                listOf(
                    testWebhookTarget(
                        id = "wh-1",
                        events =
                            listOf(
                                WebhookEventType.TRANSCODE_STARTED,
                                WebhookEventType.BANDWIDTH_THRESHOLD,
                                WebhookEventType.STREAM_CONCURRENT_LIMIT,
                            ),
                        bandwidthThresholdMbps = 50,
                        concurrentStreamThreshold = 2,
                    ),
                )
            // Already transcoding at 15 Mbps (< 50 Mbps) with 1 stream: still 0 events & 0 anonChecks
            source.onSessionEvent(
                SessionEvent.SessionUpdated("srv-1", s1.key, 14_000L, s1, "playing", "transcode", false),
                listOf(s1),
            )
            emitter.events.shouldBeEmpty()
            anonChecks shouldBe 0

            // Crossing 50 Mbps on LAN does not emit when target is bandwidthWanOnly=true
            val heavyLan = s1.copy(streamTech = s1.streamTech.copy(bandwidthKbps = 60_000))
            source.onSessionEvent(
                SessionEvent.SessionUpdated("srv-1", heavyLan.key, 15_000L, heavyLan, "playing", "transcode", false),
                listOf(heavyLan),
            )
            emitter.eventsOf<WebhookEvent.BandwidthThreshold>().shouldBeEmpty()

            // Crossing 50 Mbps on WAN emits BandwidthThreshold
            val heavyWan = heavyLan.copy(player = heavyLan.player.copy(location = "wan"))
            source.onSessionEvent(
                SessionEvent.SessionUpdated("srv-1", heavyWan.key, 16_000L, heavyWan, "playing", "transcode", false),
                listOf(heavyWan),
            )
            emitter.eventsOf<WebhookEvent.BandwidthThreshold>() shouldHaveSize 1
            anonChecks shouldBe 0

            // Mixed targets (10 Mbps WAN-only + 100 Mbps total): 50 Mbps LAN / 0 WAN must NOT emit a second event
            targets =
                listOf(
                    testWebhookTarget(
                        id = "wh-wan-low",
                        events = listOf(WebhookEventType.BANDWIDTH_THRESHOLD),
                        bandwidthThresholdMbps = 10,
                        bandwidthWanOnly = true,
                    ),
                    testWebhookTarget(
                        id = "wh-total-high",
                        events = listOf(WebhookEventType.BANDWIDTH_THRESHOLD),
                        bandwidthThresholdMbps = 100,
                        bandwidthWanOnly = false,
                    ),
                )
            val mediumLan = s1.copy(streamTech = s1.streamTech.copy(bandwidthKbps = 50_000))
            source.onSessionEvent(
                SessionEvent.SessionUpdated("srv-1", mediumLan.key, 17_000L, mediumLan, "playing", "transcode", false),
                listOf(mediumLan),
            )
            emitter.eventsOf<WebhookEvent.BandwidthThreshold>() shouldHaveSize 1
        }
    })
