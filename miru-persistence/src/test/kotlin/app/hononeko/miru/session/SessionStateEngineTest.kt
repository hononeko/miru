@file:OptIn(ExperimentalCoroutinesApi::class)

package app.hononeko.miru.session

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.domain.EffectiveStreamDecision
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.domain.classifyStreamDecision
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.left
import arrow.core.raise.Raise
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.doubles.shouldBeWithinPercentageOf
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.session.event.SessionEvent
import app.hononeko.miru.session.event.StopReason

private const val DEFAULT_SERVER_ID = "srv-1"
private const val DEFAULT_DURATION_MS = 1_000_000L

private class EngineTestEnv(
    val handle: DatabaseHandle,
    var nowMs: Long = 10_000L,
    private val seq: AtomicInteger = AtomicInteger(0),
) : AutoCloseable {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    val sessions = ExposedActiveSessionRepository(handle)
    val history = ExposedPlaybackHistoryRepository(handle)

    suspend fun seedServer(
        id: String = DEFAULT_SERVER_ID,
        machineId: String = "mach-$id",
        baseUrl: String = "http://plex.local:32400",
    ): MediaServerRecord {
        val record =
            MediaServerRecord(
                id = id,
                name = "Test Plex",
                serverType = "plex",
                machineId = machineId,
                baseUrl = baseUrl,
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
            )
        return servers.upsert(record).shouldBeRight()
    }

    fun createEngine(
        serverId: String = DEFAULT_SERVER_ID,
        config: SessionConfig = SessionConfig(),
        missedPollsThreshold: Int = SessionStateEngine.DEFAULT_MISSED_POLLS_THRESHOLD,
        featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.ALL_ENABLED,
        serverType: String? = "plex",
    ): SessionStateEngine =
        SessionStateEngine(
            serverIdProvider = { serverId.right() },
            userRepository = users,
            activeSessionRepository = sessions,
            playbackHistoryRepository = history,
            config = config,
            missedPollsThreshold = missedPollsThreshold,
            clock = { nowMs },
            idGenerator = { "id-${seq.incrementAndGet()}" },
            featurePolicy = featurePolicy,
            localOwnerPolicy = app.hononeko.miru.adapter.MediaServerProviderCatalog.localOwnerPolicyFor(serverType),
        )

    override fun close() {
        handle.close()
    }
}

private fun newEnv(): EngineTestEnv {
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight()
    return EngineTestEnv(handle)
}

@Suppress("LongParameterList")
private fun sampleSnapshot(
    sessionId: String? = "plex-sess-1",
    sessionKey: String? = "10",
    ratingKey: String = "movie-1",
    mediaType: MediaType = MediaType.MOVIE,
    title: String = "Spirited Away",
    grandparentTitle: String? = null,
    durationMs: Long? = DEFAULT_DURATION_MS,
    state: PlaybackState = PlaybackState.PLAYING,
    viewOffsetMs: Long = 0L,
    userExternalId: String = "ext-user-1",
    username: String = "alice",
    playerMachineId: String = "player-1",
    decision: StreamDecision = StreamDecision.DIRECT_PLAY,
    isHwTranscode: Boolean = false,
): ActiveStreamSnapshot =
    ActiveStreamSnapshot(
        sessionId = sessionId,
        sessionKey = sessionKey,
        state = state,
        viewOffsetMs = viewOffsetMs,
        media =
            StreamMedia(
                ratingKey = ratingKey,
                mediaType = mediaType,
                title = title,
                grandparentTitle = grandparentTitle,
                durationMs = durationMs,
                librarySectionId = "sec-1",
            ),
        user =
            StreamUser(
                externalId = userExternalId,
                username = username,
                thumbUrl = "https://plex.tv/u/1",
            ),
        player =
            StreamPlayer(
                machineIdentifier = playerMachineId,
                product = "Plex Web",
                platform = "Chrome",
                device = "Linux",
                title = "Chrome Web",
                address = "10.0.0.5",
                location = StreamLocation.LAN,
                isLocal = true,
            ),
        technical =
            StreamTechnicalInfo(
                decision = decision,
                videoDecision = decision,
                audioDecision = StreamDecision.DIRECT_PLAY,
                isHwTranscode = isHwTranscode,
                videoCodec = "h264",
                audioCodec = "aac",
                videoResolution = "1080p",
                bitrateKbps = 12_000,
            ),
    )

class SessionStateEngineTest :
    FunSpec({
        test("rejects invalid missedPollsThreshold") {
            newEnv().use { env ->
                shouldThrow<IllegalArgumentException> {
                    env.createEngine(missedPollsThreshold = 0)
                }
            }
        }

        test("a deactivated user who starts streaming is reactivated under the same id") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    env.users
                        .upsert(
                            UserRecord(
                                id = "alice-id",
                                serverId = DEFAULT_SERVER_ID,
                                externalUserId = "ext-user-1",
                                username = "alice",
                                createdAtMs = 1_000L,
                                updatedAtMs = 2_000L,
                                deactivatedAtMs = 2_000L,
                            ),
                        ).shouldBeRight()
                    val engine = env.createEngine()

                    env.nowMs = 10_000L
                    engine.reconcile(listOf(sampleSnapshot()), ReconcileTrigger.NOTIFICATION).shouldBeRight()

                    val alice = env.users.findByExternalId(DEFAULT_SERVER_ID, "ext-user-1").shouldBeRight()!!
                    alice.id shouldBe "alice-id"
                    alice.deactivatedAtMs shouldBe null
                    alice.lastSeenAtMs shouldBe 10_000L
                    env.users.findByServer(DEFAULT_SERVER_ID).shouldBeRight() shouldHaveSize 1
                    env.sessions.findByServer(DEFAULT_SERVER_ID).shouldBeRight().single().userId shouldBe "alice-id"
                }
            }
        }

        test("normal play, update, and explicit stop creates history and emits SessionStarted/Updated/Stopped") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine(config = SessionConfig(minPlayDurationSeconds = 60, watchedThresholdPercent = 85))
                    val collected = mutableListOf<SessionEvent>()
                    val collector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            engine.sessionEvents.collect { collected += it }
                        }

                    // Unknown STOPPED snapshot is ignored
                    engine
                        .reconcile(listOf(sampleSnapshot(state = PlaybackState.STOPPED)), ReconcileTrigger.NOTIFICATION)
                        .shouldBeRight()
                        .shouldBeEmpty()

                    // Start at t=10s
                    env.nowMs = 10_000L
                    val startedEvents =
                        engine
                            .reconcile(listOf(sampleSnapshot(viewOffsetMs = 10_000L)), ReconcileTrigger.NOTIFICATION)
                            .shouldBeRight()
                    startedEvents shouldHaveSize 1
                    startedEvents.first().shouldBeInstanceOf<SessionEvent.SessionStarted>()
                    engine.currentSessions() shouldHaveSize 1

                    // Update at t=110s with null durationMs -> preserves original durationMs
                    env.nowMs = 110_000L
                    val updatedEvents =
                        engine
                            .reconcile(
                                listOf(sampleSnapshot(viewOffsetMs = 500_000L, durationMs = null)),
                                ReconcileTrigger.PERIODIC,
                            ).shouldBeRight()
                    val updated = updatedEvents.single().shouldBeInstanceOf<SessionEvent.SessionUpdated>()
                    updated.streamDecisionChanged shouldBe false
                    updated.session.media.durationMs shouldBe DEFAULT_DURATION_MS

                    // Stop at t=310s with viewOffsetMs = 0 -> preserves previous viewOffsetMs (500_000 -> 50%, not watched)
                    env.nowMs = 310_000L
                    val stoppedUnwatched =
                        engine
                            .reconcile(
                                listOf(sampleSnapshot(state = PlaybackState.STOPPED, viewOffsetMs = 0L)),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                    val stoppedEvent1 = stoppedUnwatched.single().shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    stoppedEvent1.reason shouldBe StopReason.EXPLICIT_STOP
                    stoppedEvent1.mergedIntoHistory shouldBe false
                    val hist1 = stoppedEvent1.historyRecord.shouldNotBeNull()
                    hist1.watchedDurationSec shouldBe 300
                    hist1.viewOffsetMs shouldBe 500_000L
                    hist1.completionPercent.shouldBeWithinPercentageOf(50.0, 0.01)
                    hist1.isWatched shouldBe false
                    engine.currentSessions().shouldBeEmpty()
                    env.sessions.findByServer(DEFAULT_SERVER_ID).shouldBeRight().shouldBeEmpty()

                    // Second session reaching >= 85% marks isWatched = true
                    env.nowMs = 1_000_000L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "11", ratingKey = "movie-2", viewOffsetMs = 100_000L)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 1_200_000L
                    val stoppedWatched =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "11",
                                        ratingKey = "movie-2",
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 850_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                    val hist2 = stoppedWatched.single().shouldBeInstanceOf<SessionEvent.SessionStopped>().historyRecord.shouldNotBeNull()
                    hist2.completionPercent.shouldBeWithinPercentageOf(85.0, 0.01)
                    hist2.isWatched shouldBe true

                    collected shouldHaveSize 5
                    collector.cancel()
                }
            }
        }

        test("accumulates pause duration across sub-second polls, pause->resume->stop, and pause->stop") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine(config = SessionConfig(minPlayDurationSeconds = 1, resumeMergeWindowSeconds = 0))

                    // Pause -> Resume -> Stop
                    env.nowMs = 0L
                    engine.reconcile(listOf(sampleSnapshot(state = PlaybackState.PLAYING)), ReconcileTrigger.PERIODIC).shouldBeRight()
                    env.nowMs = 2_000L
                    engine.reconcile(listOf(sampleSnapshot(state = PlaybackState.PAUSED)), ReconcileTrigger.NOTIFICATION).shouldBeRight()
                    // Sub-second pause intervals: 600ms + 700ms + 1_200ms = 2_500ms paused
                    env.nowMs = 2_600L
                    engine.reconcile(listOf(sampleSnapshot(state = PlaybackState.PAUSED)), ReconcileTrigger.PERIODIC).shouldBeRight()
                    env.nowMs = 3_300L
                    engine.reconcile(listOf(sampleSnapshot(state = PlaybackState.PAUSED)), ReconcileTrigger.PERIODIC).shouldBeRight()
                    env.nowMs = 4_500L
                    val resumed =
                        engine
                            .reconcile(listOf(sampleSnapshot(state = PlaybackState.PLAYING)), ReconcileTrigger.NOTIFICATION)
                            .shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionUpdated>()
                    resumed.session.pausedDurationSec shouldBe 2

                    env.nowMs = 10_000L
                    val stopped1 =
                        engine
                            .reconcile(
                                listOf(sampleSnapshot(state = PlaybackState.STOPPED, viewOffsetMs = 75_000L)),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    val hist1 = stopped1.historyRecord.shouldNotBeNull()
                    hist1.pausedDurationSec shouldBe 2
                    hist1.watchedDurationSec shouldBe 8

                    // Pause -> Stop directly while still paused
                    env.nowMs = 20_000L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "20", ratingKey = "movie-2", state = PlaybackState.PLAYING)),
                            ReconcileTrigger.PERIODIC,
                        ).shouldBeRight()
                    env.nowMs = 25_000L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "20", ratingKey = "movie-2", state = PlaybackState.PAUSED)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 29_000L
                    val stopped2 =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "20",
                                        ratingKey = "movie-2",
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 50_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    val hist2 = stopped2.historyRecord.shouldNotBeNull()
                    hist2.pausedDurationSec shouldBe 4
                    hist2.watchedDurationSec shouldBe 5
                }
            }
        }

        test("resets pausedAtMs on resume while preserving cumulative pausedDurationSec across multiple pauses") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine =
                        env.createEngine(
                            config = SessionConfig(minPlayDurationSeconds = 1, resumeMergeWindowSeconds = 0),
                        )

                    // Start playing at t=0
                    env.nowMs = 0L
                    val started =
                        engine
                            .reconcile(listOf(sampleSnapshot(state = PlaybackState.PLAYING)), ReconcileTrigger.PERIODIC)
                            .shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStarted>()
                    started.session.pausedAtMs shouldBe null
                    started.session.pausedDurationSec shouldBe 0

                    // First pause at t=10s for 120s (until t=130s)
                    env.nowMs = 10_000L
                    val firstPause =
                        engine
                            .reconcile(listOf(sampleSnapshot(state = PlaybackState.PAUSED)), ReconcileTrigger.NOTIFICATION)
                            .shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionUpdated>()
                    firstPause.session.pausedAtMs shouldBe 10_000L
                    firstPause.session.pausedDurationSec shouldBe 0

                    env.nowMs = 130_000L
                    val firstPauseTick =
                        engine
                            .reconcile(listOf(sampleSnapshot(state = PlaybackState.PAUSED)), ReconcileTrigger.PERIODIC)
                            .shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionUpdated>()
                    firstPauseTick.session.pausedAtMs shouldBe 10_000L
                    firstPauseTick.session.pausedDurationSec shouldBe 120

                    // Resume at t=140s (130s cumulative paused, current pause cleared)
                    env.nowMs = 140_000L
                    val resumed =
                        engine
                            .reconcile(listOf(sampleSnapshot(state = PlaybackState.PLAYING)), ReconcileTrigger.NOTIFICATION)
                            .shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionUpdated>()
                    resumed.session.pausedAtMs shouldBe null
                    resumed.session.pausedDurationSec shouldBe 130

                    // Pause a second time at t=200s -> pausedAtMs restarts at 200_000L while cumulative stays 130s
                    env.nowMs = 200_000L
                    val secondPause =
                        engine
                            .reconcile(listOf(sampleSnapshot(state = PlaybackState.PAUSED)), ReconcileTrigger.NOTIFICATION)
                            .shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionUpdated>()
                    secondPause.session.pausedAtMs shouldBe 200_000L
                    secondPause.session.pausedDurationSec shouldBe 130

                    // Fast-path paused tick at t=230s keeps second pause start timestamp
                    env.nowMs = 230_000L
                    val fastHandled =
                        engine.tryApplyPlayingEvent(
                            app.hononeko.miru.adapter.MediaServerEvent.PlayingEvent(
                                sessionKey = "10",
                                ratingKey = "movie-1",
                                state = PlaybackState.PAUSED,
                                viewOffsetMs = 60_000L,
                            ),
                        )
                    fastHandled shouldBe true
                    val afterFastTick = engine.currentSessions().single()
                    afterFastTick.pausedAtMs shouldBe 200_000L
                    afterFastTick.pausedDurationSec shouldBe 160

                    // Full reconcile at t=260s -> 60s into second pause, 190s cumulative
                    env.nowMs = 260_000L
                    val secondPauseTick =
                        engine
                            .reconcile(listOf(sampleSnapshot(state = PlaybackState.PAUSED)), ReconcileTrigger.PERIODIC)
                            .shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionUpdated>()
                    secondPauseTick.session.pausedAtMs shouldBe 200_000L
                    secondPauseTick.session.pausedDurationSec shouldBe 190

                    // Stopping records full cumulative pause duration in playback_history
                    env.nowMs = 260_000L
                    val stopped =
                        engine
                            .reconcile(
                                listOf(sampleSnapshot(state = PlaybackState.STOPPED, viewOffsetMs = 70_000L)),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    stopped.session.pausedAtMs shouldBe null
                    val history = stopped.historyRecord.shouldNotBeNull()
                    history.pausedDurationSec shouldBe 190
                    history.watchedDurationSec shouldBe 70
                }
            }
        }

        test("initializes pausedAtMs when a new session starts already paused") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine()

                    env.nowMs = 50_000L
                    val startedPaused =
                        engine
                            .reconcile(listOf(sampleSnapshot(state = PlaybackState.PAUSED)), ReconcileTrigger.PERIODIC)
                            .shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStarted>()
                    startedPaused.session.pausedAtMs shouldBe 50_000L
                    startedPaused.session.pausedDurationSec shouldBe 0
                }
            }
        }

        test("detects stream decision transition from DIRECT_PLAY to TRANSCODE") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine()

                    env.nowMs = 1_000L
                    engine
                        .reconcile(listOf(sampleSnapshot(decision = StreamDecision.DIRECT_PLAY)), ReconcileTrigger.NOTIFICATION)
                        .shouldBeRight()

                    env.nowMs = 5_000L
                    val updated =
                        engine
                            .reconcile(
                                listOf(sampleSnapshot(decision = StreamDecision.TRANSCODE, isHwTranscode = true)),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionUpdated>()

                    updated.previousStreamDecision shouldBe "direct_play"
                    updated.session.streamTech.streamDecision shouldBe "transcode"
                    updated.session.streamTech.hwTranscode shouldBe true
                    updated.streamDecisionChanged shouldBe true
                }
            }
        }

        test("auto-play next episode reusing sessionKey finalizes previous episode immediately without losing new episode") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine(config = SessionConfig(minPlayDurationSeconds = 10))

                    env.nowMs = 0L
                    engine
                        .reconcile(
                            listOf(
                                sampleSnapshot(
                                    sessionKey = "sess-tv",
                                    ratingKey = "ep-1",
                                    mediaType = MediaType.EPISODE,
                                    title = "Ep 1",
                                ),
                            ),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()

                    // Ep 1 plays for 200s, then auto-plays Ep 2 on same sessionKey
                    env.nowMs = 200_000L
                    val events =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "sess-tv",
                                        ratingKey = "ep-2",
                                        mediaType = MediaType.EPISODE,
                                        title = "Ep 2",
                                        viewOffsetMs = 1_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()

                    events shouldHaveSize 2
                    val ep2Started = events.filterIsInstance<SessionEvent.SessionStarted>().single()
                    val ep1Stopped = events.filterIsInstance<SessionEvent.SessionStopped>().single()
                    ep2Started.key.ratingKey shouldBe "ep-2"
                    ep1Stopped.key.ratingKey shouldBe "ep-1"
                    ep1Stopped.reason shouldBe StopReason.VANISHED
                    ep1Stopped.historyRecord.shouldNotBeNull().watchedDurationSec shouldBe 200

                    // Now stop Ep 2
                    env.nowMs = 350_000L
                    engine
                        .reconcile(
                            listOf(
                                sampleSnapshot(
                                    sessionKey = "sess-tv",
                                    ratingKey = "ep-2",
                                    mediaType = MediaType.EPISODE,
                                    title = "Ep 2",
                                    state = PlaybackState.STOPPED,
                                    viewOffsetMs = 900_000L,
                                ),
                            ),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()

                    val page = env.history.query(HistoryFilter(serverId = DEFAULT_SERVER_ID)).shouldBeRight()
                    page.totalCount shouldBe 2L
                    page.items.map { it.media.ratingKey } shouldBe listOf("ep-2", "ep-1")
                }
            }
        }

        test("vanished session tolerates one missed poll, resets on reappearance, and finalizes after 2 consecutive missed polls") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine(config = SessionConfig(minPlayDurationSeconds = 10), missedPollsThreshold = 2)

                    env.nowMs = 0L
                    engine.reconcile(listOf(sampleSnapshot(viewOffsetMs = 50_000L)), ReconcileTrigger.PERIODIC).shouldBeRight()
                    env.nowMs = 60_000L
                    engine.reconcile(listOf(sampleSnapshot(viewOffsetMs = 110_000L)), ReconcileTrigger.PERIODIC).shouldBeRight()

                    // 1st missed poll -> still active with missedPolls = 1
                    env.nowMs = 80_000L
                    engine.reconcile(emptyList(), ReconcileTrigger.PERIODIC).shouldBeRight().shouldBeEmpty()
                    engine.currentSessions().single().missedPolls shouldBe 1
                    env.sessions
                        .findByKey(ActiveSessionKey(DEFAULT_SERVER_ID, "10", "movie-1"))
                        .shouldBeRight()
                        .shouldNotBeNull()
                        .missedPolls shouldBe 1

                    // Reappears -> missedPolls resets to 0
                    env.nowMs = 90_000L
                    engine.reconcile(listOf(sampleSnapshot(viewOffsetMs = 140_000L)), ReconcileTrigger.PERIODIC).shouldBeRight()
                    engine.currentSessions().single().missedPolls shouldBe 0

                    // 1st missed poll again
                    env.nowMs = 110_000L
                    engine.reconcile(emptyList(), ReconcileTrigger.PERIODIC).shouldBeRight().shouldBeEmpty()
                    engine.currentSessions().single().missedPolls shouldBe 1

                    // 2nd consecutive missed poll -> finalized using lastSeenAtMs (90_000L)
                    env.nowMs = 130_000L
                    val events = engine.reconcile(emptyList(), ReconcileTrigger.PERIODIC).shouldBeRight()
                    val stopped = events.single().shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    stopped.reason shouldBe StopReason.VANISHED
                    val hist = stopped.historyRecord.shouldNotBeNull()
                    hist.stoppedAtMs shouldBe 90_000L
                    hist.watchedDurationSec shouldBe 90
                    engine.currentSessions().shouldBeEmpty()
                }
            }
        }

        test("a session reported as stopped is finalized as soon as the server no longer lists it") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine(config = SessionConfig(minPlayDurationSeconds = 10))
                    val stop = setOf(StoppedPlayback("10", "movie-1"))

                    env.nowMs = 0L
                    engine.reconcile(listOf(sampleSnapshot()), ReconcileTrigger.PERIODIC).shouldBeRight()

                    // Still listed: the report alone does not end it
                    env.nowMs = 60_000L
                    engine
                        .reconcile(listOf(sampleSnapshot(viewOffsetMs = 60_000L)), ReconcileTrigger.NOTIFICATION, stop)
                        .shouldBeRight()
                        .single()
                        .shouldBeInstanceOf<SessionEvent.SessionUpdated>()

                    env.nowMs = 62_000L
                    val stopped =
                        engine
                            .reconcile(emptyList(), ReconcileTrigger.NOTIFICATION, stop)
                            .shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    stopped.reason shouldBe StopReason.EXPLICIT_STOP
                    stopped.historyRecord.shouldNotBeNull().stoppedAtMs shouldBe 60_000L
                    engine.currentSessions().shouldBeEmpty()
                    env.sessions.findByServer(DEFAULT_SERVER_ID).shouldBeRight().shouldBeEmpty()
                }
            }
        }

        test("a stop reported for another session or item does not finalize a missing session") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine()
                    engine.reconcile(listOf(sampleSnapshot()), ReconcileTrigger.PERIODIC).shouldBeRight()

                    engine
                        .reconcile(
                            emptyList(),
                            ReconcileTrigger.NOTIFICATION,
                            setOf(StoppedPlayback("11", "movie-1"), StoppedPlayback("10", "movie-2")),
                        ).shouldBeRight()
                        .shouldBeEmpty()
                    engine.currentSessions().single().missedPolls shouldBe 1
                }
            }
        }

        test("a session without a session ID is tracked but keeps no substitute for it") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine()

                    engine
                        .reconcile(
                            listOf(
                                sampleSnapshot(sessionId = null),
                                sampleSnapshot(sessionId = null, sessionKey = null, ratingKey = "movie-2"),
                            ),
                            ReconcileTrigger.PERIODIC,
                        ).shouldBeRight()

                    val sessions = engine.currentSessions()
                    sessions.map { it.sessionKey } shouldBe listOf("10", "movie-2:player-1")
                    sessions.map { it.sessionId } shouldBe listOf(null, null)
                }
            }
        }

        test("short-play filter removes active session, writes no history row, and emits SessionStopped(historyRecord=null)") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine(config = SessionConfig(minPlayDurationSeconds = 120))

                    env.nowMs = 0L
                    engine.reconcile(listOf(sampleSnapshot()), ReconcileTrigger.NOTIFICATION).shouldBeRight()
                    env.nowMs = 30_000L
                    val events =
                        engine
                            .reconcile(
                                listOf(sampleSnapshot(state = PlaybackState.STOPPED, viewOffsetMs = 30_000L)),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()

                    val stopped = events.single().shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    stopped.historyRecord.shouldBeNull()
                    stopped.mergedIntoHistory shouldBe false
                    stopped.reason shouldBe StopReason.EXPLICIT_STOP
                    env.sessions.findByServer(DEFAULT_SERVER_ID).shouldBeRight().shouldBeEmpty()
                    env.history.query(HistoryFilter(serverId = DEFAULT_SERVER_ID)).shouldBeRight().totalCount shouldBe 0L
                }
            }
        }

        test("resume-window merging merges short trailing resume on same player, but skips outside window or on different player") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine =
                        env.createEngine(
                            config =
                                SessionConfig(
                                    minPlayDurationSeconds = 120,
                                    resumeMergeWindowSeconds = 120,
                                    watchedThresholdPercent = 85,
                                ),
                        )

                    // Initial play: 0 -> 200s (offset 500_000)
                    env.nowMs = 0L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(playerMachineId = "appletv-1", viewOffsetMs = 10_000L)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 200_000L
                    val stop1 =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        playerMachineId = "appletv-1",
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 500_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    val firstId = stop1.historyRecord.shouldNotBeNull().id

                    // Resume on SAME player 60s later (within 120s window) and play for only 30s (short trailing resume)
                    env.nowMs = 260_000L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "11", playerMachineId = "appletv-1", viewOffsetMs = 500_000L)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 290_000L
                    val stop2 =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "11",
                                        playerMachineId = "appletv-1",
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 900_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    stop2.mergedIntoHistory shouldBe true
                    val merged = stop2.historyRecord.shouldNotBeNull()
                    merged.id shouldBe firstId
                    merged.startedAtMs shouldBe 0L
                    merged.stoppedAtMs shouldBe 290_000L
                    merged.watchedDurationSec shouldBe 230
                    merged.viewOffsetMs shouldBe 900_000L
                    merged.isWatched shouldBe true

                    // Resume on DIFFERENT player within 120s window -> does NOT merge
                    env.nowMs = 310_000L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "12", playerMachineId = "iphone-2", viewOffsetMs = 100_000L)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 450_000L
                    val stopDifferentPlayer =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "12",
                                        playerMachineId = "iphone-2",
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 250_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    stopDifferentPlayer.mergedIntoHistory shouldBe false
                    stopDifferentPlayer.historyRecord.shouldNotBeNull().id shouldBe "id-3"

                    // Resume on SAME player ("appletv-1") OUTSIDE 120s window (stopped at 290s, resumed at 500s) -> does NOT merge
                    env.nowMs = 500_000L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "13", playerMachineId = "appletv-1", viewOffsetMs = 10_000L)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 650_000L
                    val stopOutsideWindow =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "13",
                                        playerMachineId = "appletv-1",
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 200_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    stopOutsideWindow.mergedIntoHistory shouldBe false

                    env.history.query(HistoryFilter(serverId = DEFAULT_SERVER_ID)).shouldBeRight().totalCount shouldBe 3L
                }
            }
        }

        test("position- and completion-aware continuation merge unifies paused movie sittings and rejects rewatches") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val movieDurationMs = 8_195_000L
                    val engine =
                        env.createEngine(
                            config =
                                SessionConfig(
                                    minPlayDurationSeconds = 120,
                                    resumeMergeWindowSeconds = 120,
                                    continuationMergeWindowSeconds = 1_800,
                                    watchedThresholdPercent = 85,
                                ),
                        )

                    // 1) Watch 41m (to 81.0%, unwatched), then pause/disconnect for 5m 37s, then finish 23m (to 98.2%)
                    env.nowMs = 0L
                    engine
                        .reconcile(
                            listOf(
                                sampleSnapshot(
                                    sessionKey = "s-part1",
                                    ratingKey = "movie-185",
                                    durationMs = movieDurationMs,
                                    viewOffsetMs = 4_171_000L,
                                ),
                            ),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 2_474_000L
                    val stop1 =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "s-part1",
                                        ratingKey = "movie-185",
                                        durationMs = movieDurationMs,
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 6_636_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    val firstId = stop1.historyRecord.shouldNotBeNull().id
                    stop1.historyRecord.shouldNotBeNull().isWatched shouldBe false

                    // Resume 337s later (outside 120s short window, inside 1800s continuation window);
                    // simulate player briefly reporting 0ms while seeking to resume offset 2s later
                    env.nowMs = 2_811_000L
                    engine
                        .reconcile(
                            listOf(
                                sampleSnapshot(
                                    sessionKey = "s-part2",
                                    ratingKey = "movie-185",
                                    durationMs = movieDurationMs,
                                    state = PlaybackState.BUFFERING,
                                    viewOffsetMs = 0L,
                                ),
                            ),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 2_813_000L
                    engine
                        .reconcile(
                            listOf(
                                sampleSnapshot(
                                    sessionKey = "s-part2",
                                    ratingKey = "movie-185",
                                    durationMs = movieDurationMs,
                                    state = PlaybackState.PLAYING,
                                    viewOffsetMs = 6_636_000L,
                                ),
                            ),
                            ReconcileTrigger.PERIODIC,
                        ).shouldBeRight()
                    env.nowMs = 4_222_000L
                    val stop2 =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "s-part2",
                                        ratingKey = "movie-185",
                                        durationMs = movieDurationMs,
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 8_046_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    stop2.mergedIntoHistory shouldBe true
                    stop2.newlyWatched shouldBe true
                    val merged = stop2.historyRecord.shouldNotBeNull()
                    merged.id shouldBe firstId
                    merged.watchedDurationSec shouldBe 2_474 + 1_411
                    merged.pausedDurationSec shouldBe 337
                    merged.viewOffsetMs shouldBe 8_046_000L
                    merged.isWatched shouldBe true
                    env.history.query(HistoryFilter(serverId = DEFAULT_SERVER_ID)).shouldBeRight().totalCount shouldBe 1L
                }
            }
        }

        test("restarting a completed movie from 0:00 within the short merge window creates a new play") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val movieDurationMs = 8_195_000L
                    val engine =
                        env.createEngine(
                            config =
                                SessionConfig(
                                    minPlayDurationSeconds = 120,
                                    resumeMergeWindowSeconds = 120,
                                    continuationMergeWindowSeconds = 1_800,
                                    watchedThresholdPercent = 85,
                                ),
                        )

                    env.nowMs = 0L
                    engine
                        .reconcile(
                            listOf(
                                sampleSnapshot(
                                    sessionKey = "s-done",
                                    ratingKey = "movie-185",
                                    durationMs = movieDurationMs,
                                    viewOffsetMs = 0L,
                                ),
                            ),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 4_222_000L
                    engine
                        .reconcile(
                            listOf(
                                sampleSnapshot(
                                    sessionKey = "s-done",
                                    ratingKey = "movie-185",
                                    durationMs = movieDurationMs,
                                    state = PlaybackState.STOPPED,
                                    viewOffsetMs = 8_046_000L,
                                ),
                            ),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()

                    // Restart the finished movie from 0:00 30s later -> must NOT merge
                    env.nowMs = 4_252_000L
                    engine
                        .reconcile(
                            listOf(
                                sampleSnapshot(
                                    sessionKey = "s-rewatch",
                                    ratingKey = "movie-185",
                                    durationMs = movieDurationMs,
                                    viewOffsetMs = 0L,
                                ),
                            ),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 4_272_000L
                    engine
                        .reconcile(
                            listOf(
                                sampleSnapshot(
                                    sessionKey = "s-rewatch",
                                    ratingKey = "movie-185",
                                    durationMs = movieDurationMs,
                                    viewOffsetMs = 20_000L,
                                ),
                            ),
                            ReconcileTrigger.PERIODIC,
                        ).shouldBeRight()
                    env.nowMs = 4_452_000L
                    val rewatchStop =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "s-rewatch",
                                        ratingKey = "movie-185",
                                        durationMs = movieDurationMs,
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 200_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    rewatchStop.mergedIntoHistory shouldBe false

                    env.history.query(HistoryFilter(serverId = DEFAULT_SERVER_ID)).shouldBeRight().totalCount shouldBe 2L
                }
            }
        }

        test("paused startup seek settles initialViewOffsetMs accurately even past 30s wall clock") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val movieDurationMs = 8_195_000L
                    val engine =
                        env.createEngine(
                            config =
                                SessionConfig(
                                    minPlayDurationSeconds = 120,
                                    resumeMergeWindowSeconds = 120,
                                    continuationMergeWindowSeconds = 1_800,
                                    watchedThresholdPercent = 85,
                                ),
                        )

                    env.nowMs = 0L
                    engine
                        .reconcile(
                            listOf(
                                sampleSnapshot(
                                    sessionKey = "s-p1",
                                    ratingKey = "movie-slow",
                                    durationMs = movieDurationMs,
                                    viewOffsetMs = 2_000_000L,
                                ),
                            ),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 1_000_000L
                    val firstStop =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "s-p1",
                                        ratingKey = "movie-slow",
                                        durationMs = movieDurationMs,
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 3_000_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    val firstId = firstStop.historyRecord.shouldNotBeNull().id

                    // Resume 10m later, starting paused at 0ms for 45s while seeking/loading, then playing at 3_000_000ms
                    env.nowMs = 1_600_000L
                    engine
                        .reconcile(
                            listOf(
                                sampleSnapshot(
                                    sessionKey = "s-p2",
                                    ratingKey = "movie-slow",
                                    durationMs = movieDurationMs,
                                    state = PlaybackState.PAUSED,
                                    viewOffsetMs = 0L,
                                ),
                            ),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 1_645_000L
                    engine
                        .reconcile(
                            listOf(
                                sampleSnapshot(
                                    sessionKey = "s-p2",
                                    ratingKey = "movie-slow",
                                    durationMs = movieDurationMs,
                                    state = PlaybackState.PLAYING,
                                    viewOffsetMs = 3_000_000L,
                                ),
                            ),
                            ReconcileTrigger.PERIODIC,
                        ).shouldBeRight()
                    env.nowMs = 2_245_000L
                    val secondStop =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "s-p2",
                                        ratingKey = "movie-slow",
                                        durationMs = movieDurationMs,
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 3_600_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    secondStop.mergedIntoHistory shouldBe true
                    secondStop.historyRecord.shouldNotBeNull().id shouldBe firstId
                    secondStop.historyRecord.shouldNotBeNull().watchedDurationSec shouldBe 1_600
                }
            }
        }

        test("crash recovery continues surviving session and immediately finalizes vanished session with CRASH_RECOVERY") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    env.users
                        .upsert(
                            UserRecord(
                                id = "u-1",
                                serverId = DEFAULT_SERVER_ID,
                                externalUserId = "ext-user-1",
                                username = "alice",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()

                    val surviving =
                        ActiveSessionRecord(
                            serverId = DEFAULT_SERVER_ID,
                            sessionKey = "10",
                            sessionId = "plex-10",
                            userId = "u-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "movie-a",
                                    mediaType = "movie",
                                    title = "Movie A",
                                    durationMs = 1_000_000L,
                                ),
                            viewOffsetMs = 120_000L,
                            state = "playing",
                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                            player = PlayerRecord(playerName = "Web", playerMachineId = "player-1", location = "lan"),
                            startedAtMs = 100_000L,
                            lastSeenAtMs = 200_000L,
                            pausedDurationSec = 15,
                            missedPolls = 1,
                        )
                    val vanished =
                        ActiveSessionRecord(
                            serverId = DEFAULT_SERVER_ID,
                            sessionKey = "11",
                            sessionId = "plex-11",
                            userId = "u-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "movie-b",
                                    mediaType = "movie",
                                    title = "Movie B",
                                    durationMs = 1_000_000L,
                                ),
                            viewOffsetMs = 400_000L,
                            state = "playing",
                            streamTech = StreamTechRecord(streamDecision = "transcode"),
                            player = PlayerRecord(playerName = "TV", playerMachineId = "player-2", location = "lan"),
                            startedAtMs = 50_000L,
                            lastSeenAtMs = 250_000L,
                            pausedDurationSec = 20,
                            missedPolls = 0,
                        )
                    env.sessions.upsert(surviving).shouldBeRight()
                    env.sessions.upsert(vanished).shouldBeRight()

                    val engine = env.createEngine(config = SessionConfig(minPlayDurationSeconds = 60))
                    engine.recoverFromPersistence().shouldBeRight()
                    engine.currentSessions() shouldHaveSize 2

                    env.nowMs = 500_000L
                    val events =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "10",
                                        ratingKey = "movie-a",
                                        title = "Movie A",
                                        viewOffsetMs = 420_000L,
                                    ),
                                ),
                                ReconcileTrigger.PERIODIC,
                            ).shouldBeRight()

                    events shouldHaveSize 2
                    val updatedA = events.filterIsInstance<SessionEvent.SessionUpdated>().single()
                    updatedA.session.startedAtMs shouldBe 100_000L
                    updatedA.session.pausedDurationSec shouldBe 15
                    updatedA.session.missedPolls shouldBe 0

                    val stoppedB = events.filterIsInstance<SessionEvent.SessionStopped>().single()
                    stoppedB.key.ratingKey shouldBe "movie-b"
                    stoppedB.reason shouldBe StopReason.CRASH_RECOVERY
                    val histB = stoppedB.historyRecord.shouldNotBeNull()
                    histB.startedAtMs shouldBe 50_000L
                    histB.stoppedAtMs shouldBe 250_000L
                    histB.pausedDurationSec shouldBe 20
                    histB.watchedDurationSec shouldBe 180
                }
            }
        }

        test("preserves existing user email, displayName, and isAdmin when updating lastSeenAtMs on reconcile") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    env.users
                        .upsert(
                            UserRecord(
                                id = "existing-user-id",
                                serverId = DEFAULT_SERVER_ID,
                                externalUserId = "ext-user-1",
                                username = "alice",
                                displayName = "Alice Wonderland",
                                email = "alice@example.org",
                                thumbUrl = "https://plex.tv/custom",
                                isAdmin = true,
                                lastSeenAtMs = 1_000L,
                                createdAtMs = 500L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()

                    val engine = env.createEngine()
                    env.nowMs = 50_000L
                    val started =
                        engine
                            .reconcile(
                                listOf(sampleSnapshot(userExternalId = "ext-user-1", username = "alice")),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStarted>()

                    started.session.userId shouldBe "existing-user-id"
                    val reloaded = env.users.findById("existing-user-id").shouldBeRight().shouldNotBeNull()
                    reloaded.displayName shouldBe "Alice Wonderland"
                    reloaded.email shouldBe "alice@example.org"
                    reloaded.isAdmin shouldBe true
                    reloaded.lastSeenAtMs shouldBe 50_000L
                }
            }
        }

        test("reconcile propagates Left when serverIdProvider fails") {
            runTest {
                newEnv().use { env ->
                    val failingEngine =
                        SessionStateEngine(
                            serverIdProvider = { MiruError.UpstreamUnavailable(provider = "plex", message = "offline").left() },
                            userRepository = env.users,
                            activeSessionRepository = env.sessions,
                            playbackHistoryRepository = env.history,
                        )
                    failingEngine.reconcile(listOf(sampleSnapshot()), ReconcileTrigger.PERIODIC).shouldBeLeft()
                }
            }
        }

        test("a merged history row keeps the more converted segment's stream details") {
            val transcode = StreamTechRecord(streamDecision = "transcode", videoDecision = "transcode", subtitleDecision = "burn")
            val audioOnly = StreamTechRecord(streamDecision = "transcode", videoDecision = "direct_stream", audioDecision = "transcode")
            val remux = StreamTechRecord(streamDecision = "direct_stream", videoDecision = "copy")
            val directPlay = StreamTechRecord(streamDecision = "direct_play")

            moreConverted(earlier = transcode, later = directPlay) shouldBe transcode
            moreConverted(earlier = transcode, later = audioOnly) shouldBe transcode
            moreConverted(earlier = audioOnly, later = transcode) shouldBe transcode
            moreConverted(earlier = audioOnly, later = remux) shouldBe audioOnly
            moreConverted(earlier = remux, later = audioOnly) shouldBe audioOnly
            moreConverted(earlier = remux, later = transcode) shouldBe transcode
            moreConverted(earlier = directPlay, later = remux) shouldBe remux
            // A tie keeps the later segment's details.
            val laterTranscode = transcode.copy(subtitleDecision = null)
            moreConverted(earlier = transcode, later = laterTranscode) shouldBe laterTranscode
        }

        test("classifyStreamDecision maps video-copy audio transcode to direct stream and track transcode to audio transcode") {
            classifyStreamDecision("direct_play") shouldBe EffectiveStreamDecision.DIRECT_PLAY
            classifyStreamDecision("direct_stream") shouldBe EffectiveStreamDecision.DIRECT_STREAM
            classifyStreamDecision("copy") shouldBe EffectiveStreamDecision.DIRECT_STREAM
            classifyStreamDecision("") shouldBe EffectiveStreamDecision.UNKNOWN
            classifyStreamDecision("weird") shouldBe EffectiveStreamDecision.UNKNOWN

            classifyStreamDecision(
                streamDecision = "transcode",
                videoDecision = "direct_stream",
                audioDecision = "transcode",
                hwTranscode = false,
                mediaType = "movie",
            ) shouldBe EffectiveStreamDecision.DIRECT_STREAM
            classifyStreamDecision(
                streamDecision = "transcode",
                videoDecision = "copy",
                audioDecision = "transcode",
                hwTranscode = true,
                mediaType = "episode",
            ) shouldBe EffectiveStreamDecision.DIRECT_STREAM
            classifyStreamDecision(
                streamDecision = "transcode",
                videoDecision = "direct_play",
                audioDecision = "transcode",
                hwTranscode = false,
                mediaType = "movie",
            ) shouldBe EffectiveStreamDecision.DIRECT_STREAM
            classifyStreamDecision(
                streamDecision = "transcode",
                videoDecision = null,
                audioDecision = "transcode",
                hwTranscode = false,
                mediaType = "movie",
            ) shouldBe EffectiveStreamDecision.DIRECT_STREAM

            classifyStreamDecision(
                streamDecision = "transcode",
                videoDecision = null,
                audioDecision = "transcode",
                hwTranscode = false,
                mediaType = "track",
            ) shouldBe EffectiveStreamDecision.AUDIO_TRANSCODE
            classifyStreamDecision(
                streamDecision = "transcode",
                videoDecision = null,
                audioDecision = null,
                hwTranscode = false,
                mediaType = "track",
            ) shouldBe EffectiveStreamDecision.AUDIO_TRANSCODE

            classifyStreamDecision(
                streamDecision = "transcode",
                videoDecision = "transcode",
                audioDecision = "transcode",
                hwTranscode = true,
                mediaType = "movie",
            ) shouldBe EffectiveStreamDecision.HW_TRANSCODE
            classifyStreamDecision(
                streamDecision = "transcode",
                videoDecision = "transcode",
                audioDecision = "copy",
                hwTranscode = false,
                mediaType = "movie",
            ) shouldBe EffectiveStreamDecision.SW_TRANSCODE
        }

        test("retains mid-session transcode conversion details in history even if playback later switches to direct play") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine(config = SessionConfig(minPlayDurationSeconds = 1))

                    val transcodeSnapshot =
                        sampleSnapshot(
                            sessionKey = "mid-switch",
                            ratingKey = "mov-mid",
                            decision = StreamDecision.TRANSCODE,
                            isHwTranscode = true,
                        ).let {
                            it.copy(
                                technical =
                                    it.technical.copy(
                                        videoCodec = "hevc",
                                        transcodeVideoCodec = "h264",
                                        subtitleDecision = "burn",
                                    ),
                            )
                        }
                    env.nowMs = 1_000L
                    engine.reconcile(listOf(transcodeSnapshot), ReconcileTrigger.NOTIFICATION).shouldBeRight()

                    // Mid-session switch to direct play updates the live session...
                    val directPlaySnapshot =
                        sampleSnapshot(
                            sessionKey = "mid-switch",
                            ratingKey = "mov-mid",
                            decision = StreamDecision.DIRECT_PLAY,
                            viewOffsetMs = 120_000L,
                        )
                    env.nowMs = 60_000L
                    val updated =
                        engine
                            .reconcile(listOf(directPlaySnapshot), ReconcileTrigger.NOTIFICATION)
                            .shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionUpdated>()
                    updated.session.streamTech.streamDecision shouldBe "direct_play"
                    updated.streamDecisionChanged shouldBe true

                    // ...while final history preserves the more converted segment.
                    env.nowMs = 120_000L
                    engine
                        .reconcile(listOf(directPlaySnapshot.copy(state = PlaybackState.STOPPED)), ReconcileTrigger.NOTIFICATION)
                        .shouldBeRight()
                    val recorded = env.history.query(HistoryFilter(serverId = DEFAULT_SERVER_ID)).shouldBeRight().items.single()
                    recorded.streamTech.streamDecision shouldBe "transcode"
                    recorded.streamTech.transcodeVideoCodec shouldBe "h264"
                    recorded.streamTech.subtitleDecision shouldBe "burn"
                }
            }
        }

        test("maintains live transcode technical metadata overlay across start, update, and stop") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine(config = SessionConfig(minPlayDurationSeconds = 1))

                    val initialSnapshot =
                        sampleSnapshot(
                            sessionKey = "tech-1",
                            ratingKey = "mov-tech",
                            decision = StreamDecision.TRANSCODE,
                            isHwTranscode = true,
                        ).let {
                            it.copy(
                                technical =
                                    it.technical.copy(
                                        transcodeVideoCodec = "h264",
                                        transcodeAudioCodec = "aac",
                                        container = "mkv",
                                        transcodeContainer = "mp4",
                                        subtitleDecision = "burn",
                                        transcodeProgress = 42.5,
                                        transcodeSpeed = 0.8,
                                    ),
                            )
                        }

                    env.nowMs = 1_000L
                    engine.reconcile(listOf(initialSnapshot), ReconcileTrigger.NOTIFICATION).shouldBeRight()
                    val key = ActiveSessionKey(DEFAULT_SERVER_ID, "tech-1", "mov-tech")
                    val afterStart = engine.currentLiveTechnical()[key].shouldNotBeNull()
                    afterStart.transcodeProgress shouldBe 42.5
                    afterStart.transcodeSpeed shouldBe 0.8
                    afterStart.container shouldBe "mkv"
                    afterStart.transcodeContainer shouldBe "mp4"
                    // The persisted session keeps what the transcode changed, not just the live overlay.
                    env.sessions
                        .findByKey(key)
                        .shouldBeRight()
                        .shouldNotBeNull()
                        .streamTech
                        .subtitleDecision shouldBe "burn"

                    val updatedSnapshot =
                        initialSnapshot.copy(
                            technical = initialSnapshot.technical.copy(transcodeProgress = 75.0, transcodeSpeed = 2.4),
                        )
                    env.nowMs = 5_000L
                    engine.reconcile(listOf(updatedSnapshot), ReconcileTrigger.PERIODIC).shouldBeRight()
                    val afterUpdate = engine.currentLiveTechnical()[key].shouldNotBeNull()
                    afterUpdate.transcodeProgress shouldBe 75.0
                    afterUpdate.transcodeSpeed shouldBe 2.4

                    env.nowMs = 10_000L
                    engine
                        .reconcile(
                            listOf(initialSnapshot.copy(state = PlaybackState.STOPPED, viewOffsetMs = 100_000L)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    engine.currentLiveTechnical()[key].shouldBeNull()

                    val recorded =
                        env.history
                            .query(HistoryFilter(serverId = DEFAULT_SERVER_ID))
                            .shouldBeRight()
                            .items
                            .single()
                            .streamTech
                    recorded.transcodeVideoCodec shouldBe "h264"
                    recorded.transcodeAudioCodec shouldBe "aac"
                    recorded.container shouldBe "mkv"
                    recorded.transcodeContainer shouldBe "mp4"
                    recorded.subtitleDecision shouldBe "burn"
                }
            }
        }

        test("deduplicates local owner externalId=1 against existing admin or unique username without creating duplicate user") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    env.users
                        .upsert(
                            UserRecord(
                                id = "unused-local",
                                serverId = DEFAULT_SERVER_ID,
                                externalUserId = "0",
                                username = "Local",
                                displayName = "Local",
                                isAdmin = false,
                                createdAtMs = 500L,
                                updatedAtMs = 500L,
                            ),
                        ).shouldBeRight()
                    env.users
                        .upsert(
                            UserRecord(
                                id = "tautulli-owner-id",
                                serverId = DEFAULT_SERVER_ID,
                                externalUserId = "18475316",
                                username = "Vehkiya",
                                displayName = "Vehkiya",
                                email = "owner@example.com",
                                isAdmin = true,
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()

                    val engine = env.createEngine()
                    env.nowMs = 50_000L
                    val started =
                        engine
                            .reconcile(
                                listOf(sampleSnapshot(userExternalId = "1", username = "Vehkiya")),
                                ReconcileTrigger.PERIODIC,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStarted>()

                    started.session.userId shouldBe "tautulli-owner-id"
                    val usersAfter = env.users.findByServer(DEFAULT_SERVER_ID).shouldBeRight()
                    usersAfter.none { it.externalUserId == "1" } shouldBe true
                    env.users.findById("tautulli-owner-id").shouldBeRight().shouldNotBeNull().lastSeenAtMs shouldBe 50_000L
                }
            }
        }

        test("does not apply Plex local-owner fallback to externalId=1 on non-Plex server types") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    env.users
                        .upsert(
                            UserRecord(
                                id = "existing-admin",
                                serverId = DEFAULT_SERVER_ID,
                                externalUserId = "admin-uuid-1234",
                                username = "Owner",
                                displayName = "Owner",
                                isAdmin = true,
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()

                    val engine = env.createEngine(serverType = "jellyfin")
                    env.nowMs = 50_000L
                    val started =
                        engine
                            .reconcile(
                                listOf(sampleSnapshot(userExternalId = "1", username = "Owner")),
                                ReconcileTrigger.PERIODIC,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStarted>()

                    started.session.userId shouldNotBe "existing-admin"
                    val created = env.users.findByExternalId(DEFAULT_SERVER_ID, "1").shouldBeRight().shouldNotBeNull()
                    created.isAdmin shouldBe false
                }
            }
        }

        test("closeAllSessionsForServer writes qualifying plays to history, drops short plays, and emits SessionStopped") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine(config = SessionConfig(minPlayDurationSeconds = 60))
                    val collectedEvents = mutableListOf<SessionEvent>()
                    val collector = launch { engine.sessionEvents.collect { collectedEvents += it } }
                    yield()

                    // Start long play (will be 120s at disconnect) and short play (will be 20s at disconnect)
                    env.nowMs = 10_000L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "long-1", ratingKey = "mov-long", viewOffsetMs = 100_000L)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 110_000L
                    engine
                        .reconcile(
                            listOf(
                                sampleSnapshot(sessionKey = "long-1", ratingKey = "mov-long", viewOffsetMs = 200_000L),
                                sampleSnapshot(sessionKey = "short-1", ratingKey = "mov-short", viewOffsetMs = 20_000L),
                            ),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()

                    env.nowMs = 130_000L
                    val stopped = engine.closeAllSessionsForServer(DEFAULT_SERVER_ID).shouldBeRight()
                    yield()
                    collector.cancel()

                    stopped shouldHaveSize 2
                    stopped.forEach { it.reason shouldBe StopReason.EXPLICIT_STOP }
                    val longEvent = stopped.single { it.key.ratingKey == "mov-long" }
                    val shortEvent = stopped.single { it.key.ratingKey == "mov-short" }
                    longEvent.historyRecord.shouldNotBeNull().watchedDurationSec shouldBe 120
                    shortEvent.historyRecord.shouldBeNull()

                    engine.currentSessions().shouldBeEmpty()
                    env.sessions.findByServer(DEFAULT_SERVER_ID).shouldBeRight().shouldBeEmpty()
                    env.history.query(HistoryFilter(serverId = DEFAULT_SERVER_ID)).shouldBeRight().totalCount shouldBe 1L
                    collectedEvents.filterIsInstance<SessionEvent.SessionStopped>() shouldHaveSize 2
                }
            }
        }

        test("closeAllSessionsForServer also closes persisted sessions that have not yet been recovered in memory") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    env.users.upsert(
                        UserRecord(
                            id = "u-unrec",
                            serverId = DEFAULT_SERVER_ID,
                            externalUserId = "ext-u",
                            username = "unrec",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                    env.sessions
                        .upsert(
                            ActiveSessionRecord(
                                serverId = DEFAULT_SERVER_ID,
                                sessionKey = "persisted-only",
                                sessionId = "sess-persisted",
                                userId = "u-unrec",
                                media =
                                    MediaMetadataRecord(
                                        ratingKey = "mov-p",
                                        mediaType = "movie",
                                        title = "Persisted Film",
                                        durationMs = 6_000_000L,
                                    ),
                                viewOffsetMs = 600_000L,
                                state = "playing",
                                streamTech = StreamTechRecord(streamDecision = "direct_play"),
                                player = PlayerRecord(playerName = "Apple TV"),
                                startedAtMs = 1_000L,
                                lastSeenAtMs = 50_000L,
                            ),
                        ).shouldBeRight()

                    val freshEngine = env.createEngine(config = SessionConfig(minPlayDurationSeconds = 30))
                    env.nowMs = 121_000L
                    val stopped = freshEngine.closeAllSessionsForServer(DEFAULT_SERVER_ID).shouldBeRight()
                    stopped shouldHaveSize 1
                    stopped.single().historyRecord.shouldNotBeNull().watchedDurationSec shouldBe 120
                    env.sessions.findByServer(DEFAULT_SERVER_ID).shouldBeRight().shouldBeEmpty()
                }
            }
        }

        test("newlyWatched is true only when a finalized or merged play crosses the watched threshold for the first time") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine =
                        env.createEngine(
                            config =
                                SessionConfig(
                                    minPlayDurationSeconds = 120,
                                    resumeMergeWindowSeconds = 120,
                                    watchedThresholdPercent = 85,
                                ),
                        )

                    // 1) Sub-threshold play duration -> unrecorded, newlyWatched = false
                    env.nowMs = 0L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "s-short", ratingKey = "rk-short", viewOffsetMs = 950_000L)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 60_000L
                    val shortStop =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "s-short",
                                        ratingKey = "rk-short",
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 950_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    shortStop.historyRecord.shouldBeNull()
                    shortStop.newlyWatched shouldBe false

                    // 2) Fresh play >= minPlayDuration and >= watchedThresholdPercent -> newlyWatched = true
                    env.nowMs = 100_000L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "s-fresh", ratingKey = "rk-fresh", viewOffsetMs = 100_000L)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 300_000L
                    val freshWatched =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "s-fresh",
                                        ratingKey = "rk-fresh",
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 900_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    freshWatched.historyRecord.shouldNotBeNull().isWatched shouldBe true
                    freshWatched.mergedIntoHistory shouldBe false
                    freshWatched.newlyWatched shouldBe true

                    // 3) Resume merged into an already-watched history row -> newlyWatched = false
                    env.nowMs = 350_000L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "s-fresh-2", ratingKey = "rk-fresh", viewOffsetMs = 900_000L)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 380_000L
                    val mergedAlreadyWatched =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "s-fresh-2",
                                        ratingKey = "rk-fresh",
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 980_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    mergedAlreadyWatched.mergedIntoHistory shouldBe true
                    mergedAlreadyWatched.historyRecord.shouldNotBeNull().isWatched shouldBe true
                    mergedAlreadyWatched.newlyWatched shouldBe false

                    // 4) Fresh play below watched threshold -> newlyWatched = false, then resume crosses threshold -> true
                    env.nowMs = 500_000L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "s-part1", ratingKey = "rk-merge", viewOffsetMs = 100_000L)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 700_000L
                    val unwatchedStop =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "s-part1",
                                        ratingKey = "rk-merge",
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 500_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    unwatchedStop.historyRecord.shouldNotBeNull().isWatched shouldBe false
                    unwatchedStop.newlyWatched shouldBe false

                    env.nowMs = 760_000L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "s-part2", ratingKey = "rk-merge", viewOffsetMs = 500_000L)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 800_000L
                    val crossedThreshold =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "s-part2",
                                        ratingKey = "rk-merge",
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 900_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    crossedThreshold.mergedIntoHistory shouldBe true
                    crossedThreshold.historyRecord.shouldNotBeNull().isWatched shouldBe true
                    crossedThreshold.newlyWatched shouldBe true
                }
            }
        }

        test("crash-recovered session crossing watched threshold emits CRASH_RECOVERY with newlyWatched = true") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val firstEngine = env.createEngine(config = SessionConfig(minPlayDurationSeconds = 120, watchedThresholdPercent = 85))
                    env.nowMs = 0L
                    firstEngine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "s-crash", ratingKey = "rk-crash", viewOffsetMs = 100_000L)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    env.nowMs = 200_000L
                    firstEngine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "s-crash", ratingKey = "rk-crash", viewOffsetMs = 920_000L)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()

                    val restartedEngine =
                        env.createEngine(config = SessionConfig(minPlayDurationSeconds = 120, watchedThresholdPercent = 85))
                    env.nowMs = 300_000L
                    val recovered =
                        restartedEngine
                            .reconcile(emptyList(), ReconcileTrigger.PERIODIC)
                            .shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    recovered.reason shouldBe StopReason.CRASH_RECOVERY
                    recovered.historyRecord.shouldNotBeNull().isWatched shouldBe true
                    recovered.newlyWatched shouldBe true
                }
            }
        }

        test("closeAllSessionsForServer skips sessions already finalized by another engine") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine1 = env.createEngine(config = SessionConfig(minPlayDurationSeconds = 60))
                    val engine2 = env.createEngine(config = SessionConfig(minPlayDurationSeconds = 60))

                    env.nowMs = 10_000L
                    engine1
                        .reconcile(
                            listOf(
                                sampleSnapshot(sessionKey = "s-1", ratingKey = "mov-1", viewOffsetMs = 100_000L),
                                sampleSnapshot(sessionKey = "s-2", ratingKey = "mov-2", viewOffsetMs = 100_000L),
                            ),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    engine2.recoverFromPersistence().shouldBeRight()

                    // engine2 closes only s-1 via explicit stop
                    env.nowMs = 130_000L
                    engine2
                        .reconcile(
                            listOf(
                                sampleSnapshot(
                                    sessionKey = "s-1",
                                    ratingKey = "mov-1",
                                    state = PlaybackState.STOPPED,
                                    viewOffsetMs = 200_000L,
                                ),
                                sampleSnapshot(sessionKey = "s-2", ratingKey = "mov-2", viewOffsetMs = 200_000L),
                            ),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()

                    // engine1 still had s-1 in memory; closeAllSessionsForServer emits only s-2
                    val closed = engine1.closeAllSessionsForServer(DEFAULT_SERVER_ID).shouldBeRight()
                    closed shouldHaveSize 1
                    closed.single().key.sessionKey shouldBe "s-2"
                    env.history.query(HistoryFilter(serverId = DEFAULT_SERVER_ID)).shouldBeRight().totalCount shouldBe 2L
                }
            }
        }

        test("fallback PlaybackHistoryRepository.finalizeActiveSession works with deleteByKey claim and handles already-claimed sessions") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val fallbackHistory =
                        object : PlaybackHistoryRepository by env.history {
                            override val claimsActiveSessionOnFinalize: Boolean
                                get() = false

                            override suspend fun finalizeActiveSession(
                                request: SessionFinalizationRequest,
                                historyIdGenerator: () -> String,
                            ): Either<MiruError.PersistenceError, SessionFinalizationOutcome> =
                                super<PlaybackHistoryRepository>.finalizeActiveSession(request, historyIdGenerator)
                        }
                    val engine =
                        SessionStateEngine(
                            serverIdProvider = { DEFAULT_SERVER_ID.right() },
                            userRepository = env.users,
                            activeSessionRepository = env.sessions,
                            playbackHistoryRepository = fallbackHistory,
                            config = SessionConfig(minPlayDurationSeconds = 60, resumeMergeWindowSeconds = 120),
                            clock = { env.nowMs },
                        )

                    // 1) Short play -> BelowMinDuration
                    env.nowMs = 0L
                    engine.reconcile(listOf(sampleSnapshot(sessionKey = "f-short", ratingKey = "rk-1")), ReconcileTrigger.NOTIFICATION)
                        .shouldBeRight()
                    env.nowMs = 10_000L
                    val shortStop =
                        engine
                            .reconcile(
                                listOf(sampleSnapshot(sessionKey = "f-short", ratingKey = "rk-1", state = PlaybackState.STOPPED)),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    shortStop.historyRecord.shouldBeNull()

                    // 2) Full play -> Inserted, followed by trailing resume -> Merged
                    env.nowMs = 100_000L
                    engine.reconcile(listOf(sampleSnapshot(sessionKey = "f-1", ratingKey = "rk-2")), ReconcileTrigger.NOTIFICATION)
                        .shouldBeRight()
                    env.nowMs = 200_000L
                    val fullStop =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "f-1",
                                        ratingKey = "rk-2",
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 500_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    fullStop.historyRecord.shouldNotBeNull().watchedDurationSec shouldBe 100

                    env.nowMs = 230_000L
                    engine.reconcile(listOf(sampleSnapshot(sessionKey = "f-2", ratingKey = "rk-2")), ReconcileTrigger.NOTIFICATION)
                        .shouldBeRight()
                    env.nowMs = 260_000L
                    val mergedStop =
                        engine
                            .reconcile(
                                listOf(
                                    sampleSnapshot(
                                        sessionKey = "f-2",
                                        ratingKey = "rk-2",
                                        state = PlaybackState.STOPPED,
                                        viewOffsetMs = 900_000L,
                                    ),
                                ),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    mergedStop.mergedIntoHistory shouldBe true
                    mergedStop.historyRecord.shouldNotBeNull().watchedDurationSec shouldBe 130

                    // 3) Already deleted before finalize -> returns null (no duplicate SessionStopped)
                    env.nowMs = 500_000L
                    engine.reconcile(listOf(sampleSnapshot(sessionKey = "f-3", ratingKey = "rk-3")), ReconcileTrigger.NOTIFICATION)
                        .shouldBeRight()
                    env.sessions.deleteByKey(ActiveSessionKey(DEFAULT_SERVER_ID, "f-3", "rk-3")).shouldBeRight() shouldBe true
                    env.nowMs = 600_000L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "f-3", ratingKey = "rk-3", state = PlaybackState.STOPPED)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                        .shouldBeEmpty()
                }
            }
        }

        test("rejects negative userLastSeenThrottleMs") {
            newEnv().use { env ->
                shouldThrow<IllegalArgumentException> {
                    SessionStateEngine(
                        serverIdProvider = { DEFAULT_SERVER_ID.right() },
                        userRepository = env.users,
                        activeSessionRepository = env.sessions,
                        playbackHistoryRepository = env.history,
                        userLastSeenThrottleMs = -1L,
                    )
                }
            }
        }

        test("throttles users.last_seen_at_ms on ongoing polls and updates on start, threshold crossing, and clean stop") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val updateLastSeenCalls = mutableListOf<Pair<String, Long>>()
                    val spyUsers =
                        object : UserRepository by env.users {
                            override suspend fun updateLastSeen(
                                id: String,
                                lastSeenAtMs: Long,
                                updatedAtMs: Long,
                            ): Either<MiruError.PersistenceError, Boolean> {
                                updateLastSeenCalls += id to lastSeenAtMs
                                return env.users.updateLastSeen(id, lastSeenAtMs, updatedAtMs)
                            }
                        }
                    val seq = AtomicInteger(0)
                    val engine =
                        SessionStateEngine(
                            serverIdProvider = { DEFAULT_SERVER_ID.right() },
                            userRepository = spyUsers,
                            activeSessionRepository = env.sessions,
                            playbackHistoryRepository = env.history,
                            config = SessionConfig(minPlayDurationSeconds = 10),
                            clock = { env.nowMs },
                            idGenerator = { "u-gen-${seq.incrementAndGet()}" },
                            transactionRunner = ExposedTransactionRunner(env.handle),
                            userLastSeenThrottleMs = 60_000L,
                        )

                    // Start at t=10s -> created with lastSeenAtMs = 10_000L
                    env.nowMs = 10_000L
                    engine.reconcile(listOf(sampleSnapshot(viewOffsetMs = 10_000L)), ReconcileTrigger.NOTIFICATION).shouldBeRight()
                    env.users.findByExternalId(DEFAULT_SERVER_ID, "ext-user-1").shouldBeRight()?.lastSeenAtMs shouldBe 10_000L
                    updateLastSeenCalls.shouldBeEmpty()

                    // Ongoing ticks inside 60s throttle window -> updateLastSeen skipped
                    env.nowMs = 25_000L
                    engine.reconcile(listOf(sampleSnapshot(viewOffsetMs = 25_000L)), ReconcileTrigger.PERIODIC).shouldBeRight()
                    env.nowMs = 69_999L
                    engine.reconcile(listOf(sampleSnapshot(viewOffsetMs = 69_999L)), ReconcileTrigger.PERIODIC).shouldBeRight()
                    updateLastSeenCalls.shouldBeEmpty()
                    env.users.findByExternalId(DEFAULT_SERVER_ID, "ext-user-1").shouldBeRight()?.lastSeenAtMs shouldBe 10_000L

                    // Ongoing tick >= 60s after last persisted (70_000 - 10_000 = 60_000) -> persisted
                    env.nowMs = 70_000L
                    engine.reconcile(listOf(sampleSnapshot(viewOffsetMs = 70_000L)), ReconcileTrigger.PERIODIC).shouldBeRight()
                    updateLastSeenCalls shouldHaveSize 1
                    updateLastSeenCalls.last().second shouldBe 70_000L
                    env.users.findByExternalId(DEFAULT_SERVER_ID, "ext-user-1").shouldBeRight()?.lastSeenAtMs shouldBe 70_000L

                    // Another ongoing tick inside the new 60s window -> skipped
                    env.nowMs = 95_000L
                    engine.reconcile(listOf(sampleSnapshot(viewOffsetMs = 95_000L)), ReconcileTrigger.PERIODIC).shouldBeRight()
                    updateLastSeenCalls shouldHaveSize 1

                    // Clean explicit stop at t=105s -> updates users.last_seen_at_ms to 105_000L
                    env.nowMs = 105_000L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(state = PlaybackState.STOPPED, viewOffsetMs = 105_000L)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()
                    updateLastSeenCalls shouldHaveSize 2
                    updateLastSeenCalls.last().second shouldBe 105_000L
                    env.users.findByExternalId(DEFAULT_SERVER_ID, "ext-user-1").shouldBeRight()?.lastSeenAtMs shouldBe 105_000L

                    // Crash recovery finalization does NOT overwrite users.last_seen_at_ms
                    env.nowMs = 200_000L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "20", ratingKey = "mov-crash", viewOffsetMs = 10_000L)),
                            ReconcileTrigger.PERIODIC,
                        ).shouldBeRight()
                    val callsBeforeRecovery = updateLastSeenCalls.size
                    env.nowMs = 230_000L
                    engine
                        .reconcile(
                            listOf(sampleSnapshot(sessionKey = "20", ratingKey = "mov-crash", viewOffsetMs = 40_000L)),
                            ReconcileTrigger.PERIODIC,
                        ).shouldBeRight()
                    // Active session has lastSeenAtMs = 230_000L while user still has 200_000L; simulate restart & crash recovery
                    engine.resetInMemoryState()
                    env.nowMs = 300_000L
                    val recovered = engine.reconcile(emptyList(), ReconcileTrigger.PERIODIC).shouldBeRight()
                    recovered.single().shouldBeInstanceOf<SessionEvent.SessionStopped>().reason shouldBe StopReason.CRASH_RECOVERY
                    updateLastSeenCalls shouldHaveSize callsBeforeRecovery
                    env.users.findByExternalId(DEFAULT_SERVER_ID, "ext-user-1").shouldBeRight()?.lastSeenAtMs shouldBe 200_000L
                }
            }
        }

        test("batches all active session upserts into one upsertBatch call per reconcile transaction and preserves crash recovery fields") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val singleUpsertCalls = AtomicInteger(0)
                    val batchSizes = mutableListOf<Int>()
                    val writeTxCalls = AtomicInteger(0)

                    val spySessions =
                        object : ActiveSessionRepository by env.sessions {
                            override suspend fun upsert(session: ActiveSessionRecord): Either<MiruError.PersistenceError, Unit> {
                                singleUpsertCalls.incrementAndGet()
                                return env.sessions.upsert(session)
                            }

                            override suspend fun upsertBatch(
                                sessions: List<ActiveSessionRecord>,
                            ): Either<MiruError.PersistenceError, Unit> {
                                batchSizes += sessions.size
                                return env.sessions.upsertBatch(sessions)
                            }
                        }
                    val realTxRunner = ExposedTransactionRunner(env.handle)
                    val spyTxRunner =
                        object : DatabaseTransactionRunner {
                            override suspend fun <T> withTransaction(
                                operation: String,
                                block: suspend Raise<MiruError>.() -> T,
                            ): Either<MiruError, T> {
                                writeTxCalls.incrementAndGet()
                                return realTxRunner.withTransaction(operation, block)
                            }

                            override suspend fun <T> withReadTransaction(
                                operation: String,
                                block: suspend Raise<MiruError>.() -> T,
                            ): Either<MiruError, T> = realTxRunner.withReadTransaction(operation, block)
                        }
                    val seq = AtomicInteger(0)
                    val engine =
                        SessionStateEngine(
                            serverIdProvider = { DEFAULT_SERVER_ID.right() },
                            userRepository = env.users,
                            activeSessionRepository = spySessions,
                            playbackHistoryRepository = env.history,
                            missedPollsThreshold = 2,
                            clock = { env.nowMs },
                            idGenerator = { "batch-id-${seq.incrementAndGet()}" },
                            transactionRunner = spyTxRunner,
                        )

                    val s1 = sampleSnapshot(sessionKey = "k1", ratingKey = "m1", userExternalId = "u1", username = "alice")
                    val s2 = sampleSnapshot(sessionKey = "k2", ratingKey = "m2", userExternalId = "u2", username = "bob")
                    val s3 = sampleSnapshot(sessionKey = "k3", ratingKey = "m3", userExternalId = "u3", username = "carol")

                    // Start 3 concurrent streams in one reconcile pass -> 1 transaction, 1 batch of 3, 0 single upserts
                    env.nowMs = 10_000L
                    engine.reconcile(listOf(s1, s2, s3), ReconcileTrigger.PERIODIC).shouldBeRight() shouldHaveSize 3
                    writeTxCalls.get() shouldBe 1
                    singleUpsertCalls.get() shouldBe 0
                    batchSizes shouldBe listOf(3)

                    // Ongoing pass: s1 playing updated offset, s2 paused, s3 missed 1 poll -> still 1 tx, 1 batch of 3
                    env.nowMs = 20_000L
                    engine
                        .reconcile(
                            listOf(
                                s1.copy(viewOffsetMs = 45_000L),
                                s2.copy(state = PlaybackState.PAUSED, viewOffsetMs = 12_000L),
                            ),
                            ReconcileTrigger.PERIODIC,
                        ).shouldBeRight() shouldHaveSize 2
                    writeTxCalls.get() shouldBe 2
                    singleUpsertCalls.get() shouldBe 0
                    batchSizes shouldBe listOf(3, 3)

                    // Pause accumulates on s2 at t=30s; verify persisted crash-recovery fields in DB
                    env.nowMs = 30_000L
                    engine
                        .reconcile(
                            listOf(
                                s1.copy(viewOffsetMs = 55_000L),
                                s2.copy(state = PlaybackState.PAUSED, viewOffsetMs = 12_000L),
                                s3.copy(viewOffsetMs = 30_000L),
                            ),
                            ReconcileTrigger.PERIODIC,
                        ).shouldBeRight()
                    val persisted = env.sessions.findByServer(DEFAULT_SERVER_ID).shouldBeRight().associateBy { it.sessionKey }
                    persisted["k1"]?.viewOffsetMs shouldBe 55_000L
                    persisted["k1"]?.lastSeenAtMs shouldBe 30_000L
                    persisted["k2"]?.state shouldBe "paused"
                    persisted["k2"]?.pausedDurationSec shouldBe 10
                    persisted["k3"]?.missedPolls shouldBe 0
                }
            }
        }

        test("rolled-back reconcile transaction does not leave stale user last_seen throttle timestamps in memory") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    var failNextBatch = false
                    val flakySessions =
                        object : ActiveSessionRepository by env.sessions {
                            override suspend fun upsertBatch(
                                sessions: List<ActiveSessionRecord>,
                            ): Either<MiruError.PersistenceError, Unit> =
                                if (failNextBatch) {
                                    failNextBatch = false
                                    MiruError.PersistenceError("active_session_upsert_batch", "injected failure").left()
                                } else {
                                    env.sessions.upsertBatch(sessions)
                                }
                        }
                    val engine =
                        SessionStateEngine(
                            serverIdProvider = { DEFAULT_SERVER_ID.right() },
                            userRepository = env.users,
                            activeSessionRepository = flakySessions,
                            playbackHistoryRepository = env.history,
                            clock = { env.nowMs },
                            transactionRunner = ExposedTransactionRunner(env.handle),
                            userLastSeenThrottleMs = 60_000L,
                        )

                    // Start at t=10s
                    env.nowMs = 10_000L
                    engine.reconcile(listOf(sampleSnapshot(viewOffsetMs = 10_000L)), ReconcileTrigger.PERIODIC).shouldBeRight()
                    env.users.findByExternalId(DEFAULT_SERVER_ID, "ext-user-1").shouldBeRight()?.lastSeenAtMs shouldBe 10_000L

                    // At t=80s (>= 60s), updateLastSeen runs inside tx, then upsertBatch fails -> tx rolls back!
                    env.nowMs = 80_000L
                    failNextBatch = true
                    engine.reconcile(listOf(sampleSnapshot(viewOffsetMs = 80_000L)), ReconcileTrigger.PERIODIC).shouldBeLeft()
                    env.users.findByExternalId(DEFAULT_SERVER_ID, "ext-user-1").shouldBeRight()?.lastSeenAtMs shouldBe 10_000L

                    // Retry at t=85s (only 5s after failed 80s, but 75s after committed 10s) -> MUST persist 85_000L!
                    env.nowMs = 85_000L
                    engine.reconcile(listOf(sampleSnapshot(viewOffsetMs = 85_000L)), ReconcileTrigger.PERIODIC).shouldBeRight()
                    env.users.findByExternalId(DEFAULT_SERVER_ID, "ext-user-1").shouldBeRight()?.lastSeenAtMs shouldBe 85_000L
                }
            }
        }

        test("default ActiveSessionRepository.upsertBatch delegates to upsert per record") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    env.users
                        .upsert(
                            UserRecord(
                                id = "u-1",
                                serverId = DEFAULT_SERVER_ID,
                                externalUserId = "ext-1",
                                username = "alice",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    val fallbackRepo =
                        object : ActiveSessionRepository {
                            override suspend fun upsert(session: ActiveSessionRecord) = env.sessions.upsert(session)

                            override suspend fun findByKey(key: ActiveSessionKey) = env.sessions.findByKey(key)

                            override suspend fun findByServer(serverId: String) = env.sessions.findByServer(serverId)

                            override suspend fun findAll() = env.sessions.findAll()

                            override suspend fun deleteByKey(key: ActiveSessionKey) = env.sessions.deleteByKey(key)

                            override suspend fun deleteStaleMissing(
                                serverId: String,
                                activeKeys: Set<ActiveSessionKey>,
                            ) = env.sessions.deleteStaleMissing(serverId, activeKeys)
                        }
                    val rec =
                        ActiveSessionRecord(
                            serverId = DEFAULT_SERVER_ID,
                            sessionKey = "s-default",
                            userId = "u-1",
                            media = MediaMetadataRecord(ratingKey = "m-1", mediaType = "movie", title = "Dune", durationMs = 1_000L),
                            viewOffsetMs = 100L,
                            state = "playing",
                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                            player = PlayerRecord(playerName = "Web"),
                            startedAtMs = 1_000L,
                            lastSeenAtMs = 2_000L,
                        )
                    fallbackRepo.upsertBatch(listOf(rec)).shouldBeRight()
                    fallbackRepo.findByKey(rec.key).shouldBeRight() shouldBe rec
                }
            }
        }

        test(
            "records short music tracks, keeps back-to-back completed track repeats separate, " +
                "and honors watchedSec when viewOffset lags",
        ) {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine =
                        env.createEngine(
                            config =
                                SessionConfig(
                                    minPlayDurationSeconds = 120,
                                    resumeMergeWindowSeconds = 120,
                                    watchedThresholdPercent = 85,
                                ),
                        )

                    // 1. Short 20s interlude played to completion (18s) must be recorded even with minPlayDurationSeconds=120
                    env.nowMs = 0L
                    val interludeStart =
                        sampleSnapshot(
                            sessionKey = "trk-s1",
                            ratingKey = "trk-interlude",
                            mediaType = MediaType.TRACK,
                            title = "Interlude",
                            durationMs = 20_000L,
                            viewOffsetMs = 0L,
                        )
                    engine.reconcile(listOf(interludeStart), ReconcileTrigger.NOTIFICATION).shouldBeRight()
                    env.nowMs = 18_000L
                    val interludeStop =
                        engine
                            .reconcile(
                                listOf(interludeStart.copy(state = PlaybackState.STOPPED, viewOffsetMs = 18_000L)),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    interludeStop.historyRecord.shouldNotBeNull().let { rec ->
                        rec.watchedDurationSec shouldBe 18
                        rec.isWatched shouldBe true
                    }

                    // 2. Back-to-back completed track plays within 120s must NOT merge, and poll-lagged viewOffset still completes
                    val trackStart1 =
                        sampleSnapshot(
                            sessionKey = "trk-s2",
                            ratingKey = "trk-feather",
                            mediaType = MediaType.TRACK,
                            title = "Feather",
                            durationMs = 180_000L,
                            viewOffsetMs = 0L,
                            playerMachineId = "plexamp-1",
                        )
                    env.nowMs = 100_000L
                    engine.reconcile(listOf(trackStart1), ReconcileTrigger.NOTIFICATION).shouldBeRight()
                    // Last poll saw viewOffsetMs = 140s (77% < 85%), then track finished at 171s watched (95%)
                    env.nowMs = 271_000L
                    val play1 =
                        engine
                            .reconcile(
                                listOf(trackStart1.copy(state = PlaybackState.STOPPED, viewOffsetMs = 140_000L)),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    play1.mergedIntoHistory shouldBe false
                    play1.historyRecord.shouldNotBeNull().let { rec ->
                        rec.isWatched shouldBe true
                        rec.completionPercent shouldBe 95.0
                    }

                    // Immediately repeat the same track 5s later (well within 120s resume window) for 35s
                    env.nowMs = 280_000L
                    val trackStart2 = trackStart1.copy(sessionKey = "trk-s3", viewOffsetMs = 0L)
                    engine.reconcile(listOf(trackStart2), ReconcileTrigger.NOTIFICATION).shouldBeRight()
                    env.nowMs = 315_000L
                    val play2 =
                        engine
                            .reconcile(
                                listOf(trackStart2.copy(state = PlaybackState.STOPPED, viewOffsetMs = 35_000L)),
                                ReconcileTrigger.NOTIFICATION,
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    play2.mergedIntoHistory shouldBe false
                    play2.historyRecord.shouldNotBeNull().watchedDurationSec shouldBe 35

                    val tracks =
                        env.history
                            .query(HistoryFilter(serverId = DEFAULT_SERVER_ID, mediaType = "track"))
                            .shouldBeRight()
                    tracks.totalCount shouldBe 3L
                }
            }
        }

        test("discardSessionsForSections removes excluded active sessions without writing playback_history") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine()

                    val keptSnap = sampleSnapshot(sessionKey = "keep-1", ratingKey = "mov-keep", title = "Kept Movie")
                    val excludedDirectSnap =
                        sampleSnapshot(sessionKey = "excl-direct", ratingKey = "mov-excl-1", title = "Home Video").let { snap ->
                            snap.copy(media = snap.media.copy(librarySectionId = "sec-home"))
                        }
                    val excludedResolvedSnap =
                        sampleSnapshot(sessionKey = "excl-resolved", ratingKey = "jf-excl-2", title = "Jellyfin Home Video").let { snap ->
                            snap.copy(media = snap.media.copy(librarySectionId = null))
                        }

                    env.nowMs = 10_000L
                    engine
                        .reconcile(listOf(keptSnap, excludedDirectSnap, excludedResolvedSnap), ReconcileTrigger.NOTIFICATION)
                        .shouldBeRight()
                    engine.currentSessions() shouldHaveSize 3

                    env.nowMs = 120_000L
                    val events =
                        engine
                            .discardSessionsForSections(
                                serverId = DEFAULT_SERVER_ID,
                                excludedSectionKeys = setOf("sec-home"),
                                resolveSectionKey = { ratingKey -> if (ratingKey == "jf-excl-2") "sec-home" else null },
                            ).shouldBeRight()

                    events shouldHaveSize 2
                    events.forEach { ev ->
                        val stopped = ev.shouldBeInstanceOf<SessionEvent.SessionStopped>()
                        stopped.historyRecord.shouldBeNull()
                        stopped.mergedIntoHistory shouldBe false
                    }
                    engine.currentSessions().map { it.sessionKey } shouldBe listOf("keep-1")
                    env.sessions.findAll().shouldBeRight().map { it.sessionKey } shouldBe listOf("keep-1")
                    env.history.query(HistoryFilter(serverId = DEFAULT_SERVER_ID)).shouldBeRight().totalCount shouldBe 0L
                }
            }
        }

        test("updates persisted location and emits SessionUpdated when a live session roams WAN <-> LAN") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine()

                    val baseSnap = sampleSnapshot(sessionKey = "roam-1", ratingKey = "mov-roam")
                    val wanSnap =
                        baseSnap.copy(
                            player = baseSnap.player.copy(location = StreamLocation.WAN, isLocal = false, address = "185.32.2.114"),
                        )
                    env.nowMs = 10_000L
                    val started =
                        engine
                            .reconcile(listOf(wanSnap), ReconcileTrigger.NOTIFICATION)
                            .shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStarted>()
                    started.session.player.location shouldBe "wan"

                    // Switch WAN -> LAN within throttle window: player change must bypass progress-only fast path and persist
                    val lanSnap =
                        wanSnap.copy(
                            viewOffsetMs = wanSnap.viewOffsetMs + 5_000L,
                            player = wanSnap.player.copy(location = StreamLocation.LAN, isLocal = true, address = "192.168.1.145"),
                        )
                    env.nowMs = 15_000L
                    val toLan =
                        engine
                            .reconcile(listOf(lanSnap), ReconcileTrigger.PERIODIC)
                            .shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionUpdated>()
                    toLan.session.player.location shouldBe "lan"
                    toLan.session.player.ipAddress shouldBe "192.168.1.145"
                    env.sessions.findAll().shouldBeRight().single().player.location shouldBe "lan"

                    // Switch LAN -> WAN
                    val backToWanSnap =
                        lanSnap.copy(
                            viewOffsetMs = lanSnap.viewOffsetMs + 5_000L,
                            player = lanSnap.player.copy(location = StreamLocation.WAN, isLocal = false, address = "185.32.2.114"),
                        )
                    env.nowMs = 20_000L
                    val toWan =
                        engine
                            .reconcile(listOf(backToWanSnap), ReconcileTrigger.PERIODIC)
                            .shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionUpdated>()
                    toWan.session.player.location shouldBe "wan"
                    toWan.session.player.ipAddress shouldBe "185.32.2.114"
                    env.sessions.findAll().shouldBeRight().single().player.location shouldBe "wan"
                }
            }
        }

        test("Live TV sessions finalize with completionPercent=0.0, duration-based isWatched, and title-aware resume merge") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine =
                        env.createEngine(
                            config =
                                SessionConfig(
                                    minPlayDurationSeconds = 120,
                                    resumeMergeWindowSeconds = 120,
                                    watchedThresholdPercent = 85,
                                ),
                            missedPollsThreshold = 1,
                        )

                    // 1. EPG-backed Live TV stream (has non-zero durationMs and viewOffsetMs) still records completionPercent = 0.0
                    //    and evaluates isWatched purely from watchedDurationSec >= minPlayDurationSeconds.
                    val epgLiveSnap =
                        sampleSnapshot(
                            sessionKey = "live-1",
                            ratingKey = "channel:espn",
                            mediaType = MediaType.LIVE_TV,
                            title = "SportsCenter",
                            grandparentTitle = "ESPN HD",
                            durationMs = 3_600_000L,
                            viewOffsetMs = 1_800_000L,
                        )
                    env.nowMs = 10_000L
                    engine.reconcile(listOf(epgLiveSnap), ReconcileTrigger.NOTIFICATION).shouldBeRight()

                    // Advance 180s and update EPG program in place while session stays active
                    env.nowMs = 190_000L
                    engine.reconcile(listOf(epgLiveSnap), ReconcileTrigger.PERIODIC).shouldBeRight()
                    env.nowMs = 200_000L
                    val stopped1 =
                        engine
                            .reconcile(
                                emptyList(),
                                ReconcileTrigger.NOTIFICATION,
                                stopped = setOf(StoppedPlayback("live-1", "channel:espn")),
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    val hist1 = stopped1.historyRecord.shouldNotBeNull()
                    hist1.completionPercent shouldBe 0.0
                    hist1.isWatched shouldBe true
                    hist1.media.grandparentTitle shouldBe "ESPN HD"
                    hist1.media.title shouldBe "SportsCenter"

                    // 2. Reconnect on same channel + same program within resumeMergeWindowSeconds merges cleanly
                    env.nowMs = 230_000L
                    engine.reconcile(listOf(epgLiveSnap), ReconcileTrigger.NOTIFICATION).shouldBeRight()
                    env.nowMs = 355_000L
                    engine.reconcile(listOf(epgLiveSnap), ReconcileTrigger.PERIODIC).shouldBeRight()
                    env.nowMs = 360_000L
                    val stopped2 =
                        engine
                            .reconcile(
                                emptyList(),
                                ReconcileTrigger.NOTIFICATION,
                                stopped = setOf(StoppedPlayback("live-1", "channel:espn")),
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    stopped2.mergedIntoHistory shouldBe true
                    stopped2.historyRecord.shouldNotBeNull().completionPercent shouldBe 0.0

                    // 3. Switching to a different EPG program title on the same channel within merge window does NOT merge
                    val nextProgramSnap =
                        epgLiveSnap.copy(media = epgLiveSnap.media.copy(title = "NBA Countdown", durationMs = null))
                    env.nowMs = 400_000L
                    engine.reconcile(listOf(nextProgramSnap), ReconcileTrigger.NOTIFICATION).shouldBeRight()
                    env.nowMs = 535_000L
                    engine.reconcile(listOf(nextProgramSnap), ReconcileTrigger.PERIODIC).shouldBeRight()
                    env.nowMs = 540_000L
                    val stopped3 =
                        engine
                            .reconcile(
                                emptyList(),
                                ReconcileTrigger.NOTIFICATION,
                                stopped = setOf(StoppedPlayback("live-1", "channel:espn")),
                            ).shouldBeRight()
                            .single()
                            .shouldBeInstanceOf<SessionEvent.SessionStopped>()
                    stopped3.mergedIntoHistory shouldBe false
                    stopped3.historyRecord.shouldNotBeNull().let { rec ->
                        rec.media.title shouldBe "NBA Countdown"
                        rec.completionPercent shouldBe 0.0
                        rec.isWatched shouldBe true
                    }
                    env.history.query(HistoryFilter(serverId = DEFAULT_SERVER_ID)).shouldBeRight().totalCount shouldBe 2L
                }
            }
        }

        test(
            "FeatureGatedSessionFilter + SessionStateEngine handles MOVIE -> LIVE_TV, LIVE_TV -> MOVIE, and disable-restart crash recovery",
        ) {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine =
                        env.createEngine(
                            config = SessionConfig(minPlayDurationSeconds = 60),
                            missedPollsThreshold = 2,
                        )
                    val filter = FeatureGatedSessionFilter(delegate = engine, policy = MediaFeaturePolicy(emptySet()))

                    val movieSnap =
                        sampleSnapshot(
                            sessionKey = "client-1",
                            ratingKey = "mov-1",
                            mediaType = MediaType.MOVIE,
                            title = "Dune",
                        )
                    val liveSnap =
                        sampleSnapshot(
                            sessionKey = "client-1",
                            ratingKey = "ch-1",
                            mediaType = MediaType.LIVE_TV,
                            title = "News",
                            grandparentTitle = "CNN",
                            durationMs = null,
                        )

                    // Start MOVIE, watch 90s, then switch same client sessionKey to LIVE_TV while ENABLE_LIVE_TV=false
                    env.nowMs = 10_000L
                    filter.onSnapshots(listOf(movieSnap), ReconcileTrigger.NOTIFICATION, emptySet())
                    engine.currentSessions().map { it.media.ratingKey } shouldBe listOf("mov-1")

                    env.nowMs = 95_000L
                    filter.onSnapshots(listOf(movieSnap), ReconcileTrigger.PERIODIC, emptySet())

                    env.nowMs = 100_000L
                    filter.onSnapshots(listOf(liveSnap), ReconcileTrigger.NOTIFICATION, emptySet())
                    // Movie finalized immediately on single poll (no missed-poll lag); LIVE_TV dropped
                    engine.currentSessions().shouldBeEmpty()
                    val afterMovie = env.history.query(HistoryFilter(serverId = DEFAULT_SERVER_ID)).shouldBeRight()
                    afterMovie.totalCount shouldBe 1L
                    afterMovie.items.single().media.ratingKey shouldBe "mov-1"

                    // Switch back LIVE_TV -> MOVIE starts Movie cleanly
                    val movie2 =
                        sampleSnapshot(
                            sessionKey = "client-1",
                            ratingKey = "mov-2",
                            mediaType = MediaType.MOVIE,
                            title = "Arrival",
                        )
                    env.nowMs = 120_000L
                    filter.onSnapshots(listOf(movie2), ReconcileTrigger.NOTIFICATION, emptySet())
                    engine.currentSessions().map { it.media.ratingKey } shouldBe listOf("mov-2")

                    // Simulate crash recovery after flipping ENABLE_LIVE_TV true -> false with a persisted live_tv active_session
                    env.sessions.deleteStaleMissing(DEFAULT_SERVER_ID, emptySet()).shouldBeRight()
                    val user = env.users.findByServer(DEFAULT_SERVER_ID).shouldBeRight().single()
                    env.sessions
                        .upsert(
                            ActiveSessionRecord(
                                serverId = DEFAULT_SERVER_ID,
                                sessionKey = "old-live",
                                sessionId = "old-live-sid",
                                userId = user.id,
                                media =
                                    MediaMetadataRecord(
                                        ratingKey = "ch-old",
                                        mediaType = "live_tv",
                                        title = "Match",
                                        grandparentTitle = "ESPN",
                                        durationMs = 0L,
                                    ),
                                viewOffsetMs = 0L,
                                state = "playing",
                                streamTech = StreamTechRecord("direct_stream"),
                                player = PlayerRecord(playerName = "Apple TV"),
                                startedAtMs = 10_000L,
                                lastSeenAtMs = 200_000L,
                            ),
                        ).shouldBeRight()

                    val restartedEngine = env.createEngine(config = SessionConfig(minPlayDurationSeconds = 60))
                    val restartedFilter = FeatureGatedSessionFilter(delegate = restartedEngine, policy = MediaFeaturePolicy(emptySet()))
                    env.nowMs = 210_000L
                    restartedFilter.onSnapshots(listOf(liveSnap), ReconcileTrigger.PERIODIC, emptySet())
                    restartedEngine.currentSessions().shouldBeEmpty()
                    env.sessions.findAll().shouldBeRight().shouldBeEmpty()
                    env.history.query(HistoryFilter(serverId = DEFAULT_SERVER_ID)).shouldBeRight().totalCount shouldBe 2L
                }
            }
        }

        test("WebSocket fast-path 0L tick preserves positive EPG viewOffsetMs for live_tv while allowing movie seek to 0L") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val engine = env.createEngine()

                    env.nowMs = 10_000L
                    engine
                        .reconcile(
                            listOf(
                                sampleSnapshot(
                                    sessionKey = "live-ws",
                                    ratingKey = "epg-1",
                                    mediaType = MediaType.LIVE_TV,
                                    title = "Evening News",
                                    grandparentTitle = "ABC",
                                    durationMs = 3_600_000L,
                                    viewOffsetMs = 900_000L,
                                ),
                                sampleSnapshot(
                                    sessionKey = "mov-ws",
                                    ratingKey = "mov-1",
                                    mediaType = MediaType.MOVIE,
                                    title = "Dune",
                                    durationMs = 7_200_000L,
                                    viewOffsetMs = 500_000L,
                                ),
                            ),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()

                    env.nowMs = 15_000L
                    engine
                        .tryApplyPlayingEvent(
                            MediaServerEvent.PlayingEvent(
                                sessionKey = "live-ws",
                                ratingKey = "epg-1",
                                state = PlaybackState.PLAYING,
                                viewOffsetMs = 0L,
                            ),
                        ) shouldBe true
                    engine.currentSessions().single { it.sessionKey == "live-ws" }.viewOffsetMs shouldBe 900_000L

                    // Positive viewOffsetMs still advances live_tv progress
                    env.nowMs = 20_000L
                    engine
                        .tryApplyPlayingEvent(
                            MediaServerEvent.PlayingEvent(
                                sessionKey = "live-ws",
                                ratingKey = "epg-1",
                                state = PlaybackState.PLAYING,
                                viewOffsetMs = 910_000L,
                            ),
                        ) shouldBe true
                    engine.currentSessions().single { it.sessionKey == "live-ws" }.viewOffsetMs shouldBe 910_000L

                    // VOD movie seeking back to 0L updates to 0L as expected
                    env.nowMs = 25_000L
                    engine
                        .tryApplyPlayingEvent(
                            MediaServerEvent.PlayingEvent(
                                sessionKey = "mov-ws",
                                ratingKey = "mov-1",
                                state = PlaybackState.PLAYING,
                                viewOffsetMs = 0L,
                            ),
                        ) shouldBe true
                    engine.currentSessions().single { it.sessionKey == "mov-ws" }.viewOffsetMs shouldBe 0L
                }
            }
        }

        test("purges persisted disallowed track/live_tv active_sessions on restart without finalizing history or emitting webhooks") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    val user =
                        env.users
                            .upsert(
                                UserRecord(
                                    id = "u-1",
                                    serverId = DEFAULT_SERVER_ID,
                                    externalUserId = "ext-1",
                                    username = "alice",
                                    createdAtMs = 1_000L,
                                    updatedAtMs = 1_000L,
                                ),
                            ).shouldBeRight()

                    suspend fun seedPersisted(
                        sessionKey: String,
                        ratingKey: String,
                        mediaType: String,
                    ) {
                        env.sessions
                            .upsert(
                                ActiveSessionRecord(
                                    serverId = DEFAULT_SERVER_ID,
                                    sessionKey = sessionKey,
                                    sessionId = sessionKey,
                                    userId = user.id,
                                    media =
                                        MediaMetadataRecord(
                                            ratingKey = ratingKey,
                                            mediaType = mediaType,
                                            title = "Item $ratingKey",
                                            durationMs = 300_000L,
                                        ),
                                    viewOffsetMs = 180_000L,
                                    state = "playing",
                                    streamTech = StreamTechRecord("direct_play"),
                                    player = PlayerRecord(playerName = "Web"),
                                    startedAtMs = 10_000L,
                                    lastSeenAtMs = 200_000L,
                                ),
                            ).shouldBeRight()
                    }

                    // 1) Direct reconcile purges disallowed track & live_tv rows while finalizing allowed movie
                    seedPersisted("s-trk", "trk-1", "track")
                    seedPersisted("s-live", "ch-1", "live_tv")
                    seedPersisted("s-mov", "mov-1", "movie")

                    val engine1 =
                        env.createEngine(
                            config = SessionConfig(minPlayDurationSeconds = 60),
                            featurePolicy = MediaFeaturePolicy(emptySet()),
                        )
                    env.nowMs = 210_000L
                    val events1 = engine1.reconcile(emptyList(), ReconcileTrigger.PERIODIC).shouldBeRight()
                    events1 shouldHaveSize 1
                    events1.single().shouldBeInstanceOf<SessionEvent.SessionStopped>().key.ratingKey shouldBe "mov-1"
                    env.sessions.findAll().shouldBeRight().shouldBeEmpty()
                    env.history.query(HistoryFilter(serverId = DEFAULT_SERVER_ID)).shouldBeRight().items.map { it.media.ratingKey } shouldBe
                        listOf("mov-1")

                    // 2) recoverFromPersistence omits disallowed rows in memory without writing; next reconcile purges DB
                    seedPersisted("s-trk-2", "trk-2", "track")
                    val engine2 =
                        env.createEngine(
                            config = SessionConfig(minPlayDurationSeconds = 60),
                            featurePolicy = MediaFeaturePolicy(emptySet()),
                        )
                    engine2.recoverFromPersistence().shouldBeRight()
                    engine2.currentSessions().shouldBeEmpty()
                    env.sessions.findAll().shouldBeRight() shouldHaveSize 1
                    engine2.reconcile(emptyList(), ReconcileTrigger.PERIODIC).shouldBeRight().shouldBeEmpty()
                    env.sessions.findAll().shouldBeRight().shouldBeEmpty()
                    env.history.query(HistoryFilter(serverId = DEFAULT_SERVER_ID)).shouldBeRight().totalCount shouldBe 1L

                    // 3) closeAllSessionsForServer deletes stale disallowed rows without history or webhooks
                    seedPersisted("s-live-3", "ch-3", "live_tv")
                    val engine3 =
                        env.createEngine(
                            config = SessionConfig(minPlayDurationSeconds = 60),
                            featurePolicy = MediaFeaturePolicy(emptySet()),
                        )
                    engine3.closeAllSessionsForServer(DEFAULT_SERVER_ID).shouldBeRight().shouldBeEmpty()
                    env.sessions.findAll().shouldBeRight().shouldBeEmpty()
                    env.history.query(HistoryFilter(serverId = DEFAULT_SERVER_ID)).shouldBeRight().totalCount shouldBe 1L
                }
            }
        }

        test("R13: new-user creation and reactivation roll back atomically on reconcile failure and use a single clock sample") {
            runTest {
                newEnv().use { env ->
                    env.seedServer()
                    env.users
                        .upsert(
                            UserRecord(
                                id = "u-deactivated",
                                serverId = DEFAULT_SERVER_ID,
                                externalUserId = "ext-deactivated",
                                username = "revoked",
                                deactivatedAtMs = 5_000L,
                                lastSeenAtMs = 4_000L,
                                createdAtMs = 1_000L,
                                updatedAtMs = 5_000L,
                            ),
                        ).shouldBeRight()

                    var failNextBatch = false
                    val flakySessions =
                        object : ActiveSessionRepository by env.sessions {
                            override suspend fun upsertBatch(
                                sessions: List<ActiveSessionRecord>,
                            ): Either<MiruError.PersistenceError, Unit> =
                                if (failNextBatch) {
                                    failNextBatch = false
                                    MiruError.PersistenceError("active_session_upsert_batch", "injected rollback").left()
                                } else {
                                    env.sessions.upsertBatch(sessions)
                                }
                        }

                    val tickingClock = java.util.concurrent.atomic.AtomicLong(100_000L)
                    val engine =
                        SessionStateEngine(
                            serverIdProvider = { DEFAULT_SERVER_ID.right() },
                            userRepository = env.users,
                            activeSessionRepository = flakySessions,
                            playbackHistoryRepository = env.history,
                            clock = { tickingClock.addAndGet(1_000L) },
                            transactionRunner = ExposedTransactionRunner(env.handle),
                        )

                    // Establish recoveredFlag = true so preLookupNewUsersOutsideLock executes on subsequent reconciles
                    engine.reconcile(emptyList(), ReconcileTrigger.PERIODIC).shouldBeRight()

                    // Fail transaction when brand-new user AND deactivated user start sessions -> BOTH user writes roll back!
                    failNextBatch = true
                    val brandNewSnap =
                        sampleSnapshot(sessionKey = "s-brand-new", ratingKey = "rk-new").copy(
                            user = StreamUser(externalId = "ext-brand-new", username = "brandnew"),
                        )
                    val reactivatedSnap =
                        sampleSnapshot(sessionKey = "s-react", ratingKey = "rk-react").copy(
                            user = StreamUser(externalId = "ext-deactivated", username = "revoked"),
                        )
                    engine.reconcile(listOf(brandNewSnap, reactivatedSnap), ReconcileTrigger.PERIODIC).shouldBeLeft()

                    env.users.findByExternalId(DEFAULT_SERVER_ID, "ext-brand-new").shouldBeRight().shouldBeNull()
                    env.users.findByExternalId(DEFAULT_SERVER_ID, "ext-deactivated").shouldBeRight().shouldNotBeNull().let { u ->
                        u.deactivatedAtMs shouldBe 5_000L
                        u.lastSeenAtMs shouldBe 4_000L
                    }

                    // Succeeding reconcile samples clock() once so users.last_seen_at_ms == active_sessions.started_at_ms
                    val events =
                        engine.reconcile(listOf(brandNewSnap, reactivatedSnap), ReconcileTrigger.PERIODIC).shouldBeRight()
                    val startedBySession =
                        events.filterIsInstance<SessionEvent.SessionStarted>().associateBy { it.key.sessionKey }
                    val newStartedAt = startedBySession.getValue("s-brand-new").session.startedAtMs
                    val reactStartedAt = startedBySession.getValue("s-react").session.startedAtMs
                    newStartedAt shouldBe reactStartedAt

                    val persistedNew = env.users.findByExternalId(DEFAULT_SERVER_ID, "ext-brand-new").shouldBeRight().shouldNotBeNull()
                    persistedNew.lastSeenAtMs shouldBe newStartedAt
                    val persistedReact = env.users.findByExternalId(DEFAULT_SERVER_ID, "ext-deactivated").shouldBeRight().shouldNotBeNull()
                    persistedReact.deactivatedAtMs.shouldBeNull()
                    persistedReact.lastSeenAtMs shouldBe reactStartedAt
                }
            }
        }
    })
