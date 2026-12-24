package app.hononeko.miru.session

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.MediaFeaturePolicy

/**
 * Decorator around [ActiveSessionsSink] that drops streams whose [MediaType] is disabled by
 * [MediaFeaturePolicy] before they reach library-exclusion lookups or [SessionStateEngine].
 *
 * - Absorbs WebSocket [MediaServerEvent.PlayingEvent] ticks matching a currently suppressed
 *   `(sessionKey, ratingKey)` pair so disabled playback does not amplify full `/status/sessions`
 *   HTTP polling.
 * - Appends [StoppedPlayback] for a suppressed session's `sessionKey` when no allowed snapshot
 *   shares that `sessionKey`, so `MOVIE -> LIVE_TV` or `MOVIE -> TRACK` transitions on the same
 *   client finalize the prior VOD session immediately without changing [ActiveSessionsSink] or
 *   [SessionStateEngine].
 */
class FeatureGatedSessionFilter(
    private val delegate: ActiveSessionsSink,
    private val isMediaTypeAllowed: (MediaType) -> Boolean,
) : ActiveSessionsSink {
    constructor(
        delegate: ActiveSessionsSink,
        policy: MediaFeaturePolicy,
    ) : this(
        delegate = delegate,
        isMediaTypeAllowed = policy::isSessionMediaTypeAllowed,
    )

    private val lock = Any()
    private var suppressedKeys: Set<Pair<String, String>> = emptySet()

    override suspend fun onSnapshots(
        snapshots: List<ActiveStreamSnapshot>,
        trigger: ReconcileTrigger,
        stopped: Set<StoppedPlayback>,
    ) {
        if (snapshots.isEmpty()) {
            synchronized(lock) { suppressedKeys = emptySet() }
            delegate.onSnapshots(snapshots, trigger, stopped)
            return
        }

        val kept = ArrayList<ActiveStreamSnapshot>(snapshots.size)
        val nextSuppressed = LinkedHashSet<Pair<String, String>>()
        val droppedSessionKeys = LinkedHashSet<String>()
        val keptSessionKeys = HashSet<String>(snapshots.size)

        for (snapshot in snapshots) {
            val sessionKey = (snapshot.sessionKey ?: snapshot.sessionId)?.trim()?.takeIf { it.isNotEmpty() }
            if (isMediaTypeAllowed(snapshot.media.mediaType)) {
                kept += snapshot
                if (snapshot.state != PlaybackState.STOPPED && sessionKey != null) {
                    keptSessionKeys += sessionKey
                }
            } else if (snapshot.state != PlaybackState.STOPPED && sessionKey != null) {
                nextSuppressed += sessionKey to snapshot.media.ratingKey
                droppedSessionKeys += sessionKey
            }
        }

        synchronized(lock) { suppressedKeys = nextSuppressed }

        val effectiveStopped =
            if (droppedSessionKeys.isEmpty()) {
                stopped
            } else {
                val replaced =
                    droppedSessionKeys
                        .filter { it !in keptSessionKeys }
                        .map { StoppedPlayback(sessionKey = it, ratingKey = null) }
                if (replaced.isEmpty()) stopped else stopped + replaced
            }

        delegate.onSnapshots(kept, trigger, effectiveStopped)
    }

    override suspend fun tryApplyPlayingEvent(event: MediaServerEvent.PlayingEvent): Boolean {
        val ratingKey = event.ratingKey
        if (event.state == PlaybackState.STOPPED) {
            val wasSuppressed =
                synchronized(lock) {
                    val matched =
                        suppressedKeys.any { (sk, rk) ->
                            sk == event.sessionKey && (ratingKey == null || rk == ratingKey)
                        }
                    if (matched) {
                        suppressedKeys =
                            suppressedKeys.filterTo(LinkedHashSet()) { (sk, rk) ->
                                !(sk == event.sessionKey && (ratingKey == null || rk == ratingKey))
                            }
                    }
                    matched
                }
            return if (wasSuppressed) true else delegate.tryApplyPlayingEvent(event)
        }

        if (ratingKey != null) {
            val matchesSuppressed = synchronized(lock) { (event.sessionKey to ratingKey) in suppressedKeys }
            if (matchesSuppressed) return true
        }
        return delegate.tryApplyPlayingEvent(event)
    }
}
