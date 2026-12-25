@file:OptIn(ExperimentalCoroutinesApi::class)

package app.hononeko.miru.adapter.plex

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaServerNotificationSource
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.OpenedServerConnection
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.runtime.ServerInstanceRuntime
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.runtime.ServerReachabilityTracker
import app.hononeko.miru.adapter.ServerRuntimeOptions
import app.hononeko.miru.adapter.StaticServerConfig
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.ServerStatusFrames
import app.hononeko.miru.http.ServerStatusSnapshot
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.session.ActiveSessionsSink
import app.hononeko.miru.session.ReconcileTrigger
import app.hononeko.miru.session.SessionEvent
import app.hononeko.miru.session.SessionReconciler
import app.hononeko.miru.session.SessionStateEngine
import app.hononeko.miru.webhook.ServerHealthWebhookSource
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val resilienceMovieSnapshot =
    ActiveStreamSnapshot(
        sessionId = "plex-sess-1",
        sessionKey = "23",
        state = PlaybackState.PLAYING,
        viewOffsetMs = 10_000L,
        media = StreamMedia(ratingKey = "12345", mediaType = MediaType.MOVIE, title = "Spirited Away", durationMs = 7_500_000L),
        user = StreamUser(externalId = "1", username = "owner"),
        player = StreamPlayer(machineIdentifier = "player-1", product = "Plex Web", location = StreamLocation.WAN, isLocal = false),
        technical = StreamTechnicalInfo(decision = StreamDecision.DIRECT_PLAY),
    )

private fun resiliencePlexPlayingFrame(
    sessionKey: String = "23",
    ratingKey: String = "12345",
    state: String = "playing",
    viewOffsetMs: Long = 10_000L,
): String =
    """
    {
      "NotificationContainer": {
        "type": "playing",
        "size": 1,
        "PlaySessionStateNotification": [
          {
            "sessionKey": "$sessionKey",
            "clientIdentifier": "player-1",
            "ratingKey": "$ratingKey",
            "state": "$state",
            "viewOffset": $viewOffsetMs
          }
        ]
      }
    }
    """.trimIndent()

private fun parseResiliencePlayingEvents(frame: String): List<MediaServerEvent.PlayingEvent> =
    PlexNotificationParser
        .parse(frame)
        .shouldBeRight()
        .filterIsInstance<MediaServerEvent.PlayingEvent>()

private class VirtualTimeResilienceAdapter(
    private val clock: () -> Long,
) : MediaServerAdapter {
    val events = MutableSharedFlow<MediaServerEvent>(extraBufferCapacity = 64)
    val fetchStarts = mutableListOf<Long>()
    var fetchDelay: Duration = Duration.ZERO
    var response: (call: Int) -> Either<MiruError, List<ActiveStreamSnapshot>> = { listOf(resilienceMovieSnapshot).right() }

    override val serverType: String = "plex"

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> {
        fetchStarts += clock()
        delay(fetchDelay)
        return response(fetchStarts.size)
    }

    override fun events(): Flow<MediaServerEvent> = events

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        ServerIdentity(machineIdentifier = "plex-mid-357", friendlyName = "Remote Plex 1", version = "1.41").right()

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = emptyList<MediaUser>().right()

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> = emptyList<LibrarySectionInfo>().right()

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = 0.right()

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> = LibraryItemsPage(totalSize = 0, offset = start, items = emptyList()).right()

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> = error("unused")

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = error("unused")

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> = Unit.right()
}

private fun createInMemorySessionEngine(clock: () -> Long): SessionStateEngine {
    val users = linkedMapOf<Pair<String, String>, UserRecord>()
    val active = linkedMapOf<ActiveSessionKey, ActiveSessionRecord>()
    val userRepo =
        mockk<UserRepository> {
            coEvery { findByServer(any()) } answers {
                val serverId = firstArg<String>()
                users.values.filter { user -> user.serverId == serverId }.right()
            }
            coEvery { findByExternalId(any(), any()) } answers {
                users[firstArg<String>() to secondArg<String>()].right()
            }
            coEvery { upsert(any()) } answers {
                val rec = firstArg<UserRecord>()
                users[rec.serverId to rec.externalUserId] = rec
                rec.right()
            }
            coEvery { updateLastSeen(any(), any(), any()) } returns true.right()
        }
    val activeRepo =
        mockk<ActiveSessionRepository> {
            coEvery { findByServer(any()) } answers {
                val serverId = firstArg<String>()
                active.values.filter { session -> session.serverId == serverId }.right()
            }
            coEvery { upsert(any()) } answers {
                val rec = firstArg<ActiveSessionRecord>()
                active[rec.key] = rec
                Unit.right()
            }
            coEvery { upsertBatch(any()) } answers {
                val recs = firstArg<List<ActiveSessionRecord>>()
                recs.forEach { session -> active[session.key] = session }
                Unit.right()
            }
            coEvery { deleteByKey(any()) } answers {
                (active.remove(firstArg<ActiveSessionKey>()) != null).right()
            }
        }
    val historyRepo = mockk<PlaybackHistoryRepository>(relaxed = true)
    return SessionStateEngine(
        serverIdProvider = { "srv-plex-1".right() },
        userRepository = userRepo,
        activeSessionRepository = activeRepo,
        playbackHistoryRepository = historyRepo,
        config = SessionConfig(),
        clock = clock,
    )
}

private class ResilienceNotificationSource : MediaServerNotificationSource {
    val mutableEvents =
        MutableSharedFlow<MediaServerEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val mutableReconnected =
        MutableSharedFlow<Unit>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val mutableState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val wakeUpCount = AtomicInteger(0)

    override val events: SharedFlow<MediaServerEvent> = mutableEvents.asSharedFlow()
    override val reconnected: Flow<Unit> = mutableReconnected.asSharedFlow()
    override val connectionState: StateFlow<ConnectionState> = mutableState.asStateFlow()

    override fun wakeUp() {
        wakeUpCount.incrementAndGet()
    }

    override fun start(): Job {
        mutableState.value = ConnectionState.Connected
        return Job().apply { complete() }
    }

    override suspend fun stop() {
        mutableState.value = ConnectionState.Stopped
    }
}

private class ResiliencePlexAdapter(
    private val eventSource: Flow<MediaServerEvent>,
    private val sessionsHandler: suspend (call: Int) -> Either<MiruError, List<ActiveStreamSnapshot>>,
) : MediaServerAdapter {
    val fetchCount = AtomicInteger(0)

    override val serverType: String = "plex"

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        ServerIdentity(machineIdentifier = "plex-mid-357", friendlyName = "Remote Plex 1", version = "1.41").right()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        sessionsHandler(fetchCount.incrementAndGet())

    override fun events(): Flow<MediaServerEvent> = eventSource

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = emptyList<MediaUser>().right()

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> = emptyList<LibrarySectionInfo>().right()

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = 0.right()

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> = LibraryItemsPage(totalSize = 0, offset = start, items = emptyList()).right()

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> = error("unused")

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = error("unused")

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> = Unit.right()
}

private class ResiliencePlexProvider(
    val notificationSource: ResilienceNotificationSource,
    val sessionsResponse: AtomicReference<suspend (call: Int) -> Either<MiruError, List<ActiveStreamSnapshot>>>,
) : MediaServerProvider {
    override val serverType: String = "plex"
    override val displayName: String = "Plex"

    val lastAdapter = AtomicReference<ResiliencePlexAdapter?>(null)

    override fun openConnection(
        config: ServerInstanceConnectionConfig,
        pipelineScope: CoroutineScope,
    ): OpenedServerConnection {
        val adapter =
            ResiliencePlexAdapter(
                eventSource = notificationSource.events,
                sessionsHandler = { call -> sessionsResponse.get().invoke(call) },
            )
        lastAdapter.set(adapter)
        return OpenedServerConnection(
            adapter = adapter,
            notificationSource = notificationSource,
        )
    }
}

class PlexReconcileResilienceTest :
    FunSpec({
        test("fast path applies Plex playing progress and buffering updates in-place without extra /status/sessions fetches") {
            runTest {
                val clock = { 100_000L + testScheduler.currentTime }
                val adapter = VirtualTimeResilienceAdapter(clock)
                val engine = createInMemorySessionEngine(clock)
                val emittedEvents = mutableListOf<SessionEvent>()
                val collectorJob = backgroundScope.launch { engine.sessionEvents.collect { emittedEvents += it } }

                // Use a 120s periodic interval to isolate NOTIFICATION-triggered fetches and the 60s revalidation cap.
                val reconciler =
                    SessionReconciler(
                        adapter = adapter,
                        sink = engine,
                        scope = backgroundScope,
                        interval = 120.seconds,
                    )

                reconciler.start()
                runCurrent()
                // Initial PERIODIC fetch at t=0 discovers the active session.
                adapter.fetchStarts shouldContainExactly listOf(100_000L)

                // Over the next 49s: 9 playing progress ticks + 2 buffering/playing stall transitions.
                // All of these should hit the fast path with ZERO /status/sessions fetches.
                for (tick in 1..9) {
                    advanceTimeBy(5.seconds)
                    parseResiliencePlayingEvents(
                        resiliencePlexPlayingFrame(state = "playing", viewOffsetMs = (tick + 2) * 5_000L),
                    ).forEach { adapter.events.emit(it) }
                    runCurrent()
                }
                advanceTimeBy(2.seconds)
                parseResiliencePlayingEvents(resiliencePlexPlayingFrame(state = "buffering", viewOffsetMs = 55_000L))
                    .forEach { adapter.events.emit(it) }
                runCurrent()
                advanceTimeBy(2.seconds)
                parseResiliencePlayingEvents(resiliencePlexPlayingFrame(state = "playing", viewOffsetMs = 56_000L))
                    .forEach { adapter.events.emit(it) }
                advanceTimeBy(600.milliseconds)
                runCurrent()

                assertSoftly {
                    // Still only the initial fetch at t=0!
                    adapter.fetchStarts shouldContainExactly listOf(100_000L)
                    val live = engine.currentSessions().single()
                    live.state shouldBe "playing"
                    live.viewOffsetMs shouldBe 56_000L
                    emittedEvents.filterIsInstance<SessionEvent.SessionUpdated>().size shouldBeGreaterThanOrEqual 11
                }

                // Once 60s have elapsed since lastFullReconcileAtMs, the next playing tick triggers a revalidation fetch.
                advanceTimeBy(12.seconds)
                parseResiliencePlayingEvents(resiliencePlexPlayingFrame(state = "playing", viewOffsetMs = 68_000L))
                    .forEach { adapter.events.emit(it) }
                advanceTimeBy(600.milliseconds)
                runCurrent()
                adapter.fetchStarts shouldHaveSize 2

                // Real state changes (playing -> paused) bypass fast path immediately.
                advanceTimeBy(2.seconds)
                parseResiliencePlayingEvents(resiliencePlexPlayingFrame(state = "paused", viewOffsetMs = 70_000L))
                    .forEach { adapter.events.emit(it) }
                advanceTimeBy(600.milliseconds)
                runCurrent()
                adapter.fetchStarts shouldHaveSize 3

                // Different ratingKey on the same sessionKey also triggers a full fetch.
                advanceTimeBy(2.seconds)
                parseResiliencePlayingEvents(resiliencePlexPlayingFrame(ratingKey = "99999", state = "playing", viewOffsetMs = 1_000L))
                    .forEach { adapter.events.emit(it) }
                advanceTimeBy(600.milliseconds)
                runCurrent()
                adapter.fetchStarts shouldHaveSize 4

                // Unknown sessionKey triggers a full fetch.
                advanceTimeBy(2.seconds)
                parseResiliencePlayingEvents(resiliencePlexPlayingFrame(sessionKey = "99", state = "playing", viewOffsetMs = 1_000L))
                    .forEach { adapter.events.emit(it) }
                advanceTimeBy(600.milliseconds)
                runCurrent()
                adapter.fetchStarts shouldHaveSize 5

                collectorJob.cancel()
            }
        }

        test("fast path persists active_sessions progress to SQLite once activeSessionPersistThrottleMs elapses") {
            val tempDir = Files.createTempDirectory("miru-fast-path-db-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(tempDir.resolve("test.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = "srv-plex-1",
                        name = "Remote Plex 1",
                        serverType = "plex",
                        machineId = "plex-mid-357",
                        baseUrl = "https://plex-1.example",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            val activeRepo = ExposedActiveSessionRepository(handle)
            var nowMs = 100_000L
            val engine =
                SessionStateEngine(
                    serverIdProvider = { "srv-plex-1".right() },
                    userRepository = ExposedUserRepository(handle),
                    activeSessionRepository = activeRepo,
                    playbackHistoryRepository = ExposedPlaybackHistoryRepository(handle),
                    config = SessionConfig(),
                    clock = { nowMs },
                    transactionRunner = ExposedTransactionRunner(handle),
                )

            try {
                engine.reconcile(listOf(resilienceMovieSnapshot), ReconcileTrigger.PERIODIC).shouldBeRight()

                // 3s later: in-memory only (under 10s persist throttle).
                nowMs += 3_000L
                engine.tryApplyPlayingEvent(
                    MediaServerEvent.PlayingEvent(
                        sessionKey = "23",
                        ratingKey = "12345",
                        state = PlaybackState.PLAYING,
                        viewOffsetMs = 13_000L,
                    ),
                ).shouldBeTrue()
                engine.currentSessions().single().viewOffsetMs shouldBe 13_000L
                activeRepo.findByServer("srv-plex-1").shouldBeRight().single().viewOffsetMs shouldBe 10_000L

                // 12s after start: persist throttle elapsed -> SQLite row is updated too.
                nowMs += 9_000L
                engine.tryApplyPlayingEvent(
                    MediaServerEvent.PlayingEvent(
                        sessionKey = "23",
                        ratingKey = "12345",
                        state = PlaybackState.BUFFERING,
                        viewOffsetMs = 22_000L,
                    ),
                ).shouldBeTrue()
                val persisted = activeRepo.findByServer("srv-plex-1").shouldBeRight().single()
                assertSoftly(persisted) {
                    state shouldBe "buffering"
                    viewOffsetMs shouldBe 22_000L
                }
            } finally {
                handle.close()
                tempDir.toFile().deleteRecursively()
            }
        }

        test("slow 15s /status/sessions timeouts back off exponentially instead of looping back-to-back at +0ms") {
            runTest {
                val clock = { testScheduler.currentTime }
                val adapter = VirtualTimeResilienceAdapter(clock)
                adapter.fetchDelay = 15.seconds
                adapter.response = {
                    MiruError
                        .UpstreamUnavailable(
                            provider = "plex",
                            message =
                                "Plex request failed during fetch active sessions: Request timeout has expired " +
                                    "[url=https://plex-1.example/status/sessions, request_timeout=15000 ms]",
                        ).left()
                }

                val reconciler =
                    SessionReconciler(
                        adapter = adapter,
                        sink = ActiveSessionsSink { _, _, _ -> },
                        scope = backgroundScope,
                        interval = 20.seconds,
                    )

                reconciler.start()
                runCurrent()

                // Emit continuous WS notifications every 5s over 80s while every /status/sessions call times out at 15s.
                repeat(16) { step ->
                    advanceTimeBy(5.seconds)
                    parseResiliencePlayingEvents(resiliencePlexPlayingFrame(state = "playing", viewOffsetMs = (step + 1) * 5_000L))
                        .forEach { adapter.events.emit(it) }
                    runCurrent()
                }

                // Fetch #1: 0..15s (fails -> drains stale trigger + 5s cooldown -> 20s)
                // Fetch #2: 20..35s (fails -> drains stale trigger + 10s cooldown -> 45s)
                // Fetch #3: 45..60s (fails -> drains stale trigger + 20s cooldown -> 80s)
                // Strictly doubling gaps after each 15s timeout (never 0ms!).
                val gapsAfterTimeoutMs =
                    adapter.fetchStarts.zipWithNext { prevStart, nextStart -> nextStart - (prevStart + 15_000L) }
                assertSoftly {
                    adapter.fetchStarts shouldContainExactly listOf(0L, 20_000L, 45_000L, 80_000L)
                    gapsAfterTimeoutMs shouldContainExactly listOf(5_000L, 10_000L, 20_000L)
                }

                // Once upstream recovers, consecutive failure backoff resets immediately.
                adapter.fetchDelay = Duration.ZERO
                adapter.response = { listOf(resilienceMovieSnapshot).right() }
                advanceTimeBy(20.seconds)
                runCurrent()
                val countAfterRecovery = adapter.fetchStarts.size
                advanceTimeBy(20.seconds)
                runCurrent()
                adapter.fetchStarts.size shouldBe countAfterRecovery + 1
            }
        }

        test("ServerReachabilityTracker enforces failure threshold and 60s hysteresis while keeping auth and live checks immediate") {
            val tracker = ServerReachabilityTracker(failureThreshold = 3, failureWindowMs = 60_000L)
            val timeoutErr = MiruError.UpstreamUnavailable("plex", "Request timeout has expired").left()
            val authErr = MiruError.UpstreamAuthError("plex", "Unauthorized").left()

            // Initial failure when never succeeded -> immediately offline.
            val bootFail = tracker.recordReconcileOutcome(timeoutErr, nowMs = 1_000L, serverId = "s1")
            bootFail.effectiveSignal.reachable.shouldBeFalse()

            // Recovery -> immediately online.
            val recovered = tracker.recordReconcileOutcome(Unit.right(), nowMs = 2_000L, serverId = "s1")
            assertSoftly {
                recovered.previousReachable shouldBe false
                recovered.effectiveSignal.reachable.shouldBeTrue()
                recovered.recoveredFromFailure.shouldBeTrue()
            }

            // Failures #1 and #2 within 60s window keep reachable = true.
            val fail1 = tracker.recordReconcileOutcome(timeoutErr, nowMs = 10_000L, serverId = "s1")
            val fail2 = tracker.recordReconcileOutcome(timeoutErr, nowMs = 25_000L, serverId = "s1")
            assertSoftly {
                fail1.effectiveSignal.reachable.shouldBeTrue()
                fail2.effectiveSignal.reachable.shouldBeTrue()
                tracker.hasPendingFailuresOrOffline().shouldBeTrue()
            }

            // Failure #3 hits threshold -> flips offline.
            val fail3 = tracker.recordReconcileOutcome(timeoutErr, nowMs = 40_000L, serverId = "s1")
            assertSoftly {
                fail3.previousReachable shouldBe true
                fail3.effectiveSignal.reachable.shouldBeFalse()
            }

            // Recover, then verify sustained 60s window triggers offline even on failure #2.
            tracker.recordReconcileOutcome(Unit.right(), nowMs = 50_000L, serverId = "s1")
            tracker.recordReconcileOutcome(timeoutErr, nowMs = 60_000L, serverId = "s1")
                .effectiveSignal.reachable.shouldBeTrue()
            tracker.recordReconcileOutcome(timeoutErr, nowMs = 120_000L, serverId = "s1")
                .effectiveSignal.reachable.shouldBeFalse()

            // Auth errors always mark offline immediately regardless of hysteresis.
            tracker.recordReconcileOutcome(Unit.right(), nowMs = 130_000L, serverId = "s1")
            tracker.recordReconcileOutcome(authErr, nowMs = 131_000L, serverId = "s1")
                .effectiveSignal.reachable.shouldBeFalse()

            // Explicit live admin health check updates immediately.
            tracker.recordLiveHealthCheck(
                ServerIdentity("m1", "Plex", "1.41").right(),
                nowMs = 132_000L,
                serverId = "s1",
            ).effectiveSignal.reachable.shouldBeTrue()
            tracker.recordLiveHealthCheck(timeoutErr, nowMs = 133_000L, serverId = "s1")
                .effectiveSignal.reachable.shouldBeFalse()

            shouldThrow<IllegalArgumentException> { ServerReachabilityTracker(failureThreshold = 0) }
            shouldThrow<IllegalArgumentException> { ServerReachabilityTracker(failureWindowMs = -1L) }
        }

        test("single /status/sessions timeout does NOT flip public API or SSE offline while subsequent recovery clears pending failures") {
            val tempDir = Files.createTempDirectory("miru-hysteresis-runtime-")
            val sseScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(tempDir.resolve("test.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val notificationSource = ResilienceNotificationSource()
            val timeoutError = MiruError.UpstreamUnavailable("plex", "Request timeout has expired")
            val nextResponse =
                AtomicReference<suspend (Int) -> Either<MiruError, List<ActiveStreamSnapshot>>> {
                    listOf(resilienceMovieSnapshot).right()
                }
            val provider = ResiliencePlexProvider(notificationSource, nextResponse)
            val runtime =
                ServerInstanceRuntime(
                    provider = provider,
                    options =
                        ServerRuntimeOptions(
                            pollIntervalSeconds = 60,
                            websocketEnabled = true,
                            staticConfig =
                                StaticServerConfig(
                                    baseUrl = "https://plex-1.example",
                                    secret = "plex-secret-357",
                                    name = "Remote Plex 1",
                                    envKey = "PLEX1",
                                ),
                        ),
                    databaseHandle = handle,
                    sessionConfig = SessionConfig(),
                    mediaServerRepository = serverRepo,
                )
            val registry = MediaServerRegistry(runtimes = listOf(runtime), mediaServerRepository = serverRepo)
            val statusService = MediaServerStatusService(mediaServerRegistry = registry, mediaServerRepository = serverRepo)
            val statusFrames = ServerStatusFrames(registry, statusService, sseScope)

            val rawHealthSignals = CopyOnWriteArrayList<Boolean>()
            val webhookEvents = CopyOnWriteArrayList<WebhookEvent>()
            val webhookSource = ServerHealthWebhookSource(WebhookEmitter { event -> webhookEvents.add(event) })
            val webhookJob =
                sseScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    runtime.reconcileHealth.collect { signal ->
                        rawHealthSignals += signal.reachable
                        webhookSource.onHealthSignal(signal)
                    }
                }
            val sseSnapshots = CopyOnWriteArrayList<ServerStatusSnapshot>()
            val sseJob =
                sseScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    statusFrames.snapshots.collect { snapshot -> sseSnapshots += snapshot }
                }

            try {
                registry.start()

                // Wait for the initial reconcile to succeed (not just the WS-connected fallback) and for
                // reconciler listeners to subscribe before injecting a transient failure.
                eventually(5.seconds) {
                    val server = statusService.listPublicServers().servers.singleOrNull().shouldNotBeNull()
                    server.reachable.shouldBeTrue()
                    server.websocketState shouldBe "CONNECTED"
                    runtime.lastReconcileHealth().shouldNotBeNull().reachable.shouldBeTrue()
                    rawHealthSignals.count { it } shouldBeGreaterThanOrEqual 1
                    runtime.websocketConnected.value.shouldBeTrue()
                    notificationSource.mutableEvents.subscriptionCount.value shouldBeGreaterThanOrEqual 2
                    notificationSource.mutableReconnected.subscriptionCount.value shouldBeGreaterThanOrEqual 2
                }

                // Trigger 1 transient reconcile failure via a state change (playing -> paused bypasses fast path).
                nextResponse.set { timeoutError.left() }
                parseResiliencePlayingEvents(resiliencePlexPlayingFrame(state = "paused", viewOffsetMs = 15_000L))
                    .forEach { notificationSource.mutableEvents.tryEmit(it) }

                eventually(5.seconds) {
                    rawHealthSignals.count { !it } shouldBe 1
                }
                delay(150.milliseconds)

                // Public API and SSE MUST remain reachable = true after a single transient timeout!
                assertSoftly {
                    statusService.listPublicServers().servers.single().reachable.shouldBeTrue()
                    runtime.lastReconcileHealth().shouldNotBeNull().reachable.shouldBeTrue()
                    sseSnapshots.none { snap -> snap.servers.singleOrNull()?.reachable == false }.shouldBeTrue()
                    webhookEvents.shouldBeEmpty()
                }

                // Subsequent success clears the failure counter without ever flapping offline.
                nextResponse.set { listOf(resilienceMovieSnapshot).right() }
                notificationSource.mutableReconnected.tryEmit(Unit)
                eventually(10.seconds) {
                    rawHealthSignals.count { it } shouldBeGreaterThanOrEqual 2
                }
                statusService.listPublicServers().servers.single().reachable.shouldBeTrue()
            } finally {
                sseJob.cancel()
                webhookJob.cancel()
                sseScope.cancel()
                statusService.close()
                registry.stop()
                handle.close()
                tempDir.toFile().deleteRecursively()
            }
        }

        test("Plex and Jellyfin providers apply configured requestTimeoutSeconds to their HTTP clients") {
            var plexObservedTimeoutMs: Long? = null
            val plexEngine =
                MockEngine { request ->
                    plexObservedTimeoutMs = request.getCapabilityOrNull(HttpTimeoutCapability)?.requestTimeoutMillis
                    respond(
                        content = PlexFixtures.emptySessionsJson,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            val plexScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val plexConn =
                PlexMediaServerProvider(httpClientEngineFactory = { plexEngine }).openConnection(
                    config =
                        ServerInstanceConnectionConfig(
                            baseUrl = "https://plex-1.example",
                            secret = "tok",
                            pollIntervalSeconds = 20,
                            websocketEnabled = false,
                            requestTimeoutSeconds = 45,
                        ),
                    pipelineScope = plexScope,
                )

            var jfObservedTimeoutMs: Long? = null
            val jfEngine =
                MockEngine { request ->
                    jfObservedTimeoutMs = request.getCapabilityOrNull(HttpTimeoutCapability)?.requestTimeoutMillis
                    respond(
                        content = "[]",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            val jfScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val jfConn =
                JellyfinMediaServerProvider(httpClientEngineFactory = { jfEngine }).openConnection(
                    config =
                        ServerInstanceConnectionConfig(
                            baseUrl = "https://jf-1.example",
                            secret = "api-key",
                            pollIntervalSeconds = 20,
                            websocketEnabled = false,
                            requestTimeoutSeconds = 60,
                        ),
                    pipelineScope = jfScope,
                )

            try {
                plexConn.adapter.fetchActiveSessions().shouldBeRight()
                jfConn.adapter.fetchActiveSessions().shouldBeRight()
                assertSoftly {
                    plexObservedTimeoutMs shouldBe 45_000L
                    jfObservedTimeoutMs shouldBe 60_000L
                }
            } finally {
                plexConn.onClose()
                jfConn.onClose()
                plexScope.cancel()
                jfScope.cancel()
            }
        }
    })
