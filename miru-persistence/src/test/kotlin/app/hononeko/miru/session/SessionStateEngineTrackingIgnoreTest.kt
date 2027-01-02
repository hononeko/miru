@file:OptIn(ExperimentalCoroutinesApi::class)

package app.hononeko.miru.session

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserRoster
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.adapter.UserRosterCapability
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.GuardrailMode
import app.hononeko.miru.persistence.model.GuardrailRuleType
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.EffectiveGuardrailRule
import app.hononeko.miru.adapter.runtime.MediaUserSyncService
import app.hononeko.miru.service.StreamGuardrailEvaluator
import app.hononeko.miru.webhook.RecordingWebhookEmitter
import app.hononeko.miru.webhook.engine.SessionWebhookSource
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.session.event.SessionEvent
import app.hononeko.miru.session.event.StopReason

private const val IGNORE_TEST_SERVER_ID = "srv-ignore"

private class IgnoreEngineEnv(
    val handle: DatabaseHandle,
    var nowMs: Long = 100_000L,
    private val seq: AtomicInteger = AtomicInteger(0),
) : AutoCloseable {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    val sessions = ExposedActiveSessionRepository(handle)
    val history = ExposedPlaybackHistoryRepository(handle)
    val tx = ExposedTransactionRunner(handle)

    suspend fun seedServer(id: String = IGNORE_TEST_SERVER_ID): MediaServerRecord =
        servers
            .upsert(
                MediaServerRecord(
                    id = id,
                    name = "Test Plex",
                    serverType = "plex",
                    machineId = "mach-$id",
                    baseUrl = "http://plex.local:32400",
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                ),
            ).shouldBeRight()

    fun createEngine(
        userRepo: UserRepository = users,
        ignoredUserIdsProvider: (suspend (String) -> Set<String>)? = { sid ->
            userRepo
                .findAllTrackingIgnored()
                .getOrNull()
                .orEmpty()
                .filter { it.serverId == sid }
                .mapTo(HashSet()) { it.id }
        },
        minPlayDurationSeconds: Int = 10,
    ): SessionStateEngine =
        SessionStateEngine(
            serverIdProvider = { IGNORE_TEST_SERVER_ID.right() },
            userRepository = userRepo,
            activeSessionRepository = sessions,
            playbackHistoryRepository = history,
            config = SessionConfig(minPlayDurationSeconds = minPlayDurationSeconds),
            clock = { nowMs },
            idGenerator = { "id-${seq.incrementAndGet()}" },
            transactionRunner = tx,
            localOwnerPolicy = MediaServerProviderCatalog.PLEX_DESCRIPTOR.localOwnerPolicy,
            ignoredUserIdsProvider = ignoredUserIdsProvider,
        )

    override fun close() {
        handle.close()
    }
}

private fun makeTestEnv(): IgnoreEngineEnv =
    IgnoreEngineEnv(
        DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(path = ":memory:")).shouldBeRight(),
    )

private fun snap(
    externalUserId: String,
    username: String,
    sessionKey: String,
    ratingKey: String,
    state: PlaybackState = PlaybackState.PLAYING,
    viewOffsetMs: Long = 30_000L,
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
                title = "Movie $ratingKey",
                durationMs = 1_200_000L,
            ),
        user = StreamUser(externalId = externalUserId, username = username),
        player = StreamPlayer(machineIdentifier = "player-1", product = "Web", location = StreamLocation.WAN, isLocal = false),
        technical =
            StreamTechnicalInfo(
                decision = StreamDecision.TRANSCODE,
                videoDecision = StreamDecision.TRANSCODE,
                videoResolution = "4k",
                bitrateKbps = 25_000,
            ),
    )

class SessionStateEngineTrackingIgnoreTest :
    FunSpec({
        test("discardSessionsForUsers evicts live streams without writing playback_history and preserves other users") {
            makeTestEnv().use { env ->
                env.seedServer()
                val probe =
                    env.users
                        .upsert(
                            UserRecord(
                                id = "u-probe",
                                serverId = IGNORE_TEST_SERVER_ID,
                                externalUserId = "ext-probe",
                                username = "probe",
                                createdAtMs = env.nowMs,
                                updatedAtMs = env.nowMs,
                            ),
                        ).shouldBeRight()
                val alice =
                    env.users
                        .upsert(
                            UserRecord(
                                id = "u-alice",
                                serverId = IGNORE_TEST_SERVER_ID,
                                externalUserId = "ext-alice",
                                username = "alice",
                                createdAtMs = env.nowMs,
                                updatedAtMs = env.nowMs,
                            ),
                        ).shouldBeRight()

                val engine = env.createEngine(minPlayDurationSeconds = 10)
                engine
                    .reconcile(
                        listOf(
                            snap("ext-probe", "probe", "sk-probe", "rk-1", viewOffsetMs = 10_000L),
                            snap("ext-alice", "alice", "sk-alice", "rk-2", viewOffsetMs = 10_000L),
                        ),
                        ReconcileTrigger.PERIODIC,
                    ).shouldBeRight()

                // Advance well beyond minPlayDurationSeconds
                env.nowMs += 120_000L
                engine
                    .reconcile(
                        listOf(
                            snap("ext-probe", "probe", "sk-probe", "rk-1", viewOffsetMs = 130_000L),
                            snap("ext-alice", "alice", "sk-alice", "rk-2", viewOffsetMs = 130_000L),
                        ),
                        ReconcileTrigger.PERIODIC,
                    ).shouldBeRight()

                // Mark probe ignored and discard its live session
                env.users.updateTrackingIgnored(probe.id, ignored = true, updatedAtMs = env.nowMs).shouldBeRight()
                val evicted = engine.discardSessionsForUsers(IGNORE_TEST_SERVER_ID, setOf(probe.id)).shouldBeRight()

                evicted.shouldHaveSize(1)
                val stopped = evicted.single()
                stopped.session.userId shouldBe probe.id
                stopped.historyRecord.shouldBeNull()
                stopped.mergedIntoHistory.shouldBeFalse()
                stopped.suppressStopWebhook.shouldBeTrue()
                stopped.reason shouldBe StopReason.EXPLICIT_STOP

                // Probe is gone from DB and memory; Alice stays tracked
                engine.currentSessions().map { it.userId } shouldContainExactly listOf(alice.id)
                env.sessions.findAll().shouldBeRight().map { it.userId } shouldContainExactly listOf(alice.id)
                // Zero playback_history rows written for probe!
                env.history.query(HistoryFilter()).shouldBeRight().items.shouldBeEmpty()

                // Empty userIds or no matching sessions returns empty list cleanly
                engine.discardSessionsForUsers(IGNORE_TEST_SERVER_ID, emptySet()).shouldBeRight().shouldBeEmpty()
                engine.discardSessionsForUsers(IGNORE_TEST_SERVER_ID, setOf(probe.id)).shouldBeRight().shouldBeEmpty()
            }
        }

        test("in-flight reconcile race guard refuses to resurrect an ignored user after discardSessionsForUsers") {
            makeTestEnv().use { env ->
                env.seedServer()
                val probe =
                    env.users
                        .upsert(
                            UserRecord(
                                id = "u-probe",
                                serverId = IGNORE_TEST_SERVER_ID,
                                externalUserId = "ext-probe",
                                username = "probe",
                                createdAtMs = env.nowMs,
                                updatedAtMs = env.nowMs,
                            ),
                        ).shouldBeRight()

                // Simulate a stale pre-lookup outside mutex returning trackingIgnored=false right before toggle
                val stalePreLookupUserRepo =
                    object : UserRepository by env.users {
                        override suspend fun findByExternalId(
                            serverId: String,
                            externalUserId: String,
                        ): Either<MiruError.PersistenceError, UserRecord?> =
                            env.users.findByExternalId(serverId, externalUserId).map { rec ->
                                rec?.copy(trackingIgnored = false)
                            }
                    }

                val engine = env.createEngine(userRepo = stalePreLookupUserRepo)
                // Prime recovered=true with an empty pass
                engine.reconcile(emptyList(), ReconcileTrigger.PERIODIC).shouldBeRight()

                // Admin flips trackingIgnored=true in DB before the stale reconcile reaches handleNewSnapshot
                env.users.updateTrackingIgnored(probe.id, ignored = true, updatedAtMs = env.nowMs + 1_000L).shouldBeRight()

                val events =
                    engine
                        .reconcile(
                            listOf(snap("ext-probe", "probe", "sk-probe", "rk-1")),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()

                events.shouldBeEmpty()
                engine.currentSessions().shouldBeEmpty()
                env.sessions.findAll().shouldBeRight().shouldBeEmpty()
                env.history.query(HistoryFilter()).shouldBeRight().items.shouldBeEmpty()
            }
        }

        test("Plex placeholder '1' fallback in SessionStateEngine refuses to track when matched admin is ignored") {
            makeTestEnv().use { env ->
                env.seedServer()
                env.users
                    .upsert(
                        UserRecord(
                            id = "u-admin",
                            serverId = IGNORE_TEST_SERVER_ID,
                            externalUserId = "12345678",
                            username = "owner",
                            isAdmin = true,
                            createdAtMs = env.nowMs,
                            updatedAtMs = env.nowMs,
                            trackingIgnored = true,
                        ),
                    ).shouldBeRight()

                val engine = env.createEngine()
                val events =
                    engine
                        .reconcile(
                            listOf(snap(externalUserId = "1", username = "owner", sessionKey = "sk-owner", ratingKey = "rk-1")),
                            ReconcileTrigger.PERIODIC,
                        ).shouldBeRight()

                events.shouldBeEmpty()
                engine.currentSessions().shouldBeEmpty()
                env.sessions.findAll().shouldBeRight().shouldBeEmpty()
            }
        }

        test("belt-and-suspenders handleMissingSession discards rather than finalizes when user becomes ignored") {
            makeTestEnv().use { env ->
                env.seedServer()
                val probe =
                    env.users
                        .upsert(
                            UserRecord(
                                id = "u-probe",
                                serverId = IGNORE_TEST_SERVER_ID,
                                externalUserId = "ext-probe",
                                username = "probe",
                                createdAtMs = env.nowMs,
                                updatedAtMs = env.nowMs,
                            ),
                        ).shouldBeRight()

                val engine = env.createEngine(minPlayDurationSeconds = 5)
                engine.reconcile(listOf(snap("ext-probe", "probe", "sk-1", "rk-1")), ReconcileTrigger.PERIODIC).shouldBeRight()

                // Flip ignored in DB without calling discardSessionsForUsers, then stream disappears
                env.nowMs += 60_000L
                env.users.updateTrackingIgnored(probe.id, ignored = true, updatedAtMs = env.nowMs).shouldBeRight()
                val events = engine.reconcile(emptyList(), ReconcileTrigger.PERIODIC).shouldBeRight()

                events.shouldHaveSize(1)
                val stopped = events.single().shouldBeInstanceOf<SessionEvent.SessionStopped>()
                stopped.historyRecord.shouldBeNull()
                stopped.suppressStopWebhook.shouldBeTrue()
                env.history.query(HistoryFilter()).shouldBeRight().items.shouldBeEmpty()
                env.sessions.findAll().shouldBeRight().shouldBeEmpty()
            }
        }

        test("unrecovered DB-only discard bumps sessionSetVersion so LiveActiveSessionRepository clears unloaded cache") {
            makeTestEnv().use { env ->
                env.seedServer()
                val probe =
                    env.users
                        .upsert(
                            UserRecord(
                                id = "u-probe",
                                serverId = IGNORE_TEST_SERVER_ID,
                                externalUserId = "ext-probe",
                                username = "probe",
                                createdAtMs = env.nowMs,
                                updatedAtMs = env.nowMs,
                            ),
                        ).shouldBeRight()

                // Seed a persisted session directly in DB (simulating an unrecovered engine at startup)
                val persisted =
                    ActiveSessionRecord(
                        serverId = IGNORE_TEST_SERVER_ID,
                        sessionKey = "sk-stale",
                        sessionId = "sid-stale",
                        userId = probe.id,
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-stale",
                                mediaType = "movie",
                                title = "Stale Movie",
                                durationMs = 600_000L,
                            ),
                        viewOffsetMs = 60_000L,
                        state = "playing",
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Web"),
                        startedAtMs = env.nowMs - 60_000L,
                        lastSeenAtMs = env.nowMs,
                    )
                env.sessions.upsert(persisted).shouldBeRight()

                val engine = env.createEngine()
                val liveRepo =
                    LiveActiveSessionRepository(
                        delegate = env.sessions,
                        engines = listOf(engine),
                        mediaServerRepository = env.servers,
                    )

                // Prime LiveActiveSessionRepository.unloaded cache
                liveRepo.findAll().shouldBeRight().shouldHaveSize(1)
                val versionBefore = engine.sessionSetVersion()

                val discarded = engine.discardSessionsForUsers(IGNORE_TEST_SERVER_ID, setOf(probe.id)).shouldBeRight()
                discarded.shouldHaveSize(1)
                (engine.sessionSetVersion() > versionBefore).shouldBeTrue()
                // LiveActiveSessionRepository immediately observes the eviction without stale unloaded rows
                liveRepo.findAll().shouldBeRight().shouldBeEmpty()
            }
        }

        test("ensureRecovered purges persisted active_sessions for ignored users without finalizing history") {
            makeTestEnv().use { env ->
                env.seedServer()
                val probe =
                    env.users
                        .upsert(
                            UserRecord(
                                id = "u-probe",
                                serverId = IGNORE_TEST_SERVER_ID,
                                externalUserId = "ext-probe",
                                username = "probe",
                                createdAtMs = env.nowMs,
                                updatedAtMs = env.nowMs,
                                trackingIgnored = true,
                            ),
                        ).shouldBeRight()
                env.sessions
                    .upsert(
                        ActiveSessionRecord(
                            serverId = IGNORE_TEST_SERVER_ID,
                            sessionKey = "sk-crash",
                            sessionId = "sid-crash",
                            userId = probe.id,
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "rk-crash",
                                    mediaType = "movie",
                                    title = "Crash Movie",
                                    durationMs = 600_000L,
                                ),
                            viewOffsetMs = 120_000L,
                            state = "playing",
                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                            player = PlayerRecord(playerName = "Web"),
                            startedAtMs = env.nowMs - 120_000L,
                            lastSeenAtMs = env.nowMs,
                        ),
                    ).shouldBeRight()

                val engine = env.createEngine(minPlayDurationSeconds = 5)
                // Read-only startup recovery queues pendingDisallowedKeys and excludes ignored session from tracked
                engine.recoverFromPersistence().shouldBeRight()
                engine.currentSessions().shouldBeEmpty()

                // First reconcile purges the persisted row without writing playback_history
                val events = engine.reconcile(emptyList(), ReconcileTrigger.PERIODIC).shouldBeRight()
                events.shouldBeEmpty()
                env.sessions.findAll().shouldBeRight().shouldBeEmpty()
                env.history.query(HistoryFilter()).shouldBeRight().items.shouldBeEmpty()
            }
        }

        test("SessionWebhookSource suppresses PlaybackStopped on mid-stream ignore while cleaning internal state") {
            runTest(UnconfinedTestDispatcher()) {
                makeTestEnv().use { env ->
                    env.seedServer()
                    val probe =
                        env.users
                            .upsert(
                                UserRecord(
                                    id = "u-probe",
                                    serverId = IGNORE_TEST_SERVER_ID,
                                    externalUserId = "ext-probe",
                                    username = "probe",
                                    createdAtMs = env.nowMs,
                                    updatedAtMs = env.nowMs,
                                ),
                            ).shouldBeRight()

                    val emitter = RecordingWebhookEmitter()
                    val concurrentSyncs = mutableListOf<Triple<String, Int, Boolean>>()
                    val bandwidthSyncs = mutableListOf<Triple<String, Int, Int>>()
                    val webhookSource =
                        SessionWebhookSource(
                            emitter = emitter,
                            onConcurrentStreamsChanged = { uid, count, isStop ->
                                concurrentSyncs += Triple(uid, count, isStop)
                            },
                            onBandwidthChanged = { sid, wan, total ->
                                bandwidthSyncs += Triple(sid, wan, total)
                            },
                        )

                    val engine = env.createEngine()
                    val collector =
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            engine.sessionEvents.collect { event ->
                                webhookSource.onSessionEvent(event, engine.currentSessions())
                            }
                        }

                    // Start 2 high-bandwidth 4K transcode streams (elevating concurrent + bandwidth trackers)
                    engine
                        .reconcile(
                            listOf(
                                snap("ext-probe", "probe", "sk-1", "rk-1"),
                                snap("ext-probe", "probe", "sk-2", "rk-2"),
                            ),
                            ReconcileTrigger.PERIODIC,
                        ).shouldBeRight()
                    yield()

                    emitter.events.any { it is WebhookEvent.PlaybackStarted }.shouldBeTrue()
                    val countBeforeEvict = emitter.events.size

                    // Evict mid-stream -> PlaybackStopped & PlaybackWatched MUST be suppressed, internal trackers synced
                    env.users.updateTrackingIgnored(probe.id, ignored = true, updatedAtMs = env.nowMs + 30_000L).shouldBeRight()
                    val discardedEvents = engine.discardSessionsForUsers(IGNORE_TEST_SERVER_ID, setOf(probe.id)).shouldBeRight()
                    yield()

                    val eventsAfterEvict = emitter.events.drop(countBeforeEvict)
                    eventsAfterEvict.filterIsInstance<WebhookEvent.PlaybackStopped>().shouldBeEmpty()
                    eventsAfterEvict.filterIsInstance<WebhookEvent.PlaybackWatched>().shouldBeEmpty()
                    concurrentSyncs.any { it.first == probe.id && it.second == 0 && it.third }.shouldBeTrue()
                    bandwidthSyncs.any { it.first == IGNORE_TEST_SERVER_ID && it.third == 0 }.shouldBeTrue()
                    discardedEvents.all { it.suppressStopWebhook && it.historyRecord == null }.shouldBeTrue()

                    collector.cancel()
                }
            }
        }

        test("mid-stream discard clears StreamGuardrailEvaluator paused-timer and triggered state") {
            makeTestEnv().use { env ->
                runTest(UnconfinedTestDispatcher()) {
                    env.seedServer()
                    val probe =
                        env.users
                            .upsert(
                                UserRecord(
                                    id = "u-probe",
                                    serverId = IGNORE_TEST_SERVER_ID,
                                    externalUserId = "ext-probe",
                                    username = "probe",
                                    createdAtMs = env.nowMs,
                                    updatedAtMs = env.nowMs,
                                ),
                            ).shouldBeRight()
                    val engine = env.createEngine()
                    val evaluator = StreamGuardrailEvaluator()
                    val rules =
                        mapOf(
                            GuardrailRuleType.PAUSED_TIMEOUT to
                                EffectiveGuardrailRule(
                                    ruleType = GuardrailRuleType.PAUSED_TIMEOUT,
                                    mode = GuardrailMode.ENFORCE,
                                    threshold = 1,
                                    message = "Paused too long",
                                ),
                        )

                    // Start paused session and advance past paused threshold so evaluator records pausedSinceMs + triggered
                    engine
                        .reconcile(
                            listOf(snap("ext-probe", "probe", "sk-1", "rk-1", state = PlaybackState.PAUSED)),
                            ReconcileTrigger.PERIODIC,
                        ).shouldBeRight()
                    evaluator.evaluate(engine.currentSessions(), rules, env.nowMs).shouldBeEmpty()
                    env.nowMs += 90_000L
                    evaluator.evaluate(engine.currentSessions(), rules, env.nowMs).shouldHaveSize(1)

                    // Discard mid-stream and pass SessionStopped key to evaluator.onSessionStopped
                    env.users.updateTrackingIgnored(probe.id, ignored = true, updatedAtMs = env.nowMs).shouldBeRight()
                    val discarded = engine.discardSessionsForUsers(IGNORE_TEST_SERVER_ID, setOf(probe.id)).shouldBeRight()
                    discarded.shouldHaveSize(1)
                    discarded.forEach { evaluator.onSessionStopped(it.key) }

                    // Re-enable tracking and resume same (sessionKey, ratingKey) paused: must start a fresh timer (0 triggers immediately)
                    env.users.updateTrackingIgnored(probe.id, ignored = false, updatedAtMs = env.nowMs + 1_000L).shouldBeRight()
                    env.nowMs += 2_000L
                    engine
                        .reconcile(
                            listOf(snap("ext-probe", "probe", "sk-1", "rk-1", state = PlaybackState.PAUSED)),
                            ReconcileTrigger.PERIODIC,
                        ).shouldBeRight()
                    evaluator.evaluate(engine.currentSessions(), rules, env.nowMs).shouldBeEmpty()
                }
            }
        }

        test("MediaUserSyncService preserves trackingIgnored across sync, upstream revocation, and re-invite") {
            makeTestEnv().use { env ->
                env.seedServer()
                var rosterUsers =
                    listOf(
                        MediaUser(externalId = "ext-probe", username = "probe", displayName = "Probe Bot", isAdmin = false),
                    )
                val rosterAdapter =
                    object : MediaServerAdapter, UserRosterCapability {
                        override val serverType: String = "plex"

                        override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = error("unused")

                        override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = error("unused")

                        override fun mediaArtworkPath(
                            ratingKey: String,
                            isBackdrop: Boolean,
                        ): String? = null

                        override suspend fun fetchArtwork(
                            path: String,
                            width: Int?,
                            height: Int?,
                        ): Either<MiruError, ArtworkData> = error("unused")

                        override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = rosterUsers.right()

                        override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> =
                            MediaUserRoster(users = rosterUsers, complete = true).right()
                    }
                val syncService =
                    MediaUserSyncService(
                        adapter = rosterAdapter,
                        serverIdProvider = { IGNORE_TEST_SERVER_ID.right() },
                        userRepository = env.users,
                        clock = { env.nowMs },
                        enablePeriodicLoop = false,
                    )

                // Initial sync creates user with trackingIgnored=false
                syncService.syncOnce().shouldBeRight() shouldBe 1
                val created = env.users.findByExternalId(IGNORE_TEST_SERVER_ID, "ext-probe").shouldBeRight().shouldNotBeNull()
                created.trackingIgnored.shouldBeFalse()

                // Admin sets trackingIgnored=true
                env.users.updateTrackingIgnored(created.id, ignored = true, updatedAtMs = env.nowMs + 1_000L).shouldBeRight()

                // Next roster sync keeps trackingIgnored=true
                env.nowMs += 5_000L
                syncService.syncOnce().shouldBeRight() shouldBe 1
                env.users.findById(created.id).shouldBeRight().shouldNotBeNull().trackingIgnored.shouldBeTrue()

                // Upstream revokes user access -> deactivatedAtMs set, trackingIgnored STILL true
                env.nowMs += 5_000L
                rosterUsers = emptyList()
                syncService.syncOnce().shouldBeRight() shouldBe 0
                val revoked = env.users.findById(created.id).shouldBeRight().shouldNotBeNull()
                revoked.isDeactivated.shouldBeTrue()
                revoked.trackingIgnored.shouldBeTrue()

                // Upstream re-invites user -> deactivatedAtMs cleared, trackingIgnored STILL true
                env.nowMs += 5_000L
                rosterUsers =
                    listOf(
                        MediaUser(externalId = "ext-probe", username = "probe", displayName = "Probe Bot", isAdmin = false),
                    )
                syncService.syncOnce().shouldBeRight() shouldBe 1
                val reinvited = env.users.findById(created.id).shouldBeRight().shouldNotBeNull()
                reinvited.isDeactivated.shouldBeFalse()
                reinvited.trackingIgnored.shouldBeTrue()
            }
        }

        test("handleOngoingSnapshot discards tracked session without history when STOPPED arrives after user becomes ignored") {
            makeTestEnv().use { env ->
                env.seedServer()
                val probe =
                    env.users
                        .upsert(
                            UserRecord(
                                id = "u-probe",
                                serverId = IGNORE_TEST_SERVER_ID,
                                externalUserId = "ext-probe",
                                username = "probe",
                                createdAtMs = env.nowMs,
                                updatedAtMs = env.nowMs,
                            ),
                        ).shouldBeRight()
                val engine = env.createEngine(minPlayDurationSeconds = 5)

                // Track active session long enough to exceed minPlayDurationSeconds
                engine.reconcile(listOf(snap("ext-probe", "probe", "sk-1", "rk-1")), ReconcileTrigger.PERIODIC).shouldBeRight()
                engine.currentSessions().shouldHaveSize(1)

                // User becomes ignored right before a concurrent poll with state=STOPPED enters mutex
                env.nowMs += 60_000L
                env.users.updateTrackingIgnored(probe.id, ignored = true, updatedAtMs = env.nowMs).shouldBeRight()
                val events =
                    engine
                        .reconcile(
                            listOf(snap("ext-probe", "probe", "sk-1", "rk-1", state = PlaybackState.STOPPED)),
                            ReconcileTrigger.NOTIFICATION,
                        ).shouldBeRight()

                val stopped = events.single().shouldBeInstanceOf<SessionEvent.SessionStopped>()
                stopped.historyRecord.shouldBeNull()
                stopped.suppressStopWebhook.shouldBeTrue()
                engine.currentSessions().shouldBeEmpty()
                env.sessions.findAll().shouldBeRight().shouldBeEmpty()
                env.history.query(HistoryFilter(userId = probe.id)).shouldBeRight().items.shouldBeEmpty()
            }
        }

        test("reconcile snapshots ignored users outside the active write transaction instead of per session") {
            makeTestEnv().use { env ->
                env.seedServer()
                var ignoredCallsInWriteTx = 0
                var ignoredCallsOutsideTx = 0
                val trackingEngine =
                    SessionStateEngine(
                        serverIdProvider = { IGNORE_TEST_SERVER_ID.right() },
                        userRepository = env.users,
                        activeSessionRepository = env.sessions,
                        playbackHistoryRepository = env.history,
                        transactionRunner = env.tx,
                        clock = { env.nowMs },
                        ignoredUserIdsProvider = { serverId ->
                            if (app.hononeko.miru.persistence.port.isInActiveWriteTransaction()) {
                                ignoredCallsInWriteTx += 1
                            } else {
                                ignoredCallsOutsideTx += 1
                            }
                            env.users
                                .findAllTrackingIgnored()
                                .getOrNull()
                                .orEmpty()
                                .filter { it.serverId == serverId }
                                .mapTo(HashSet()) { it.id }
                        },
                    )

                trackingEngine
                    .reconcile(
                        listOf(
                            snap("ext-1", "alice", "sk-1", "rk-1"),
                            snap("ext-2", "bob", "sk-2", "rk-2"),
                            snap("ext-3", "carol", "sk-3", "rk-3"),
                        ),
                        ReconcileTrigger.PERIODIC,
                    ).shouldBeRight()
                ignoredCallsInWriteTx shouldBe 0
                (ignoredCallsOutsideTx >= 1) shouldBe true
            }
        }
    })
