package app.hononeko.miru.session

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import app.hononeko.miru.domain.logging.kv
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Why a reconciliation pass was run. */
enum class ReconcileTrigger {
    /** A (debounced) burst of `playing` notifications. */
    NOTIFICATION,

    /** Fallback timer: no reconcile happened within the configured interval. */
    PERIODIC,

    /** The notification socket was established or re-established and events may have been missed. */
    RECONNECT,

    /** The notification socket dropped; check reachability promptly rather than waiting for the periodic timer. */
    DISCONNECT,
}

/** A playback that the media server has reported as stopped. */
data class StoppedPlayback(
    val sessionKey: String,
    val ratingKey: String? = null,
) {
    fun matches(
        sessionKey: String?,
        ratingKey: String,
    ): Boolean = this.sessionKey == sessionKey && (this.ratingKey == null || this.ratingKey == ratingKey)
}

/** Receives the authoritative list of active sessions after each successful reconciliation. */
fun interface ActiveSessionsSink {
    /** [stopped] are the playbacks reported as stopped before [snapshots] were fetched. */
    suspend fun onSnapshots(
        snapshots: List<ActiveStreamSnapshot>,
        trigger: ReconcileTrigger,
        stopped: Set<StoppedPlayback>,
    )

    /**
     * Optional fast path for a WebSocket [MediaServerEvent.PlayingEvent].
     *
     * When the sink already tracks this session and can apply the progress/buffering update in-place
     * without an upstream `/status/sessions` fetch, returns `true`. Returning `false` falls back to
     * a debounced full reconciliation.
     */
    suspend fun tryApplyPlayingEvent(event: MediaServerEvent.PlayingEvent): Boolean = false
}

/** Placeholder sink until the session-state engine consumes snapshots. */
class LoggingActiveSessionsSink : ActiveSessionsSink {
    private val logger = LoggerFactory.getLogger(LoggingActiveSessionsSink::class.java)

    override suspend fun onSnapshots(
        snapshots: List<ActiveStreamSnapshot>,
        trigger: ReconcileTrigger,
        stopped: Set<StoppedPlayback>,
    ) {
        logger.debug("Reconciled active sessions {} {}", kv("trigger", trigger.name), kv("sessions", snapshots.size))
    }
}

/**
 * Keeps Miru's view of active sessions in sync with the media server.
 *
 * All `fetchActiveSessions()` calls are serialized through a single actor so bursts, timer ticks and
 * reconnects never fetch concurrently. `playing` notifications are debounced ([debounceWindow] quiet period,
 * bounded by [maxWait]); a fallback reconcile runs whenever [interval] elapses without one, catching clients
 * that vanish without emitting a `stopped` notification. `stopped` notifications are passed to the [sink] with the
 * next fetched sessions, so that it can tell a stream that ended from one that is briefly missing.
 */
class SessionReconciler(
    private val adapter: MediaServerAdapter,
    private val sink: ActiveSessionsSink,
    private val scope: CoroutineScope,
    private val interval: Duration,
    private val debounceWindow: Duration = DEFAULT_DEBOUNCE_WINDOW,
    private val maxWait: Duration = DEFAULT_MAX_WAIT,
    private val reconnectSignals: Flow<Unit> = emptyFlow(),
    private val disconnectSignals: Flow<Unit> = emptyFlow(),
    private val onReconcileOutcome: (suspend (Either<MiruError, Unit>) -> Unit)? = null,
    private val failureBackoffBase: Duration = DEFAULT_FAILURE_BACKOFF_BASE,
    private val maxFailureBackoff: Duration = DEFAULT_MAX_FAILURE_BACKOFF,
    private val eventStream: Flow<MediaServerEvent>? = null,
) {
    init {
        require(interval.isPositive()) { "interval must be positive" }
        require(debounceWindow.isPositive()) { "debounceWindow must be positive" }
        require(maxWait >= debounceWindow) { "maxWait must be >= debounceWindow" }
        require(!failureBackoffBase.isNegative()) { "failureBackoffBase must be non-negative" }
        require(maxFailureBackoff >= failureBackoffBase) { "maxFailureBackoff must be >= failureBackoffBase" }
    }

    private val logger = LoggerFactory.getLogger(SessionReconciler::class.java)
    private val lock = Any()
    private var job: Job? = null
    private val externalNudges = Channel<Unit>(Channel.CONFLATED)
    private val reportedStops: MutableSet<StoppedPlayback> = ConcurrentHashMap.newKeySet()

    /** Starts the reconciler. Idempotent: repeated calls return the already-running job. */
    fun start(): Job =
        synchronized(lock) {
            job?.takeIf { it.isActive }
                ?: scope.launch(CoroutineName("session-reconciler")) { run() }.also { job = it }
        }

    /** Requests an immediate out-of-band active-session reconciliation (e.g., from an inbound webhook nudge). */
    fun requestReconcile(): Boolean {
        val active = synchronized(lock) { job?.isActive == true }
        if (!active) return false
        externalNudges.trySend(Unit)
        return true
    }

    suspend fun stop() {
        val current = synchronized(lock) { job.also { job = null } }
        current?.cancelAndJoin()
        externalNudges.tryReceive()
    }

    private suspend fun run() {
        supervisorScope {
            val triggers = Channel<ReconcileTrigger>(Channel.CONFLATED)
            val burst = Channel<Unit>(Channel.CONFLATED)

            launch(CoroutineName("session-reconciler-events")) {
                val sourceEvents = eventStream ?: adapter.realtimeEvents?.events() ?: emptyFlow()
                sourceEvents
                    .catch { e -> logger.warn("Media server event stream failed: {}", e.message) }
                    .collect { event ->
                        when (event) {
                            is MediaServerEvent.PlayingEvent -> {
                                val clearedStop = trackStop(event)
                                if (!clearedStop && sink.tryApplyPlayingEvent(event)) {
                                    return@collect
                                }
                                burst.send(Unit)
                            }

                            is MediaServerEvent.SessionsInvalidated -> {
                                burst.send(Unit)
                            }

                            is MediaServerEvent.TimelineEvent,
                            is MediaServerEvent.ActivityEvent,
                            -> Unit
                        }
                    }
            }
            launch(CoroutineName("session-reconciler-debounce")) { debounce(burst, triggers) }
            launch(CoroutineName("session-reconciler-reconnect")) {
                reconnectSignals
                    .catch { e -> logger.warn("Reconnect signal stream failed: {}", e.message) }
                    .collect { triggers.send(ReconcileTrigger.RECONNECT) }
            }
            launch(CoroutineName("session-reconciler-disconnect")) {
                disconnectSignals
                    .catch { e -> logger.warn("Disconnect signal stream failed: {}", e.message) }
                    .collect { triggers.send(ReconcileTrigger.DISCONNECT) }
            }
            launch(CoroutineName("session-reconciler-nudges")) {
                while (true) {
                    externalNudges.receive()
                    triggers.send(ReconcileTrigger.NOTIFICATION)
                }
            }
            launch(CoroutineName("session-reconciler-actor")) {
                var consecutiveFailures = 0
                var trigger: ReconcileTrigger = ReconcileTrigger.PERIODIC
                while (true) {
                    val succeeded = reconcile(trigger)
                    if (succeeded) {
                        consecutiveFailures = 0
                        trigger = withTimeoutOrNull(interval) { triggers.receive() } ?: ReconcileTrigger.PERIODIC
                    } else {
                        consecutiveFailures++
                        trigger = awaitNextTriggerAfterFailure(triggers, consecutiveFailures)
                    }
                }
            }
        }
    }

    private suspend fun debounce(
        burst: ReceiveChannel<Unit>,
        triggers: Channel<ReconcileTrigger>,
    ) {
        while (true) {
            burst.receive()
            // Completes (non-null) once the stream goes quiet for debounceWindow; null once maxWait is hit.
            withTimeoutOrNull(maxWait) {
                var moreEvents = true
                while (moreEvents) {
                    moreEvents = withTimeoutOrNull(debounceWindow) { burst.receive() } != null
                }
            }
            triggers.send(ReconcileTrigger.NOTIFICATION)
        }
    }

    private suspend fun awaitNextTriggerAfterFailure(
        triggers: Channel<ReconcileTrigger>,
        consecutiveFailures: Int,
    ): ReconcileTrigger {
        // Discard stale NOTIFICATION/DISCONNECT triggers buffered while the failed fetch was in flight
        // so a slow timeout never loops immediately at +0ms; preserve RECONNECT for after cooldown.
        val staleTrigger = triggers.tryReceive().getOrNull()
        val deferredReconnect = staleTrigger == ReconcileTrigger.RECONNECT

        val nextPeriodicInterval = computeBackedOffInterval(consecutiveFailures)
        val cooldown = computeFailureCooldown(consecutiveFailures, nextPeriodicInterval)
        if (cooldown.isPositive()) {
            delay(cooldown)
        }
        if (deferredReconnect) {
            return triggers.tryReceive().getOrNull() ?: ReconcileTrigger.RECONNECT
        }
        val remaining = (nextPeriodicInterval - cooldown).coerceAtLeast(Duration.ZERO)
        return if (remaining.isPositive()) {
            withTimeoutOrNull(remaining) { triggers.receive() } ?: ReconcileTrigger.PERIODIC
        } else {
            triggers.tryReceive().getOrNull() ?: ReconcileTrigger.PERIODIC
        }
    }

    private fun computeBackedOffInterval(consecutiveFailures: Int): Duration {
        if (consecutiveFailures <= 1) return interval
        val effectiveMax = maxOf(interval, maxFailureBackoff)
        val multiplier = 1L shl minOf(consecutiveFailures - 1, MAX_BACKOFF_SHIFT)
        val scaledMs = interval.inWholeMilliseconds.saturatingMultiply(multiplier)
        return minOf(effectiveMax, scaledMs.milliseconds)
    }

    private fun computeFailureCooldown(
        consecutiveFailures: Int,
        nextPeriodicInterval: Duration,
    ): Duration {
        if (!failureBackoffBase.isPositive()) return Duration.ZERO
        val multiplier = 1L shl minOf((consecutiveFailures - 1).coerceAtLeast(0), MAX_BACKOFF_SHIFT)
        val scaledMs = failureBackoffBase.inWholeMilliseconds.saturatingMultiply(multiplier)
        return minOf(nextPeriodicInterval, scaledMs.milliseconds)
    }

    private fun Long.saturatingMultiply(factor: Long): Long =
        if (factor > 0L && this > Long.MAX_VALUE / factor) Long.MAX_VALUE else this * factor

    private fun trackStop(event: MediaServerEvent.PlayingEvent): Boolean =
        if (event.state == PlaybackState.STOPPED) {
            reportedStops += StoppedPlayback(event.sessionKey, event.ratingKey)
            false
        } else {
            // Resumed, or moved on to another item: the earlier stop no longer says anything about this session.
            reportedStops.removeIf { it.sessionKey == event.sessionKey }
        }

    private suspend fun reconcile(trigger: ReconcileTrigger): Boolean {
        var upstreamSucceeded = false
        try {
            // Taken before the fetch: a stop reported while it runs may be newer than the fetched sessions.
            val stopped = reportedStops.toSet()
            adapter.fetchActiveSessions().fold(
                ifLeft = { error ->
                    logger.warn(
                        "Active session reconciliation failed {} {}",
                        kv("trigger", trigger.name),
                        kv("reason", error.message),
                    )
                    notifyReconcileOutcome(error.left())
                },
                ifRight = { snapshots ->
                    upstreamSucceeded = true
                    sink.onSnapshots(snapshots, trigger, stopped)
                    notifyReconcileOutcome(Unit.right())
                    // A stop is kept for as long as the server still lists the session.
                    stopped
                        .filterNot { stop -> snapshots.any { stop.matches(it.sessionKey, it.media.ratingKey) } }
                        .forEach(reportedStops::remove)
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Unexpected error during session reconciliation {}", kv("trigger", trigger.name), e)
        }
        return upstreamSucceeded
    }

    private suspend fun notifyReconcileOutcome(outcome: Either<MiruError, Unit>) {
        val listener = onReconcileOutcome ?: return
        try {
            listener(outcome)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Session reconcile outcome listener failed: {}", e.message)
        }
    }

    companion object {
        val DEFAULT_DEBOUNCE_WINDOW: Duration = 500.milliseconds
        val DEFAULT_MAX_WAIT: Duration = 2.seconds
        val DEFAULT_FAILURE_BACKOFF_BASE: Duration = 5.seconds
        val DEFAULT_MAX_FAILURE_BACKOFF: Duration = 60.seconds
        private const val MAX_BACKOFF_SHIFT = 6
    }
}
