@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.hononeko.miru.adapter.runtime

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.FullMediaServerAdapter
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaServerNotificationSource
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.OpenedServerConnection
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.RealtimeEventSource
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.ServerRuntimeOptions
import app.hononeko.miru.adapter.StaticServerConfig
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.adapter.UserRosterCapability
import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.library.collector.DirtySectionTracker
import app.hononeko.miru.library.collector.LibraryStatsCollector
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.session.ActiveSessionsSink
import app.hononeko.miru.session.ReconcileTrigger
import app.hononeko.miru.session.SessionReconciler
import app.hononeko.miru.session.SessionStateEngine
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private class ToggleableNotificationSource : MediaServerNotificationSource {
    val mutableEvents = MutableSharedFlow<MediaServerEvent>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val mutableReconnected = MutableSharedFlow<Unit>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val mutableState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)

    override val events: SharedFlow<MediaServerEvent> = mutableEvents.asSharedFlow()
    override val reconnected: Flow<Unit> = mutableReconnected.asSharedFlow()
    override val connectionState: StateFlow<ConnectionState> = mutableState.asStateFlow()

    override fun wakeUp() = Unit

    override fun start(): Job {
        mutableState.value = ConnectionState.Connected
        return Job().apply { complete() }
    }

    override suspend fun stop() {
        mutableState.value = ConnectionState.Stopped
    }
}

private class DynamicRealtimeAdapter(
    private val realtimeEnabled: Boolean,
    private val source: MediaServerNotificationSource?,
) : MediaServerAdapter,
    LibraryCatalogCapability,
    UserRosterCapability {
    override val serverType: String = "navidrome"
    override val capabilities: MediaServerCapabilities =
        MediaServerCapabilities(
            supportsLibraries = true,
            supportsLibraryAccess = false,
            supportsUserRoster = true,
            supportsTermination = false,
            supportsRealtime = realtimeEnabled,
            supportedMediaTypes = MediaServerCapabilities.MUSIC_MEDIA_TYPES,
        )

    override val realtimeEvents: RealtimeEventSource? =
        if (realtimeEnabled && source != null) RealtimeEventSource { source.events } else null

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        ServerIdentity("nd-flip-1", "Flip Navidrome", "0.55.2").right()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        emptyList<ActiveStreamSnapshot>().right()

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = MiruError.NotFound("Artwork", path).left()

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null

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
    ): Either<MiruError, LibraryItemsPage> = LibraryItemsPage(0, start, emptyList()).right()

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = emptyList<MediaUser>().right()
}

private fun sampleSnapshot(
    sessionKey: String = "s-1",
    ratingKey: String = "rk-1",
    viewOffsetMs: Long = 10_000L,
    state: PlaybackState = PlaybackState.PLAYING,
    user: StreamUser = StreamUser("u-1", "alice"),
    sectionKey: String? = "sec-1",
): ActiveStreamSnapshot =
    ActiveStreamSnapshot(
        sessionId = "sid-$sessionKey",
        sessionKey = sessionKey,
        state = state,
        viewOffsetMs = viewOffsetMs,
        media =
            StreamMedia(
                ratingKey = ratingKey,
                mediaType = MediaType.MOVIE,
                title = "Dune",
                durationMs = 600_000L,
                librarySectionId = sectionKey,
            ),
        user = user,
        player = StreamPlayer(machineIdentifier = "p-1", product = "Web", location = StreamLocation.LAN, isLocal = true),
        technical = StreamTechnicalInfo(decision = StreamDecision.DIRECT_PLAY),
    )

class RealtimeAndSessionDecompositionTest :
    FunSpec({
        test("ServerInstanceRuntime.stop() drains library and user sync workers BEFORE closing adapter/HTTP client") {
            val events = CopyOnWriteArrayList<String>()
            val syncEntered = CompletableDeferred<Unit>()
            val releaseSync = CompletableDeferred<Unit>()
            val userSyncEntered = CompletableDeferred<Unit>()
            val releaseUserSync = CompletableDeferred<Unit>()

            val adapter =
                object : MediaServerAdapter, LibraryCatalogCapability, UserRosterCapability {
                    override val serverType: String = "plex"

                    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
                        ServerIdentity("mid-drain", "Drain Plex", "1.41").right()

                    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
                        emptyList<ActiveStreamSnapshot>().right()

                    override suspend fun fetchArtwork(
                        path: String,
                        width: Int?,
                        height: Int?,
                    ): Either<MiruError, ArtworkData> = MiruError.NotFound("Artwork", path).left()

                    override fun mediaArtworkPath(
                        ratingKey: String,
                        isBackdrop: Boolean,
                    ): String? = null

                    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> {
                        syncEntered.complete(Unit)
                        try {
                            releaseSync.await()
                        } finally {
                            events += "collector_stopped"
                        }
                        return emptyList<LibrarySectionInfo>().right()
                    }

                    override suspend fun fetchLibraryCount(
                        sectionKey: String,
                        itemType: LibraryItemType?,
                    ): Either<MiruError, Int> = 0.right()

                    override suspend fun fetchLibraryItems(
                        sectionKey: String,
                        start: Int,
                        size: Int,
                        itemType: LibraryItemType?,
                    ): Either<MiruError, LibraryItemsPage> = LibraryItemsPage(0, start, emptyList()).right()

                    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> {
                        userSyncEntered.complete(Unit)
                        try {
                            releaseUserSync.await()
                        } finally {
                            events += "user_sync_stopped"
                        }
                        return emptyList<MediaUser>().right()
                    }
                }

            val provider =
                object : MediaServerProvider {
                    override val serverType: String = "plex"
                    override val displayName: String = "Plex"

                    override fun openConnection(
                        config: ServerInstanceConnectionConfig,
                        pipelineScope: CoroutineScope,
                    ): OpenedServerConnection =
                        OpenedServerConnection(
                            adapter = adapter,
                            onClose = { events += "adapter_closed" },
                        )
                }

            val serverRecord =
                MediaServerRecord(
                    id = "srv-drain",
                    name = "Drain Plex",
                    serverType = "plex",
                    machineId = "mid-drain",
                    baseUrl = "http://plex.local:32400",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            val serverRepo =
                mockk<MediaServerRepository>(relaxed = true) {
                    coEvery { findById("srv-drain") } returns serverRecord.right()
                    coEvery { findAll() } returns listOf(serverRecord).right()
                }
            val userRepo = mockk<UserRepository>(relaxed = true)
            val activeRepo =
                mockk<ActiveSessionRepository>(relaxed = true) {
                    coEvery { findByServer(any()) } returns emptyList<ActiveSessionRecord>().right()
                }
            val writeRepo = mockk<PlaybackWriteRepository>(relaxed = true)
            val libRepo =
                mockk<LibraryRepository>(relaxed = true) {
                    coEvery { findSectionsByServerIncludingExcluded(any()) } returns
                        emptyList<app.hononeko.miru.persistence.model.LibrarySectionRecord>().right()
                    coEvery { findSectionKeysNeedingMetadataEnrichment(any()) } returns emptySet<String>().right()
                }

            val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val runtime =
                    ServerInstanceRuntime(
                        provider = provider,
                        options =
                            ServerRuntimeOptions(
                                staticConfig = StaticServerConfig(baseUrl = "http://plex.local:32400", secret = "tok"),
                                websocketEnabled = false,
                                pollIntervalSeconds = 60,
                            ),
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                        activeSessionRepository = activeRepo,
                        playbackHistoryRepository = writeRepo,
                        targetServerId = "srv-drain",
                    )
                val collector =
                    LibraryStatsCollector(
                        adapter = runtime.adapter,
                        serverIdProvider = runtime.serverIdProvider,
                        libraryRepository = libRepo,
                        scope = workerScope,
                        enablePeriodicLoop = false,
                    )
                val userSync =
                    MediaUserSyncService(
                        adapter = runtime.adapter,
                        serverIdProvider = runtime.serverIdProvider,
                        userRepository = userRepo,
                        scope = workerScope,
                    )
                runtime.attachSyncWorkers(libraryStatsCollector = collector, userSyncService = userSync)
                runtime.initialize().shouldBeRight() shouldBe true
                runtime.start()

                withTimeout(5.seconds) {
                    syncEntered.await()
                    userSyncEntered.await()
                }

                // Stopping runtime cancels and joins both sync workers BEFORE invoking onClose()
                runtime.stop()

                events.last() shouldBe "adapter_closed"
                events.indexOf("collector_stopped") shouldBe 0.coerceAtLeast(events.indexOf("collector_stopped"))
                (events.indexOf("collector_stopped") < events.indexOf("adapter_closed")).shouldBeTrue()
                (events.indexOf("user_sync_stopped") < events.indexOf("adapter_closed")).shouldBeTrue()
            } finally {
                releaseSync.complete(Unit)
                releaseUserSync.complete(Unit)
                workerScope.cancel()
            }
        }

        test(
            "MediaServerRegistry dynamically handles false->true and true->false realtime capability flips " +
                "and caches topology/summaries",
        ) {
            val realtimeFlag = AtomicBoolean(false)
            val source = ToggleableNotificationSource()
            val provider =
                object : MediaServerProvider {
                    override val serverType: String = "navidrome"
                    override val displayName: String = "Navidrome"
                    override val capabilities: MediaServerCapabilities =
                        MediaServerCapabilities(
                            supportsLibraries = true,
                            supportsLibraryAccess = false,
                            supportsUserRoster = true,
                            supportsTermination = false,
                            supportsRealtime = true,
                            supportedMediaTypes = MediaServerCapabilities.MUSIC_MEDIA_TYPES,
                        )

                    override fun openConnection(
                        config: ServerInstanceConnectionConfig,
                        pipelineScope: CoroutineScope,
                    ): OpenedServerConnection {
                        val rt = realtimeFlag.get()
                        return OpenedServerConnection(
                            adapter = DynamicRealtimeAdapter(realtimeEnabled = rt, source = if (rt) source else null),
                            notificationSource = if (rt) source else null,
                        )
                    }
                }

            val findAllCalls = AtomicInteger(0)
            var currentRecord =
                MediaServerRecord(
                    id = "srv-nd-1",
                    name = "Music Box",
                    serverType = "navidrome",
                    machineId = "nd-flip-1",
                    baseUrl = "http://nd.local:4533",
                    externalUrl = "https://music.example.com",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            val rawRepo =
                mockk<MediaServerRepository>(relaxed = true) {
                    coEvery { findAll() } answers {
                        findAllCalls.incrementAndGet()
                        listOf(currentRecord).right()
                    }
                    coEvery { findById("srv-nd-1") } answers { currentRecord.right() }
                    coEvery { updateExternalUrl("srv-nd-1", any(), any()) } answers {
                        currentRecord = currentRecord.copy(externalUrl = secondArg())
                        currentRecord.right()
                    }
                }
            val cachingRepo = CachingMediaServerRepository(rawRepo)

            val runtime =
                ServerInstanceRuntime(
                    provider = provider,
                    options =
                        ServerRuntimeOptions(
                            staticConfig = StaticServerConfig(baseUrl = "http://nd.local:4533", secret = "tok"),
                            websocketEnabled = true,
                            pollIntervalSeconds = 60,
                        ),
                    mediaServerRepository = cachingRepo,
                    userRepository = mockk(relaxed = true),
                    activeSessionRepository =
                        mockk(relaxed = true) {
                            coEvery { findByServer(any()) } returns emptyList<ActiveSessionRecord>().right()
                        },
                    playbackHistoryRepository = mockk(relaxed = true),
                    targetServerId = "srv-nd-1",
                )

            val registry =
                MediaServerRegistry(
                    runtimes = listOf(runtime),
                    mediaServerRepository = cachingRepo,
                )
            val wsEvents = CopyOnWriteArrayList<ServerWebsocketStateEvent>()
            val wsCollectorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val wsJob =
                wsCollectorScope.launch {
                    registry.websocketStateChanges.collect { wsEvents += it }
                }
            try {
                // Start with realtime = false -> no realtime websocket states
                runtime.initialize().shouldBeRight()
                registry.start()
                runtime.websocketConnected.value.shouldBeFalse()
                registry.currentWebsocketStates().shouldBe(emptyList())

                // Flip realtime capability false -> true via reload; ServerEventHub must dynamically subscribe & forward Connected!
                realtimeFlag.set(true)
                runtime.reload(baseUrl = "http://nd.local:4533", secret = "tok", machineId = "nd-flip-1")
                withTimeout(5.seconds) {
                    while (!runtime.websocketConnected.value || wsEvents.none { it.connected }) {
                        delay(10.milliseconds)
                    }
                }
                runtime.websocketConnected.value.shouldBeTrue()
                registry.currentWebsocketStates().single().connected.shouldBeTrue()

                // Flip realtime capability true -> false via reload; websocketConnected drops cleanly to false
                realtimeFlag.set(false)
                runtime.reload(baseUrl = "http://nd.local:4533", secret = "tok", machineId = "nd-flip-1")
                withTimeout(5.seconds) {
                    while (runtime.websocketConnected.value) {
                        delay(10.milliseconds)
                    }
                }
                runtime.websocketConnected.value.shouldBeFalse()
                registry.currentWebsocketStates().shouldBe(emptyList())

                // ServerTopologyResolver caches ServerSummary with zero extra DB hits until repo generation advances
                val s1 = registry.serverSummaryById("srv-nd-1").shouldNotBeNull()
                s1.externalUrl shouldBe "https://music.example.com"
                val callsAfterFirst = findAllCalls.get()
                registry.serverSummaryById("srv-nd-1").shouldNotBeNull().externalUrl shouldBe "https://music.example.com"
                findAllCalls.get() shouldBe callsAfterFirst

                // Write invalidates CachingMediaServerRepository generation -> refreshed summary returned automatically
                cachingRepo.updateExternalUrl("srv-nd-1", "https://new-music.example.com", 2L).shouldBeRight()
                registry.serverSummaryById("srv-nd-1").shouldNotBeNull().externalUrl shouldBe "https://new-music.example.com"
            } finally {
                wsJob.cancel()
                wsCollectorScope.cancel()
                registry.stop()
            }
        }

        test("SessionReconciler triggers debounced session poll on MediaServerEvent.SessionsInvalidated") {
            runTest {
                val dispatcher = StandardTestDispatcher(testScheduler)
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val eventsFlow = MutableSharedFlow<MediaServerEvent>(extraBufferCapacity = 8)
                val fetchCalls = AtomicInteger(0)
                val adapter =
                    object : MediaServerAdapter, RealtimeEventSource {
                        override val serverType: String = "navidrome"

                        override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = error("unused")

                        override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> {
                            fetchCalls.incrementAndGet()
                            return emptyList<ActiveStreamSnapshot>().right()
                        }

                        override suspend fun fetchArtwork(
                            path: String,
                            width: Int?,
                            height: Int?,
                        ): Either<MiruError, ArtworkData> = error("unused")

                        override fun mediaArtworkPath(
                            ratingKey: String,
                            isBackdrop: Boolean,
                        ): String? = null

                        override fun events(): Flow<MediaServerEvent> = eventsFlow
                    }
                val triggers = mutableListOf<ReconcileTrigger>()
                val sink =
                    ActiveSessionsSink { _, trigger, _ ->
                        triggers += trigger
                    }

                val reconciler =
                    SessionReconciler(
                        adapter = adapter,
                        sink = sink,
                        scope = scope,
                        interval = 60.seconds,
                        debounceWindow = 200.milliseconds,
                        maxWait = 1.seconds,
                    )
                reconciler.start()
                runCurrent()
                val afterStartup = fetchCalls.get()
                afterStartup shouldBe 1

                eventsFlow.emit(MediaServerEvent.SessionsInvalidated(reason = "nowPlayingCount=2"))
                advanceTimeBy(250.milliseconds)
                runCurrent()
                fetchCalls.get() shouldBe 2
                triggers.last() shouldBe ReconcileTrigger.NOTIFICATION

                reconciler.stop()
                scope.cancel()
            }
        }

        test("SessionStateEngine resolves serverId, new users, and discard section keys OUTSIDE mutex.withLock") {
            val serverIdEntered = CompletableDeferred<Unit>()
            val releaseServerId = CompletableDeferred<Unit>()
            val userLookupEntered = CompletableDeferred<Unit>()
            val releaseUserLookup = CompletableDeferred<Unit>()
            val sectionResolveEntered = CompletableDeferred<Unit>()
            val releaseSectionResolve = CompletableDeferred<Unit>()
            var gateServerId = false
            var gateUserLookup = false

            val users = linkedMapOf<String, UserRecord>()
            val active = linkedMapOf<ActiveSessionKey, ActiveSessionRecord>()
            val userRepo =
                mockk<UserRepository>(relaxed = true) {
                    coEvery { findByExternalId("srv-1", any()) } coAnswers {
                        if (gateUserLookup) {
                            userLookupEntered.complete(Unit)
                            releaseUserLookup.await()
                        }
                        users[secondArg<String>()].right()
                    }
                    coEvery { upsert(any()) } answers {
                        val u = firstArg<UserRecord>()
                        users[u.externalUserId] = u
                        u.right()
                    }
                    coEvery { updateLastSeen(any(), any(), any()) } returns true.right()
                }
            val activeRepo =
                mockk<ActiveSessionRepository>(relaxed = true) {
                    coEvery { findByServer("srv-1") } answers { active.values.toList().right() }
                    coEvery { upsert(any()) } answers {
                        val r = firstArg<ActiveSessionRecord>()
                        active[r.key] = r
                        Unit.right()
                    }
                    coEvery { upsertBatch(any()) } answers {
                        firstArg<List<ActiveSessionRecord>>().forEach { rec -> active[rec.key] = rec }
                        Unit.right()
                    }
                    coEvery { deleteByKey(any()) } answers { (active.remove(firstArg<ActiveSessionKey>()) != null).right() }
                }
            val writeRepo = mockk<PlaybackWriteRepository>(relaxed = true)

            val now = AtomicLong(100_000L)
            val engine =
                SessionStateEngine(
                    serverIdProvider = {
                        if (gateServerId) {
                            serverIdEntered.complete(Unit)
                            releaseServerId.await()
                        }
                        "srv-1".right()
                    },
                    userRepository = userRepo,
                    activeSessionRepository = activeRepo,
                    playbackHistoryRepository = writeRepo,
                    config = SessionConfig(minPlayDurationSeconds = 0),
                    clock = { now.get() },
                )

            // Seed one active session with null sectionKey so we can test concurrent WS fast-path updates
            val seededSnap =
                sampleSnapshot(
                    sessionKey = "s-1",
                    ratingKey = "rk-1",
                    viewOffsetMs = 10_000L,
                    sectionKey = null,
                )
            engine
                .reconcile(listOf(seededSnap), ReconcileTrigger.PERIODIC)
                .shouldBeRight()
                .shouldHaveSize(1)

            // 1. Hold serverIdProvider() in one reconcile; concurrent WS fast-path update must NOT block on mutex!
            gateServerId = true
            val blockedReconcile =
                async {
                    engine.reconcile(listOf(sampleSnapshot(sessionKey = "s-1", sectionKey = null)), ReconcileTrigger.PERIODIC)
                }
            withTimeout(2.seconds) { serverIdEntered.await() }
            now.addAndGet(5_000L)
            val fastAppliedDuringServerId =
                withTimeout(2.seconds) {
                    engine.tryApplyPlayingEvent(
                        MediaServerEvent.PlayingEvent(
                            sessionKey = "s-1",
                            ratingKey = "rk-1",
                            state = PlaybackState.PLAYING,
                            viewOffsetMs = 15_000L,
                        ),
                    )
                }
            fastAppliedDuringServerId.shouldBeTrue()
            gateServerId = false
            releaseServerId.complete(Unit)
            blockedReconcile.await().shouldBeRight()

            // 2. Hold pre-resolution of a new user outside mutex; concurrent WS fast-path update must NOT block!
            gateUserLookup = true
            val newUserSnap =
                sampleSnapshot(
                    sessionKey = "s-2",
                    ratingKey = "rk-2",
                    user = StreamUser.fromIdentity(ViewerIdentity.fromClientProduct("TiviMate")),
                )
            val blockedNewUser =
                async {
                    engine.reconcile(
                        listOf(sampleSnapshot(sessionKey = "s-1", sectionKey = null), newUserSnap),
                        ReconcileTrigger.PERIODIC,
                    )
                }
            withTimeout(2.seconds) { userLookupEntered.await() }
            now.addAndGet(5_000L)
            val fastAppliedDuringUserLookup =
                withTimeout(2.seconds) {
                    engine.tryApplyPlayingEvent(
                        MediaServerEvent.PlayingEvent(
                            sessionKey = "s-1",
                            ratingKey = "rk-1",
                            state = PlaybackState.PLAYING,
                            viewOffsetMs = 20_000L,
                        ),
                    )
                }
            fastAppliedDuringUserLookup.shouldBeTrue()
            gateUserLookup = false
            releaseUserLookup.complete(Unit)
            blockedNewUser.await().shouldBeRight()

            // 3. Hold discardSessionsForSections's resolveSectionKey HTTP lookup; concurrent WS fast-path must NOT block!
            val blockedDiscard =
                async {
                    engine.discardSessionsForSections("srv-1", setOf("sec-excl")) { rk ->
                        if (rk == "rk-1") {
                            sectionResolveEntered.complete(Unit)
                            releaseSectionResolve.await()
                            "sec-excl"
                        } else {
                            "sec-keep"
                        }
                    }
                }
            withTimeout(2.seconds) { sectionResolveEntered.await() }
            now.addAndGet(5_000L)
            val fastAppliedDuringDiscardLookup =
                withTimeout(2.seconds) {
                    engine.tryApplyPlayingEvent(
                        MediaServerEvent.PlayingEvent(
                            sessionKey = "s-1",
                            ratingKey = "rk-1",
                            state = PlaybackState.PLAYING,
                            viewOffsetMs = 25_000L,
                        ),
                    )
                }
            fastAppliedDuringDiscardLookup.shouldBeTrue()
            releaseSectionResolve.complete(Unit)
            val discarded = blockedDiscard.await().shouldBeRight()
            discarded.map { it.key.sessionKey } shouldContainExactly listOf("s-1")

            // Verify AnonymousClient session was tracked with its explicit storageExternalId
            users.containsKey("client:tivimate").shouldBeTrue()
        }

        test("LibraryStatsCollector splits accessSyncMutex from catalogSyncMutex, prunes on frozen clocks, and bounds dirty sections") {
            // 1. Bounded DirtySectionTracker overflow coalesces to allSections and preserves re-queued sections
            val tracker = DirtySectionTracker(maxPendingSections = 2)
            tracker.record("s1")
            tracker.record("s2")
            tracker.record("s3") // exceeds cap -> coalesces to allSections
            val overflowBatch = tracker.drain()
            overflowBatch.allSections.shouldBeTrue()
            overflowBatch.sectionKeys.shouldBe(emptySet())
            tracker.hasPending().shouldBeFalse()

            tracker.requeue(allSections = false, sectionKeys = setOf("s9"))
            tracker.hasPending().shouldBeTrue()
            tracker.drain().sectionKeys shouldBe setOf("s9")

            // 2. Concurrent syncLibraryAccess does NOT block behind a long catalog syncDeep holding catalogSyncMutex
            val deepEntered = CompletableDeferred<Unit>()
            val releaseDeep = CompletableDeferred<Unit>()
            val adapter = mockk<FullMediaServerAdapter>(relaxed = true)
            every { adapter.serverType } returns "plex"
            every { adapter.capabilities } returns MediaServerCapabilities.FULL
            every { adapter.libraryCatalog } returns adapter
            every { adapter.realtimeEvents } returns adapter
            coEvery { adapter.fetchLibrarySections() } returns
                listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right()
            coEvery { adapter.fetchLibraryCount("1", any()) } returns 1.right()
            coEvery { adapter.fetchLibraryItemsPage("1", any(), any(), any()) } coAnswers {
                deepEntered.complete(Unit)
                releaseDeep.await()
                app.hononeko.miru.adapter.LibraryCursorPage(
                    items = listOf(LibraryItemInfo("m-1", "1", MediaType.MOVIE, "Dune")),
                    nextCursor = null,
                    totalSize = 1,
                ).right()
            }
            coEvery { adapter.fetchUserLibraryAccess() } returns
                listOf(MediaUserLibraryAccess("u-1", allLibraries = true)).right()

            val pruneCutoffs = mutableListOf<Long>()
            val upsertedTimestamps = mutableListOf<Long>()
            val libRepo =
                mockk<LibraryRepository>(relaxed = true) {
                    coEvery { findSectionsByServerIncludingExcluded("srv-1") } returns
                        emptyList<app.hononeko.miru.persistence.model.LibrarySectionRecord>().right()
                    coEvery { findUserLibraryAccessByServer("srv-1") } returns
                        emptyList<app.hononeko.miru.persistence.model.UserLibraryAccessRecord>().right()
                    coEvery { findRecentlyAdded("srv-1", "1", 1) } returns emptyList<MediaItemCacheRecord>().right()
                    coEvery { upsertSection(any()) } returns Unit.right()
                    coEvery { upsertMediaItems(any()) } answers {
                        val batch = firstArg<List<MediaItemCacheRecord>>()
                        upsertedTimestamps += batch.map { item -> item.updatedAtMs }
                        batch.size.right()
                    }
                    coEvery { deleteItemsUpdatedBefore("srv-1", "1", any()) } answers {
                        pruneCutoffs += thirdArg<Long>()
                        0.right()
                    }
                    coEvery { insertSnapshot(any()) } returns Unit.right()
                    coEvery { replaceUserLibraryAccess("srv-1", any()) } returns Unit.right()
                }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                // Frozen clock proves monotonic syncGenerationMs advances across scans
                val collector =
                    LibraryStatsCollector(
                        adapter = adapter,
                        serverIdProvider = { "srv-1".right() },
                        libraryRepository = libRepo,
                        scope = scope,
                        clock = { 500_000L },
                        enablePeriodicLoop = false,
                    )

                val deepJob = async { collector.syncDeep() }
                withTimeout(2.seconds) { deepEntered.await() }

                // syncLibraryAccess completes immediately while syncDeep is still blocked inside catalogSyncMutex!
                withTimeout(2.seconds) {
                    collector.syncLibraryAccess().shouldBeRight() shouldBe 1
                }
                releaseDeep.complete(Unit)
                deepJob.await().shouldBeRight()

                // Second deep scan on the exact same frozen clock (500_000L) uses a strictly greater generation timestamp
                collector.syncDeep().shouldBeRight()
                pruneCutoffs shouldHaveSize 2
                (pruneCutoffs[1] > pruneCutoffs[0]).shouldBeTrue()
                upsertedTimestamps shouldContainExactly pruneCutoffs
                coVerify(exactly = 0) { libRepo.deleteItemsNotIn(any(), any(), any()) }
            } finally {
                releaseDeep.complete(Unit)
                scope.cancel()
            }
        }
    })
