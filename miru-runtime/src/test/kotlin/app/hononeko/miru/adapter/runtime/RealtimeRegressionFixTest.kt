@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.hononeko.miru.adapter.runtime

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaServerNotificationSource
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.OpenedServerConnection
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.RealtimeEventSource
import app.hononeko.miru.adapter.ServerCredentials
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
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.config.MediaServersConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.library.collector.CompactRatingKeySet
import app.hononeko.miru.library.collector.LibraryStatsCollector
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.session.ReconcileTrigger
import app.hononeko.miru.session.event.SessionEvent
import app.hononeko.miru.session.SessionStateEngine
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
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
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private class RegressionNotificationSource : MediaServerNotificationSource {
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

private fun regSnapshot(
    sessionKey: String,
    ratingKey: String,
    state: PlaybackState = PlaybackState.PLAYING,
    sectionKey: String? = null,
): ActiveStreamSnapshot =
    ActiveStreamSnapshot(
        sessionId = "sid-$sessionKey",
        sessionKey = sessionKey,
        state = state,
        viewOffsetMs = 15_000L,
        media =
            StreamMedia(
                ratingKey = ratingKey,
                mediaType = MediaType.MOVIE,
                title = "Movie $ratingKey",
                durationMs = 600_000L,
                librarySectionId = sectionKey,
            ),
        user = StreamUser("u-1", "alice"),
        player = StreamPlayer(machineIdentifier = "p-1", product = "Web", location = StreamLocation.LAN, isLocal = true),
        technical = StreamTechnicalInfo(decision = StreamDecision.DIRECT_PLAY),
    )

class RealtimeRegressionFixTest :
    FunSpec({
        test("R2: ServerTopologyResolver.runtimes does not cache stale snapshot when invalidated mid-sort (ABA CAS race)") {
            val activeRuntimes = ConcurrentHashMap<String, ManagedMediaServerRuntime>()
            val rt2 =
                mockk<ManagedMediaServerRuntime>(relaxed = true) {
                    every { runtimeKey } returns "srv-2"
                    every { serverType } returns "plex"
                    every { provider } returns null
                }
            val rt3 =
                mockk<ManagedMediaServerRuntime>(relaxed = true) {
                    every { runtimeKey } returns "srv-3"
                    every { serverType } returns "plex"
                    every { provider } returns null
                }

            val triggeredMidSort = AtomicBoolean(false)
            lateinit var resolver: ServerTopologyResolver
            val rt1 =
                mockk<ManagedMediaServerRuntime>(relaxed = true) {
                    every { runtimeKey } returns "srv-1"
                    every { provider } returns null
                    every { serverType } answers {
                        if (triggeredMidSort.compareAndSet(false, true)) {
                            // Mutate map and invalidate topology while runtimes() is mid-sort on the initial 2-element snapshot.
                            activeRuntimes["srv-3"] = rt3
                            resolver.invalidateTopology()
                        }
                        "plex"
                    }
                }
            activeRuntimes["srv-1"] = rt1
            activeRuntimes["srv-2"] = rt2

            resolver =
                ServerTopologyResolver(
                    mediaServerRepository = mockk(relaxed = true),
                    activeRuntimes = activeRuntimes,
                    staticRuntimes = emptyList(),
                    isDynamic = true,
                    providersByType = emptyMap(),
                    disabledFeatureByProviderType = emptyMap(),
                    mediaServersConfig = MediaServersConfig(),
                    enabledFeatures = emptySet(),
                    featurePolicy = MediaFeaturePolicy.NONE,
                )

            // First call raced with mid-sort insertion + invalidation; it must NOT pin stale [rt1, rt2] in cache.
            resolver.runtimes() shouldContainExactly listOf(rt1, rt2)
            triggeredMidSort.get() shouldBe true

            // Next call MUST observe [rt1, rt2, rt3] rather than serving a lost-invalidation stale snapshot.
            resolver.runtimes() shouldContainExactly listOf(rt1, rt2, rt3)
        }

        test("R3: HA standby followers bypass summary caches and single-node concurrent writes prevent stale write-back") {
            val isLeader = AtomicBoolean(true)
            val currentRecord =
                AtomicReference(
                    MediaServerRecord(
                        id = "srv-1",
                        name = "Initial Plex",
                        serverType = "plex",
                        machineId = "mid-r3",
                        baseUrl = "http://plex.local:32400",
                        externalUrl = "https://initial.example.com",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                )
            val gateRead = AtomicBoolean(false)
            val readEntered = CompletableDeferred<Unit>()
            val releaseRead = CompletableDeferred<Unit>()

            val rawRepo =
                mockk<MediaServerRepository>(relaxed = true) {
                    coEvery { findAll() } coAnswers {
                        val snapshot = currentRecord.get()
                        if (gateRead.compareAndSet(true, false)) {
                            readEntered.complete(Unit)
                            releaseRead.await()
                        }
                        listOf(snapshot).right()
                    }
                    coEvery { findById("srv-1") } coAnswers { currentRecord.get().right() }
                    coEvery { updateExternalUrl("srv-1", any(), any()) } answers {
                        val updated = currentRecord.get().copy(externalUrl = secondArg(), updatedAtMs = thirdArg())
                        currentRecord.set(updated)
                        updated.right()
                    }
                }
            val cachingRepo = CachingMediaServerRepository(rawRepo, isCacheActive = { isLeader.get() })

            val adapter =
                object : MediaServerAdapter {
                    override val serverType: String = "plex"

                    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
                        ServerIdentity("mid-r3", "Initial Plex", "1.41").right()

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
                }
            val provider =
                object : MediaServerProvider {
                    override val serverType: String = "plex"
                    override val displayName: String = "Plex"

                    override fun openConnection(
                        config: ServerInstanceConnectionConfig,
                        pipelineScope: CoroutineScope,
                    ): OpenedServerConnection = OpenedServerConnection(adapter = adapter)
                }

            val runtime =
                ServerInstanceRuntime(
                    provider = provider,
                    options =
                        ServerRuntimeOptions(
                            staticConfig = StaticServerConfig(baseUrl = "http://plex.local:32400", secret = TestCredentials.plexToken()),
                            websocketEnabled = false,
                            pollIntervalSeconds = 60,
                        ),
                    mediaServerRepository = cachingRepo,
                    userRepository = mockk(relaxed = true),
                    activeSessionRepository =
                        mockk(relaxed = true) {
                            coEvery { findByServer(any()) } returns emptyList<ActiveSessionRecord>().right()
                        },
                    playbackHistoryRepository = mockk(relaxed = true),
                    targetServerId = "srv-1",
                )
            val registry = MediaServerRegistry(runtimes = listOf(runtime), mediaServerRepository = cachingRepo)

            try {
                runtime.initialize().shouldBeRight()
                // 1. Leader populates both runtime.cachedServerSummary and ServerTopologyResolver.summaryCacheById
                runtime.currentServerSummary().shouldNotBeNull().externalUrl shouldBe "https://initial.example.com"
                registry.serverSummaryById("srv-1").shouldNotBeNull().externalUrl shouldBe "https://initial.example.com"

                // 2. Flip to HA standby follower (isLeader = false): another pod updates DB directly without
                //    bumping this pod's CachingMediaServerRepository.snapshotGeneration()!
                isLeader.set(false)
                cachingRepo.isCachingEnabled() shouldBe false
                currentRecord.set(currentRecord.get().copy(name = "Renamed On Leader", externalUrl = "https://leader.example.com"))

                runtime.currentServerSummary().shouldNotBeNull().let { summary ->
                    summary.name shouldBe "Renamed On Leader"
                    summary.externalUrl shouldBe "https://leader.example.com"
                }
                registry.serverSummaryById("srv-1").shouldNotBeNull().let { summary ->
                    summary.name shouldBe "Renamed On Leader"
                    summary.externalUrl shouldBe "https://leader.example.com"
                }

                // 3. Single-node stale write-back: re-enable leader caching, clear caches, start an in-flight read
                //    capturing the old record, perform a write that bumps snapshotGeneration() while read is in flight,
                //    then release the stale read -> stale value must NOT poison cachedServerSummary or summaryCacheById!
                isLeader.set(true)
                cachingRepo.invalidateCache()
                registry.invalidateSummaries()

                gateRead.set(true)
                val staleReader = async { registry.serverSummaryById("srv-1") }
                withTimeout(2.seconds) { readEntered.await() }

                cachingRepo.updateExternalUrl("srv-1", "https://fresh-after-write.example.com", 99L).shouldBeRight()
                releaseRead.complete(Unit)
                staleReader.await()

                // Subsequent reads must see the post-write value, NOT the stale in-flight read!
                runtime.currentServerSummary().shouldNotBeNull().externalUrl shouldBe "https://fresh-after-write.example.com"
                registry.serverSummaryById("srv-1").shouldNotBeNull().externalUrl shouldBe "https://fresh-after-write.example.com"
            } finally {
                registry.stop()
            }
        }

        test("R4: LibraryStatsCollector stays subscribed to DelegatingMediaServerAdapter across TOKEN -> USERNAME_PASSWORD flip") {
            val source = RegressionNotificationSource()
            val sectionSyncCount = AtomicInteger(0)
            val syncedSectionKeys = CopyOnWriteArrayList<String>()

            fun makeNavidromeAdapter(withRealtime: Boolean): MediaServerAdapter =
                object : MediaServerAdapter, LibraryCatalogCapability {
                    override val serverType: String = "navidrome"
                    override val capabilities: MediaServerCapabilities =
                        MediaServerCapabilities(
                            supportsLibraries = true,
                            supportsLibraryAccess = false,
                            supportsUserRoster = false,
                            supportsTermination = false,
                            supportsRealtime = withRealtime,
                            supportedMediaTypes = MediaServerCapabilities.MUSIC_MEDIA_TYPES,
                        )
                    override val realtimeEvents: RealtimeEventSource? =
                        if (withRealtime) RealtimeEventSource { source.events } else null

                    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
                        ServerIdentity("navidrome:mid-r4", "Navidrome", "0.55.2").right()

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

                    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
                        listOf(LibrarySectionInfo("1", "Music", LibrarySectionType.ARTIST)).right()

                    override suspend fun fetchLibraryCount(
                        sectionKey: String,
                        itemType: LibraryItemType?,
                    ): Either<MiruError, Int> = 1.right()

                    override suspend fun fetchLibraryItems(
                        sectionKey: String,
                        start: Int,
                        size: Int,
                        itemType: LibraryItemType?,
                    ): Either<MiruError, LibraryItemsPage> {
                        syncedSectionKeys += sectionKey
                        sectionSyncCount.incrementAndGet()
                        return LibraryItemsPage(0, start, emptyList()).right()
                    }
                }

            val provider =
                object : MediaServerProvider {
                    override val serverType: String = "navidrome"
                    override val displayName: String = "Navidrome"
                    override val capabilities: MediaServerCapabilities =
                        MediaServerCapabilities(
                            supportsLibraries = true,
                            supportsLibraryAccess = false,
                            supportsUserRoster = false,
                            supportsTermination = false,
                            supportsRealtime = true,
                            supportedMediaTypes = MediaServerCapabilities.MUSIC_MEDIA_TYPES,
                        )

                    override fun openConnection(
                        config: ServerInstanceConnectionConfig,
                        pipelineScope: CoroutineScope,
                    ): OpenedServerConnection {
                        val isNative = config.credentials is ServerCredentials.UsernamePassword
                        return OpenedServerConnection(
                            adapter = makeNavidromeAdapter(withRealtime = isNative),
                            notificationSource = if (isNative) source else null,
                        )
                    }
                }

            val serverRecord =
                MediaServerRecord(
                    id = "srv-nd-r4",
                    name = "Navidrome",
                    serverType = "navidrome",
                    machineId = "navidrome:mid-r4",
                    baseUrl = "http://navidrome.local:4533",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            val serverRepo =
                mockk<MediaServerRepository>(relaxed = true) {
                    coEvery { findById("srv-nd-r4") } returns serverRecord.right()
                    coEvery { findAll() } returns listOf(serverRecord).right()
                    coEvery { findByMachineId("navidrome:mid-r4") } returns serverRecord.right()
                    coEvery { upsert(any()) } returns serverRecord.right()
                }
            val libRepo =
                mockk<LibraryRepository>(relaxed = true) {
                    coEvery { findSectionsByServerIncludingExcluded("srv-nd-r4") } returns emptyList<LibrarySectionRecord>().right()
                    coEvery { findSection("srv-nd-r4", "1") } returns null.right()
                    coEvery { findSnapshots("srv-nd-r4", "1", any(), any(), any()) } returns emptyList<LibrarySnapshotRecord>().right()
                    coEvery { findRecentlyAdded("srv-nd-r4", "1", any()) } returns emptyList<MediaItemCacheRecord>().right()
                    coEvery { lacksGrandparentKeys("srv-nd-r4") } returns false.right()
                    coEvery { lacksEpisodeIndices("srv-nd-r4") } returns false.right()
                    coEvery { findUnsnapshottedNonEmptySectionKeys("srv-nd-r4") } returns emptySet<String>().right()
                    coEvery { upsertSection(any()) } returns Unit.right()
                    coEvery { deleteItemsUpdatedBefore("srv-nd-r4", "1", any()) } returns 0.right()
                    coEvery { insertSnapshot(any()) } returns Unit.right()
                }

            val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val runtime =
                ServerInstanceRuntime(
                    provider = provider,
                    options =
                        ServerRuntimeOptions(
                            staticConfig =
                                StaticServerConfig(
                                    baseUrl = "http://navidrome.local:4533",
                                    credentials = ServerCredentials.Token(TestCredentials.apiKey(seed = "nd-r4-tok")),
                                ),
                            websocketEnabled = true,
                            pollIntervalSeconds = 60,
                        ),
                    mediaServerRepository = serverRepo,
                    userRepository = mockk(relaxed = true),
                    activeSessionRepository =
                        mockk(relaxed = true) {
                            coEvery { findByServer(any()) } returns emptyList<ActiveSessionRecord>().right()
                        },
                    playbackHistoryRepository = mockk(relaxed = true),
                    targetServerId = "srv-nd-r4",
                    featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                )
            val collector =
                LibraryStatsCollector(
                    adapter = runtime.adapter,
                    serverIdProvider = runtime.serverIdProvider,
                    libraryRepository = libRepo,
                    scope = collectorScope,
                    timelineDebounceWindow = 25.milliseconds,
                    timelineMaxWait = 100.milliseconds,
                    enablePeriodicLoop = false,
                    featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                )
            runtime.attachSyncWorkers(libraryStatsCollector = collector, userSyncService = null)

            try {
                // 1. Activate in TOKEN mode first (realtimeEvents == null) and start collector.
                runtime.initialize().shouldBeRight()
                runtime.adapter.realtimeEvents shouldBe null
                runtime.start()
                delay(50.milliseconds)

                // 2. Hot-reload to USERNAME_PASSWORD mode (activates SSE notificationSource).
                runtime.reload(
                    baseUrl = "http://navidrome.local:4533",
                    secret = "",
                    machineId = "navidrome:mid-r4",
                    credentials = ServerCredentials.UsernamePassword("alice", TestCredentials.password(seed = "nd-r4-pw")),
                )
                withTimeout(3.seconds) {
                    while (source.mutableEvents.subscriptionCount.value == 0) {
                        delay(10.milliseconds)
                    }
                }
                val baselineCalls = sectionSyncCount.get()

                // 3. Emit TimelineEvent over SSE -> collector must still be subscribed and sync section "1"!
                source.mutableEvents.emit(MediaServerEvent.TimelineEvent(itemId = "track:99", sectionId = "1", metadataState = "created"))
                withTimeout(3.seconds) {
                    while (sectionSyncCount.get() <= baselineCalls) {
                        delay(10.milliseconds)
                    }
                }
                syncedSectionKeys.contains("1") shouldBe true
            } finally {
                runtime.stop()
                collectorScope.cancel()
            }
        }

        test("R5: discardSessionsForSections closes both TOCTOU races (newly arrived null-section session & already-stopped session)") {
            val users = linkedMapOf<String, UserRecord>()
            val active = ConcurrentHashMap<ActiveSessionKey, ActiveSessionRecord>()
            val userRepo =
                mockk<UserRepository>(relaxed = true) {
                    coEvery { findByExternalId("srv-1", any()) } answers { users[secondArg<String>()].right() }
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
            val writeRepo =
                mockk<PlaybackWriteRepository>(relaxed = true) {
                    every { claimsActiveSessionOnFinalize } returns false
                    coEvery { finalizeActiveSession(any(), any()) } returns SessionFinalizationOutcome.BelowMinDuration.right()
                }

            val now = AtomicLong(100_000L)
            val engine =
                SessionStateEngine(
                    serverIdProvider = { "srv-1".right() },
                    userRepository = userRepo,
                    activeSessionRepository = activeRepo,
                    playbackHistoryRepository = writeRepo,
                    config = SessionConfig(minPlayDurationSeconds = 120),
                    clock = { now.get() },
                )

            // --- Race (a): new excluded session with null librarySectionKey arrives while Phase 1 is suspended ---
            engine.reconcile(listOf(regSnapshot("s-1", "rk-1", sectionKey = null)), ReconcileTrigger.PERIODIC).shouldBeRight()
            val raceAEntered = CompletableDeferred<Unit>()
            val releaseRaceA = CompletableDeferred<Unit>()
            val discardA =
                async {
                    engine.discardSessionsForSections("srv-1", setOf("sec-excl")) { rk ->
                        if (rk == "rk-1") {
                            raceAEntered.complete(Unit)
                            releaseRaceA.await()
                        }
                        "sec-excl"
                    }
                }
            withTimeout(2.seconds) { raceAEntered.await() }

            // s-2 arrives while discardA is outside mutex resolving rk-1
            now.addAndGet(5_000L)
            engine
                .reconcile(
                    listOf(
                        regSnapshot("s-1", "rk-1", sectionKey = null),
                        regSnapshot("s-2", "rk-2", sectionKey = null),
                    ),
                    ReconcileTrigger.PERIODIC,
                ).shouldBeRight()
            engine.currentSessions() shouldHaveSize 2

            releaseRaceA.complete(Unit)
            val discardedA = discardA.await().shouldBeRight()
            discardedA.map { it.key.sessionKey }.toSet() shouldBe setOf("s-1", "s-2")
            engine.currentSessions().shouldBeEmpty()
            active.isEmpty() shouldBe true

            // --- Race (b): existing excluded session stops normally while Phase 1 is suspended ---
            now.addAndGet(10_000L)
            engine.reconcile(listOf(regSnapshot("s-3", "rk-3", sectionKey = null)), ReconcileTrigger.PERIODIC).shouldBeRight()

            val stoppedEvents = CopyOnWriteArrayList<SessionEvent.SessionStopped>()
            val subscribed = CompletableDeferred<Unit>()
            val collectorJob =
                launch {
                    engine.sessionEvents
                        .onSubscription { subscribed.complete(Unit) }
                        .collect { ev ->
                            if (ev is SessionEvent.SessionStopped) stoppedEvents += ev
                        }
                }
            try {
                withTimeout(2.seconds) { subscribed.await() }

                val raceBEntered = CompletableDeferred<Unit>()
                val releaseRaceB = CompletableDeferred<Unit>()
                val discardB =
                    async {
                        engine.discardSessionsForSections("srv-1", setOf("sec-excl")) { rk ->
                            if (rk == "rk-3") {
                                raceBEntered.complete(Unit)
                                releaseRaceB.await()
                            }
                            "sec-excl"
                        }
                    }
                withTimeout(2.seconds) { raceBEntered.await() }

                // Session s-3 stops normally via reconcile before discardB acquires mutex
                now.addAndGet(5_000L)
                engine
                    .reconcile(
                        listOf(regSnapshot("s-3", "rk-3", state = PlaybackState.STOPPED, sectionKey = null)),
                        ReconcileTrigger.NOTIFICATION,
                    ).shouldBeRight()
                withTimeout(2.seconds) {
                    while (stoppedEvents.size < 1) {
                        delay(5.milliseconds)
                    }
                }

                releaseRaceB.complete(Unit)
                val discardedB = discardB.await().shouldBeRight()
                // Must NOT emit a duplicate bogus SessionStopped for already-stopped s-3!
                discardedB.shouldBeEmpty()
                delay(50.milliseconds)
                stoppedEvents shouldHaveSize 1
            } finally {
                collectorJob.cancel()
            }
        }

        test("R16: env-configured ServerInstanceRuntime passes persisted machineId of existing DB server across upstream ID upgrade") {
            val capturedConfigs = CopyOnWriteArrayList<ServerInstanceConnectionConfig>()
            val existingRecord =
                MediaServerRecord(
                    id = "srv-env-nd",
                    slug = "music",
                    name = "Music",
                    serverType = "navidrome",
                    machineId = "navidrome:legacyhash1234",
                    baseUrl = "http://navidrome.local:4533",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            val savedRecords = linkedMapOf(existingRecord.id to existingRecord)
            val serverRepo =
                mockk<MediaServerRepository>(relaxed = true) {
                    coEvery { findAll() } answers { savedRecords.values.toList().right() }
                    coEvery { findById(any()) } answers { savedRecords[firstArg<String>()].right() }
                    coEvery { findByMachineId(any()) } answers {
                        val mid = firstArg<String>()
                        savedRecords.values.firstOrNull { rec -> rec.machineId == mid }.right()
                    }
                    coEvery { upsert(any()) } answers {
                        val rec = firstArg<MediaServerRecord>()
                        savedRecords[rec.id] = rec
                        rec.right()
                    }
                }

            val provider =
                object : MediaServerProvider {
                    override val serverType: String = "navidrome"
                    override val displayName: String = "Navidrome"

                    override fun openConnection(
                        config: ServerInstanceConnectionConfig,
                        pipelineScope: CoroutineScope,
                    ): OpenedServerConnection {
                        capturedConfigs += config
                        val resolvedMid = config.persistedMachineId ?: "navidrome:new-upstream-server-id"
                        val adapter =
                            object : MediaServerAdapter {
                                override val serverType: String = "navidrome"

                                override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
                                    ServerIdentity(resolvedMid, "Navidrome", "0.56.0").right()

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
                            }
                        return OpenedServerConnection(adapter = adapter)
                    }
                }

            // targetServerId = null matches RuntimeSupervisor's declarative MEDIA_SERVER_<KEY>_* creation path
            val runtime =
                ServerInstanceRuntime(
                    provider = provider,
                    options =
                        ServerRuntimeOptions(
                            staticConfig =
                                StaticServerConfig(
                                    baseUrl = "http://navidrome.local:4533",
                                    credentials = ServerCredentials.Token(TestCredentials.apiKey(seed = "nd-r16")),
                                    envKey = "MUSIC",
                                    slug = "music",
                                ),
                            websocketEnabled = false,
                            pollIntervalSeconds = 60,
                        ),
                    mediaServerRepository = serverRepo,
                    userRepository = mockk(relaxed = true),
                    activeSessionRepository =
                        mockk(relaxed = true) {
                            coEvery { findByServer(any()) } returns emptyList<ActiveSessionRecord>().right()
                        },
                    playbackHistoryRepository = mockk(relaxed = true),
                    targetServerId = null,
                )

            try {
                runtime.initialize().shouldBeRight() shouldBe true
                capturedConfigs.single().persistedMachineId shouldBe "navidrome:legacyhash1234"
                runtime.cachedServerIdOrNull() shouldBe "srv-env-nd"
                savedRecords.size shouldBe 1
            } finally {
                runtime.stop()
            }
        }

        test("R14: CompactRatingKeySet grows via rehash and deduplicates rating keys across resizes") {
            val set = CompactRatingKeySet(initialCapacity = 16)
            for (i in 1..200) {
                set.add("track:$i") shouldBe true
            }
            for (i in 1..200) {
                set.add("track:$i") shouldBe false
            }
            set.add("track:201") shouldBe true
        }
    })
