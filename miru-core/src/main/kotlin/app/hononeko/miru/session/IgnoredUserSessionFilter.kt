package app.hononeko.miru.session

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

/**
 * Decorator around [ActiveSessionsSink] that drops streams matched by [SessionIgnorePolicy] before
 * they reach [ExcludedLibrarySessionFilter] or [SessionStateEngine], preventing ignored users from
 * triggering section lookups, appearing in `active_sessions` / Live Activity SSE, writing
 * `playback_history`, firing playback webhooks, incrementing live metrics, or entering guardrails.
 *
 * - Fast path: when [SessionIgnorePolicy.hasActiveRules] returns `false` for the server, snapshots
 *   pass straight through with zero per-snapshot matching work.
 * - Absorbs WebSocket [MediaServerEvent.PlayingEvent] ticks for currently suppressed
 *   `(sessionKey, ratingKey)` pairs so ignored playback does not amplify full session polling.
 * - Appends [StoppedPlayback] for a dropped session's `sessionKey` when no kept snapshot shares
 *   that `sessionKey`, so device-scoped profile handoffs (tracked -> ignored on the same player)
 *   finalize the prior tracked session promptly.
 */
class IgnoredUserSessionFilter(
    private val delegate: ActiveSessionsSink,
    private val serverIdProvider: suspend () -> Either<MiruError, String>,
    private val policy: SessionIgnorePolicy,
) : ActiveSessionsSink {
    private val lock = Any()
    private var suppressedKeys: Set<Pair<String, String>> = emptySet()

    /**
     * Clears absorbed WebSocket `(sessionKey, ratingKey)` pairs so re-enabling tracking mid-stream
     * lets the next [MediaServerEvent.PlayingEvent] trigger immediate pickup.
     */
    fun clearSuppressed() {
        synchronized(lock) { suppressedKeys = emptySet() }
    }

    override suspend fun onSnapshots(
        snapshots: List<ActiveStreamSnapshot>,
        trigger: ReconcileTrigger,
        stopped: Set<StoppedPlayback>,
    ) {
        if (snapshots.isEmpty()) {
            clearSuppressed()
            delegate.onSnapshots(snapshots, trigger, stopped)
            return
        }
        val serverId = serverIdProvider().getOrNull()
        if (serverId.isNullOrBlank() || !policy.hasActiveRules(serverId)) {
            clearSuppressed()
            delegate.onSnapshots(snapshots, trigger, stopped)
            return
        }

        val kept = ArrayList<ActiveStreamSnapshot>(snapshots.size)
        val nextSuppressed = LinkedHashSet<Pair<String, String>>()
        val droppedSessionKeys = LinkedHashSet<String>()
        val keptSessionKeys = HashSet<String>(snapshots.size)

        for (snapshot in snapshots) {
            val sessionKey = (snapshot.sessionKey ?: snapshot.sessionId)?.trim()?.takeIf { it.isNotEmpty() }
            if (!policy.shouldIgnore(serverId, snapshot)) {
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
