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
import app.hononeko.miru.config.MiruFeature
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

private fun gatedSnapshot(
    ratingKey: String,
    mediaType: MediaType,
    sessionKey: String? = "sk-$ratingKey",
    sessionId: String? = "sid-$ratingKey",
    state: PlaybackState = PlaybackState.PLAYING,
): ActiveStreamSnapshot =
    ActiveStreamSnapshot(
        sessionId = sessionId,
        sessionKey = sessionKey,
        state = state,
        viewOffsetMs = 10_000L,
        media =
            StreamMedia(
                ratingKey = ratingKey,
                mediaType = mediaType,
                title = "Title $ratingKey",
                grandparentTitle = if (mediaType == MediaType.LIVE_TV) "ESPN HD" else null,
                durationMs = if (mediaType == MediaType.LIVE_TV) null else 120_000L,
            ),
        user = StreamUser(externalId = "u-1", username = "alice"),
        player = StreamPlayer(machineIdentifier = "p-1", product = "Apple TV", location = StreamLocation.LAN, isLocal = true),
        technical = StreamTechnicalInfo(decision = StreamDecision.DIRECT_PLAY),
    )

private class RecordingActiveSessionsSink : ActiveSessionsSink {
    var lastSnapshots: List<ActiveStreamSnapshot> = emptyList()
    var lastStopped: Set<StoppedPlayback> = emptySet()
    val delegatedPlayingEvents = mutableListOf<MediaServerEvent.PlayingEvent>()

    override suspend fun onSnapshots(
        snapshots: List<ActiveStreamSnapshot>,
        trigger: ReconcileTrigger,
        stopped: Set<StoppedPlayback>,
    ) {
        lastSnapshots = snapshots
        lastStopped = stopped
    }

    override suspend fun tryApplyPlayingEvent(event: MediaServerEvent.PlayingEvent): Boolean {
        delegatedPlayingEvents += event
        return false
    }
}

class FeatureGatedSessionFilterTest :
    FunSpec({
        test("drops disabled LIVE_TV and TRACK snapshots while preserving concurrent VOD streams") {
            val delegate = RecordingActiveSessionsSink()
            val filter = FeatureGatedSessionFilter(delegate = delegate, policy = MediaFeaturePolicy(emptySet()))

            filter.onSnapshots(
                snapshots =
                    listOf(
                        gatedSnapshot("m-1", MediaType.MOVIE, sessionKey = "sk-1"),
                        gatedSnapshot("tv-1", MediaType.LIVE_TV, sessionKey = "sk-2"),
                        gatedSnapshot("tr-1", MediaType.TRACK, sessionKey = "sk-3"),
                    ),
                trigger = ReconcileTrigger.PERIODIC,
                stopped = emptySet(),
            )

            delegate.lastSnapshots.map { it.media.ratingKey } shouldContainExactly listOf("m-1")
            delegate.lastStopped shouldContainExactly
                setOf(
                    StoppedPlayback(sessionKey = "sk-2", ratingKey = null),
                    StoppedPlayback(sessionKey = "sk-3", ratingKey = null),
                )
        }

        test("passes TRACK snapshots through when MiruFeature.MUSIC is enabled and suppresses MOVIE -> TRACK when disabled") {
            val delegate = RecordingActiveSessionsSink()
            val musicEnabledFilter =
                FeatureGatedSessionFilter(
                    delegate = delegate,
                    policy = MediaFeaturePolicy(setOf(MiruFeature.MUSIC)),
                )

            musicEnabledFilter.onSnapshots(
                snapshots =
                    listOf(
                        gatedSnapshot("m-1", MediaType.MOVIE, sessionKey = "sk-1"),
                        gatedSnapshot("tr-1", MediaType.TRACK, sessionKey = "sk-2"),
                        gatedSnapshot("tv-1", MediaType.LIVE_TV, sessionKey = "sk-3"),
                    ),
                trigger = ReconcileTrigger.NOTIFICATION,
                stopped = emptySet(),
            )
            delegate.lastSnapshots.map { it.media.ratingKey } shouldContainExactly listOf("m-1", "tr-1")
            delegate.lastStopped shouldContainExactly setOf(StoppedPlayback(sessionKey = "sk-3", ratingKey = null))

            val musicDisabledFilter =
                FeatureGatedSessionFilter(delegate = delegate, policy = MediaFeaturePolicy(emptySet()))

            // MOVIE -> TRACK on same sessionKey finalizes prior MOVIE immediately and absorbs WebSocket ticks
            musicDisabledFilter.onSnapshots(
                snapshots = listOf(gatedSnapshot("tr-2", MediaType.TRACK, sessionKey = "shared-plexamp")),
                trigger = ReconcileTrigger.NOTIFICATION,
                stopped = emptySet(),
            )
            delegate.lastSnapshots.shouldBeEmpty()
            delegate.lastStopped shouldContainExactly setOf(StoppedPlayback(sessionKey = "shared-plexamp", ratingKey = null))

            val trackTick =
                MediaServerEvent.PlayingEvent(
                    sessionKey = "shared-plexamp",
                    ratingKey = "tr-2",
                    state = PlaybackState.PLAYING,
                    viewOffsetMs = 30_000L,
                )
            musicDisabledFilter.tryApplyPlayingEvent(trackTick) shouldBe true
            delegate.delegatedPlayingEvents.shouldBeEmpty()

            val trackStop =
                MediaServerEvent.PlayingEvent(
                    sessionKey = "shared-plexamp",
                    ratingKey = "tr-2",
                    state = PlaybackState.STOPPED,
                )
            musicDisabledFilter.tryApplyPlayingEvent(trackStop) shouldBe true
            delegate.delegatedPlayingEvents.shouldBeEmpty()

            // TRACK -> MOVIE on same sessionKey passes through again
            musicDisabledFilter.onSnapshots(
                snapshots = listOf(gatedSnapshot("m-2", MediaType.MOVIE, sessionKey = "shared-plexamp")),
                trigger = ReconcileTrigger.NOTIFICATION,
                stopped = emptySet(),
            )
            delegate.lastSnapshots.map { it.media.ratingKey } shouldContainExactly listOf("m-2")
            delegate.lastStopped.shouldBeEmpty()
        }

        test("passes LIVE_TV snapshots through when MiruFeature.LIVE_TV is enabled") {
            val delegate = RecordingActiveSessionsSink()
            val filter =
                FeatureGatedSessionFilter(
                    delegate = delegate,
                    policy = MediaFeaturePolicy(setOf(MiruFeature.LIVE_TV)),
                )

            filter.onSnapshots(
                snapshots = listOf(gatedSnapshot("tv-1", MediaType.LIVE_TV, sessionKey = "sk-tv")),
                trigger = ReconcileTrigger.NOTIFICATION,
                stopped = emptySet(),
            )

            delegate.lastSnapshots.map { it.media.ratingKey } shouldContainExactly listOf("tv-1")
            delegate.lastStopped.shouldBeEmpty()
        }

        test("appends StoppedPlayback on MOVIE -> LIVE_TV transition using sessionKey or sessionId fallback") {
            val delegate = RecordingActiveSessionsSink()
            val filter = FeatureGatedSessionFilter(delegate = delegate, policy = MediaFeaturePolicy(emptySet()))

            // Same sessionKey switches from MOVIE to LIVE_TV (only LIVE_TV present now -> finalize prior MOVIE immediately)
            filter.onSnapshots(
                snapshots = listOf(gatedSnapshot("tv-live", MediaType.LIVE_TV, sessionKey = "shared-sk")),
                trigger = ReconcileTrigger.NOTIFICATION,
                stopped = emptySet(),
            )
            delegate.lastSnapshots.shouldBeEmpty()
            delegate.lastStopped shouldContainExactly setOf(StoppedPlayback(sessionKey = "shared-sk", ratingKey = null))

            // If an allowed stream also shares the same sessionKey, do NOT emit synthetic stop for that key
            filter.onSnapshots(
                snapshots =
                    listOf(
                        gatedSnapshot("m-still", MediaType.MOVIE, sessionKey = "shared-sk"),
                        gatedSnapshot("tv-other", MediaType.LIVE_TV, sessionKey = "shared-sk"),
                    ),
                trigger = ReconcileTrigger.NOTIFICATION,
                stopped = emptySet(),
            )
            delegate.lastSnapshots.map { it.media.ratingKey } shouldContainExactly listOf("m-still")
            delegate.lastStopped.shouldBeEmpty()

            // Fallback to sessionId when sessionKey is null
            filter.onSnapshots(
                snapshots = listOf(gatedSnapshot("tv-jf", MediaType.LIVE_TV, sessionKey = null, sessionId = "jf-sess-9")),
                trigger = ReconcileTrigger.PERIODIC,
                stopped = emptySet(),
            )
            delegate.lastStopped shouldContainExactly setOf(StoppedPlayback(sessionKey = "jf-sess-9", ratingKey = null))
        }

        test("absorbs WebSocket PlayingEvents for suppressed streams and clears suppression on STOPPED or empty poll") {
            val delegate = RecordingActiveSessionsSink()
            val filter = FeatureGatedSessionFilter(delegate = delegate, policy = MediaFeaturePolicy(emptySet()))

            filter.onSnapshots(
                snapshots = listOf(gatedSnapshot("tv-1", MediaType.LIVE_TV, sessionKey = "sk-tv")),
                trigger = ReconcileTrigger.PERIODIC,
                stopped = emptySet(),
            )

            // Suppressed PLAYING tick is absorbed without reaching delegate
            val suppressedTick =
                MediaServerEvent.PlayingEvent(
                    sessionKey = "sk-tv",
                    ratingKey = "tv-1",
                    state = PlaybackState.PLAYING,
                    viewOffsetMs = 20_000L,
                )
            filter.tryApplyPlayingEvent(suppressedTick) shouldBe true
            delegate.delegatedPlayingEvents.shouldBeEmpty()

            // Unrelated PLAYING tick is forwarded to delegate
            val allowedTick =
                MediaServerEvent.PlayingEvent(
                    sessionKey = "sk-vod",
                    ratingKey = "m-1",
                    state = PlaybackState.PLAYING,
                    viewOffsetMs = 5_000L,
                )
            filter.tryApplyPlayingEvent(allowedTick) shouldBe false
            delegate.delegatedPlayingEvents shouldContainExactly listOf(allowedTick)

            // STOPPED event for suppressed stream is absorbed and removes suppression
            val stopEvent =
                MediaServerEvent.PlayingEvent(
                    sessionKey = "sk-tv",
                    ratingKey = "tv-1",
                    state = PlaybackState.STOPPED,
                )
            filter.tryApplyPlayingEvent(stopEvent) shouldBe true
            delegate.delegatedPlayingEvents shouldContainExactly listOf(allowedTick)

            // Subsequent PLAYING event on same sessionKey now passes through (e.g. tuned back to VOD)
            val resumedVod =
                MediaServerEvent.PlayingEvent(
                    sessionKey = "sk-tv",
                    ratingKey = "tv-1",
                    state = PlaybackState.PLAYING,
                )
            filter.tryApplyPlayingEvent(resumedVod) shouldBe false
            delegate.delegatedPlayingEvents shouldContainExactly listOf(allowedTick, resumedVod)

            // Empty snapshot batch clears all suppressed keys
            filter.onSnapshots(
                snapshots = listOf(gatedSnapshot("tv-2", MediaType.LIVE_TV, sessionKey = "sk-tv-2")),
                trigger = ReconcileTrigger.PERIODIC,
                stopped = emptySet(),
            )
            filter.onSnapshots(emptyList(), ReconcileTrigger.PERIODIC, emptySet())
            filter.tryApplyPlayingEvent(
                MediaServerEvent.PlayingEvent(sessionKey = "sk-tv-2", ratingKey = "tv-2", state = PlaybackState.PLAYING),
            ) shouldBe false
        }
    })
