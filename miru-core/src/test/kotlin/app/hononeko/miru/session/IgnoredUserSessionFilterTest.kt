package app.hononeko.miru.session

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.LocalOwnerPolicy
import app.hononeko.miru.adapter.MediaDetailsCapability
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.TrackingIgnoredUsersSnapshot
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

private fun ignoreSnapshot(
    ratingKey: String,
    externalUserId: String,
    username: String = "user-$externalUserId",
    sessionKey: String? = "sk-$ratingKey",
    sessionId: String? = "sid-$ratingKey",
    state: PlaybackState = PlaybackState.PLAYING,
    anonymous: Boolean = false,
): ActiveStreamSnapshot =
    ActiveStreamSnapshot(
        sessionId = sessionId,
        sessionKey = sessionKey,
        state = state,
        viewOffsetMs = 15_000L,
        media =
            StreamMedia(
                ratingKey = ratingKey,
                mediaType = MediaType.MOVIE,
                title = "Movie $ratingKey",
                durationMs = 120_000L,
            ),
        user =
            if (anonymous) {
                StreamUser.fromIdentity(ViewerIdentity.AnonymousClient(clientKey = externalUserId, displayLabel = username))
            } else {
                StreamUser(externalId = externalUserId, username = username)
            },
        player = StreamPlayer(machineIdentifier = "p-1", product = "Apple TV", location = StreamLocation.LAN, isLocal = true),
        technical = StreamTechnicalInfo(decision = StreamDecision.DIRECT_PLAY),
    )

private fun ignoredUser(
    id: String,
    serverId: String = "srv-1",
    externalUserId: String,
    username: String,
    displayName: String? = null,
    isAdmin: Boolean = false,
    trackingIgnored: Boolean = true,
): UserRecord =
    UserRecord(
        id = id,
        serverId = serverId,
        externalUserId = externalUserId,
        username = username,
        displayName = displayName,
        isAdmin = isAdmin,
        createdAtMs = 1_000L,
        updatedAtMs = 1_000L,
        trackingIgnored = trackingIgnored,
    )

private class CapturingSink(
    var playingEventResult: Boolean = false,
) : ActiveSessionsSink {
    var onSnapshotsCalls: Int = 0
    var lastSnapshots: List<ActiveStreamSnapshot> = emptyList()
    var lastStopped: Set<StoppedPlayback> = emptySet()
    val delegatedEvents = mutableListOf<MediaServerEvent.PlayingEvent>()

    override suspend fun onSnapshots(
        snapshots: List<ActiveStreamSnapshot>,
        trigger: ReconcileTrigger,
        stopped: Set<StoppedPlayback>,
    ) {
        onSnapshotsCalls++
        lastSnapshots = snapshots
        lastStopped = stopped
    }

    override suspend fun tryApplyPlayingEvent(event: MediaServerEvent.PlayingEvent): Boolean {
        delegatedEvents += event
        return playingEventResult
    }
}

class IgnoredUserSessionFilterTest :
    FunSpec({
        context("SessionIgnorePolicy.NONE") {
            test("never reports active rules or ignores snapshots") {
                SessionIgnorePolicy.NONE.hasActiveRules("srv-1").shouldBeFalse()
                SessionIgnorePolicy.NONE.shouldIgnore("srv-1", ignoreSnapshot("m-1", "10")).shouldBeFalse()
            }
        }

        context("UserTrackingIgnorePolicy") {
            val plexOwnerPolicy: LocalOwnerPolicy = MediaServerProviderCatalog.PLEX_DESCRIPTOR.localOwnerPolicy!!

            test("matches ignored users by storageExternalId and skips servers with no ignored users") {
                val probe = ignoredUser(id = "u-probe", serverId = "srv-1", externalUserId = "ext-probe", username = "probe")
                val policy =
                    UserTrackingIgnorePolicy(
                        ignoredUsersProvider = { sid -> if (sid == "srv-1") listOf(probe) else emptyList() },
                    )

                policy.hasActiveRules("srv-1").shouldBeTrue()
                policy.hasActiveRules("srv-2").shouldBeFalse()
                policy.shouldIgnore("srv-1", ignoreSnapshot("m-1", "ext-probe")).shouldBeTrue()
                policy.shouldIgnore("srv-1", ignoreSnapshot("m-2", "ext-viewer")).shouldBeFalse()
                policy.shouldIgnore("srv-1", ignoreSnapshot("m-2b", "ext-probe", anonymous = true)).shouldBeFalse()
                policy.shouldIgnore("srv-2", ignoreSnapshot("m-3", "ext-probe")).shouldBeFalse()
            }

            test("Plex local owner placeholder '1' resolves to ignored admin and never fails open") {
                val ignoredAdmin =
                    ignoredUser(
                        id = "u-admin",
                        externalUserId = "12345678",
                        username = "owner",
                        displayName = "Server Owner",
                        isAdmin = true,
                        trackingIgnored = true,
                    )
                val regularViewer =
                    ignoredUser(
                        id = "u-friend",
                        externalUserId = "87654321",
                        username = "friend",
                        isAdmin = false,
                        trackingIgnored = false,
                    )
                val policy =
                    UserTrackingIgnorePolicy(
                        ignoredUsersProvider = { listOf(ignoredAdmin) },
                        localOwnerPolicy = plexOwnerPolicy,
                        allServerUsersProvider = { listOf(ignoredAdmin, regularViewer) },
                    )

                // Matching username or blank username both resolve to the ignored admin
                policy.shouldIgnore("srv-1", ignoreSnapshot("m-1", "1", username = "owner")).shouldBeTrue()
                policy.shouldIgnore("srv-1", ignoreSnapshot("m-2", "1", username = "")).shouldBeTrue()
                // Regular viewer is unaffected
                policy.shouldIgnore("srv-1", ignoreSnapshot("m-3", "87654321", username = "friend")).shouldBeFalse()
            }

            test("Plex placeholder '1' does not match a non-admin ignored user even with matching username") {
                val nonAdminIgnored =
                    ignoredUser(
                        id = "u-nonadmin",
                        externalUserId = "999",
                        username = "owner",
                        isAdmin = false,
                        trackingIgnored = true,
                    )
                val trackedAdmin =
                    ignoredUser(
                        id = "u-admin",
                        externalUserId = "100",
                        username = "owner",
                        isAdmin = true,
                        trackingIgnored = false,
                    )
                val policy =
                    UserTrackingIgnorePolicy(
                        ignoredUsersProvider = { listOf(nonAdminIgnored) },
                        localOwnerPolicy = plexOwnerPolicy,
                        allServerUsersProvider = { listOf(trackedAdmin, nonAdminIgnored) },
                    )

                policy.shouldIgnore("srv-1", ignoreSnapshot("m-1", "1", username = "owner")).shouldBeFalse()
            }

            test("Plex placeholder '1' disambiguates multiple admins using allServerUsersProvider") {
                val trackedAdmin =
                    ignoredUser(
                        id = "u-admin-1",
                        externalUserId = "100",
                        username = "alice",
                        isAdmin = true,
                        trackingIgnored = false,
                    )
                val ignoredAdmin =
                    ignoredUser(
                        id = "u-admin-2",
                        externalUserId = "200",
                        username = "bob",
                        isAdmin = true,
                        trackingIgnored = true,
                    )
                val policy =
                    UserTrackingIgnorePolicy(
                        ignoredUsersProvider = { listOf(ignoredAdmin) },
                        localOwnerPolicy = plexOwnerPolicy,
                        allServerUsersProvider = { listOf(trackedAdmin, ignoredAdmin) },
                    )

                policy.shouldIgnore("srv-1", ignoreSnapshot("m-1", "1", username = "alice")).shouldBeFalse()
                policy.shouldIgnore("srv-1", ignoreSnapshot("m-2", "1", username = "bob")).shouldBeTrue()
            }

            test("Plex placeholder '1' falls back to ignored admins when allServerUsersProvider is null") {
                val ignoredAdmin =
                    ignoredUser(
                        id = "u-admin",
                        externalUserId = "100",
                        username = "owner",
                        isAdmin = true,
                        trackingIgnored = true,
                    )
                val policy =
                    UserTrackingIgnorePolicy(
                        ignoredUsersProvider = { listOf(ignoredAdmin) },
                        localOwnerPolicy = plexOwnerPolicy,
                        allServerUsersProvider = null,
                    )

                policy.shouldIgnore("srv-1", ignoreSnapshot("m-1", "1", username = "owner")).shouldBeTrue()
            }
        }

        context("IgnoredUserSessionFilter") {
            test("fast-paths without calling shouldIgnore when server has no rules, empty snapshots, or unresolved serverId") {
                val delegate = CapturingSink()
                var shouldIgnoreCalls = 0
                val policy =
                    object : SessionIgnorePolicy {
                        override suspend fun hasActiveRules(serverId: String): Boolean = false

                        override suspend fun shouldIgnore(
                            serverId: String,
                            snapshot: ActiveStreamSnapshot,
                        ): Boolean {
                            shouldIgnoreCalls++
                            return true
                        }
                    }

                val filter =
                    IgnoredUserSessionFilter(
                        delegate = delegate,
                        serverIdProvider = { "srv-1".right() },
                        policy = policy,
                    )

                val snap = ignoreSnapshot("m-1", "ext-1")
                filter.onSnapshots(listOf(snap), ReconcileTrigger.PERIODIC, emptySet())
                delegate.lastSnapshots shouldContainExactly listOf(snap)
                shouldIgnoreCalls shouldBe 0

                filter.onSnapshots(emptyList(), ReconcileTrigger.PERIODIC, emptySet())
                delegate.lastSnapshots.shouldBeEmpty()
                shouldIgnoreCalls shouldBe 0

                val unresolvedFilter =
                    IgnoredUserSessionFilter(
                        delegate = delegate,
                        serverIdProvider = { MiruError.UpstreamUnavailable("plex", "offline").left() },
                        policy = policy,
                    )
                unresolvedFilter.onSnapshots(listOf(snap), ReconcileTrigger.PERIODIC, emptySet())
                delegate.lastSnapshots shouldContainExactly listOf(snap)
                shouldIgnoreCalls shouldBe 0
            }

            test("drops ignored snapshots, absorbs WS PlayingEvent ticks, and clearSuppressed resumes WS forwarding immediately") {
                val delegate = CapturingSink(playingEventResult = false)
                var ignoredIds = setOf("ext-probe")
                val policy =
                    object : SessionIgnorePolicy {
                        override suspend fun hasActiveRules(serverId: String): Boolean = ignoredIds.isNotEmpty()

                        override suspend fun shouldIgnore(
                            serverId: String,
                            snapshot: ActiveStreamSnapshot,
                        ): Boolean = snapshot.viewer.storageExternalId in ignoredIds
                    }
                val filter =
                    IgnoredUserSessionFilter(
                        delegate = delegate,
                        serverIdProvider = { "srv-1".right() },
                        policy = policy,
                    )

                val trackedSnap = ignoreSnapshot("m-1", "ext-alice", sessionKey = "sk-alice")
                val ignoredSnap = ignoreSnapshot("m-2", "ext-probe", sessionKey = "sk-probe")

                filter.onSnapshots(listOf(trackedSnap, ignoredSnap), ReconcileTrigger.PERIODIC, emptySet())
                delegate.lastSnapshots shouldContainExactly listOf(trackedSnap)
                // Dropped sessionKey with no kept session appends StoppedPlayback for device-scoped handoff
                delegate.lastStopped shouldContainExactly setOf(StoppedPlayback(sessionKey = "sk-probe", ratingKey = null))

                // PlayingEvent for suppressed (sk-probe, m-2) is absorbed without reaching delegate
                val suppressedTick =
                    MediaServerEvent.PlayingEvent(
                        sessionKey = "sk-probe",
                        ratingKey = "m-2",
                        state = PlaybackState.PLAYING,
                        viewOffsetMs = 20_000L,
                    )
                filter.tryApplyPlayingEvent(suppressedTick).shouldBeTrue()
                delegate.delegatedEvents.shouldBeEmpty()

                // PlayingEvent for tracked session delegates normally
                val trackedTick =
                    MediaServerEvent.PlayingEvent(
                        sessionKey = "sk-alice",
                        ratingKey = "m-1",
                        state = PlaybackState.PLAYING,
                        viewOffsetMs = 25_000L,
                    )
                filter.tryApplyPlayingEvent(trackedTick).shouldBeFalse()
                delegate.delegatedEvents shouldContainExactly listOf(trackedTick)

                // Mid-stream re-enable: clearSuppressed immediately lets the next WS tick forward to delegate
                ignoredIds = emptySet()
                filter.clearSuppressed()
                filter.tryApplyPlayingEvent(suppressedTick).shouldBeFalse()
                delegate.delegatedEvents shouldContainExactly listOf(trackedTick, suppressedTick)
            }

            test("STOPPED PlayingEvent absorbs and clears suppressed key, while shared sessionKey avoids bogus StoppedPlayback") {
                val delegate = CapturingSink()
                val policy =
                    object : SessionIgnorePolicy {
                        override suspend fun hasActiveRules(serverId: String): Boolean = true

                        override suspend fun shouldIgnore(
                            serverId: String,
                            snapshot: ActiveStreamSnapshot,
                        ): Boolean = snapshot.viewer.storageExternalId == "ext-probe"
                    }
                val filter =
                    IgnoredUserSessionFilter(
                        delegate = delegate,
                        serverIdProvider = { "srv-1".right() },
                        policy = policy,
                    )

                val keptShared = ignoreSnapshot("m-1", "ext-alice", sessionKey = "shared-sk")
                val droppedShared = ignoreSnapshot("m-2", "ext-probe", sessionKey = "shared-sk")
                val droppedStopped =
                    ignoreSnapshot("m-3", "ext-probe", sessionKey = "sk-ended", state = PlaybackState.STOPPED)

                filter.onSnapshots(listOf(keptShared, droppedShared, droppedStopped), ReconcileTrigger.NOTIFICATION, emptySet())
                delegate.lastSnapshots shouldContainExactly listOf(keptShared)
                // shared-sk has a kept snapshot, and droppedStopped is already STOPPED -> no extra StoppedPlayback
                delegate.lastStopped.shouldBeEmpty()

                // STOPPED event for (shared-sk, m-2) is absorbed and removes it from suppressedKeys
                val stopEvent =
                    MediaServerEvent.PlayingEvent(
                        sessionKey = "shared-sk",
                        ratingKey = "m-2",
                        state = PlaybackState.STOPPED,
                        viewOffsetMs = 0L,
                    )
                filter.tryApplyPlayingEvent(stopEvent).shouldBeTrue()
                delegate.delegatedEvents.shouldBeEmpty()

                // Subsequent event for same key is no longer suppressed and delegates
                filter.tryApplyPlayingEvent(stopEvent).shouldBeFalse()
                delegate.delegatedEvents shouldContainExactly listOf(stopEvent)
            }

            test("runs before ExcludedLibrarySessionFilter so ignored users skip upstream section lookups") {
                val sink = CapturingSink()
                val fetchedRatingKeys = mutableListOf<String>()
                val stubAdapter =
                    Proxy.newProxyInstance(
                        MediaServerAdapter::class.java.classLoader,
                        arrayOf(MediaServerAdapter::class.java, MediaDetailsCapability::class.java),
                    ) { proxy, method, args ->
                        when (method.name) {
                            "getServerType" -> "jellyfin"
                            "getMediaDetails" -> proxy
                            "fetchMediaSectionKey" -> {
                                val key = args[0] as String
                                fetchedRatingKeys += key
                                (if (key == "m-excluded") "sec-excl" else "sec-ok").right()
                            }

                            "toString" -> "StubAdapter"
                            else -> error("Unexpected adapter call: ${method.name}")
                        }
                    } as MediaServerAdapter

                val excludedFilter =
                    ExcludedLibrarySessionFilter(
                        delegate = sink,
                        serverIdProvider = { "srv-1".right() },
                        excludedSectionsProvider = { setOf("sec-excl") },
                        adapter = stubAdapter,
                    )
                val probe = ignoredUser(id = "u-probe", serverId = "srv-1", externalUserId = "ext-probe", username = "probe")
                val ignoredFilter =
                    IgnoredUserSessionFilter(
                        delegate = excludedFilter,
                        serverIdProvider = { "srv-1".right() },
                        policy = UserTrackingIgnorePolicy(ignoredUsersProvider = { listOf(probe) }),
                    )

                ignoredFilter.onSnapshots(
                    snapshots =
                        listOf(
                            ignoreSnapshot("m-ignored-user", "ext-probe"),
                            ignoreSnapshot("m-excluded", "ext-alice"),
                            ignoreSnapshot("m-kept", "ext-alice"),
                        ),
                    trigger = ReconcileTrigger.PERIODIC,
                    stopped = emptySet(),
                )

                // Ignored user's ratingKey was NEVER looked up via fetchMediaSectionKey
                fetchedRatingKeys shouldContainExactly listOf("m-excluded", "m-kept")
                sink.lastSnapshots.map { it.media.ratingKey } shouldContainExactly listOf("m-kept")
            }
        }

        context("TrackingIgnoredUsersSnapshot") {
            test("caches findAllTrackingIgnored across calls and reloads after invalidate()") {
                val queryCalls = AtomicInteger(0)
                var currentIgnored =
                    listOf(
                        ignoredUser(id = "u-1", serverId = "srv-1", externalUserId = "10", username = "bot1"),
                        ignoredUser(id = "u-2", serverId = "srv-2", externalUserId = "20", username = "bot2"),
                    )
                val stubRepo =
                    Proxy.newProxyInstance(
                        UserRepository::class.java.classLoader,
                        arrayOf(UserRepository::class.java),
                    ) { _, method, _ ->
                        when (method.name) {
                            "findAllTrackingIgnored" -> {
                                queryCalls.incrementAndGet()
                                currentIgnored.right()
                            }

                            "toString" -> "StubUserRepository"
                            else -> error("Unexpected UserRepository call: ${method.name}")
                        }
                    } as UserRepository

                val snapshot = TrackingIgnoredUsersSnapshot(stubRepo)
                snapshot.ignoredUsersForServer("srv-1").shouldBeRight().map { it.id } shouldContainExactly listOf("u-1")
                snapshot.ignoredUsersForServer("srv-2").shouldBeRight().map { it.id } shouldContainExactly listOf("u-2")
                snapshot.allIgnoredUsers().shouldBeRight().map { it.id } shouldContainExactly listOf("u-1", "u-2")
                queryCalls.get() shouldBe 1

                currentIgnored = listOf(ignoredUser(id = "u-2", serverId = "srv-2", externalUserId = "20", username = "bot2"))
                snapshot.invalidate()
                snapshot.ignoredUsersForServer("srv-1").shouldBeRight().shouldBeEmpty()
                snapshot.ignoredUsersForServer("srv-2").shouldBeRight().map { it.id } shouldContainExactly listOf("u-2")
                queryCalls.get() shouldBe 2
            }
        }
    })
