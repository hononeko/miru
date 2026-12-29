package app.hononeko.miru.webhook.engine

import app.hononeko.miru.adapter.RealtimeConnectionSignal
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent

private const val MILLIS_PER_SECOND = 1_000L
private const val DEFAULT_REALTIME_STATE_KEY = "__default__"

/**
 * Stateful webhook event source that tracks media server WebSocket / real-time connection state
 * independently per `serverId` and emits [WebhookEvent.ServerRealtimeDegraded] when a server remains
 * in polling fallback continuously for [degradedThreshold], followed by [WebhookEvent.ServerRealtimeRestored]
 * when the real-time socket reconnects.
 */
class RealtimeConnectionWebhookSource(
    private val emitter: WebhookEmitter,
    private val scope: CoroutineScope,
    private val degradedThreshold: Duration = DEFAULT_DEGRADED_THRESHOLD,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    init {
        require(!degradedThreshold.isNegative()) { "degradedThreshold must not be negative" }
    }

    private data class ServerRealtimeState(
        var serverId: String? = null,
        var everConnected: Boolean = false,
        var degraded: Boolean = false,
        var disconnectedSinceMs: Long? = null,
        var lastStateLabel: String = "DISCONNECTED",
        var reconnectAttempts: Int = 0,
        var pendingTimer: Job? = null,
    )

    private val mutex = Mutex()
    private val stateByServer = linkedMapOf<String, ServerRealtimeState>()

    suspend fun onSignal(signal: RealtimeConnectionSignal) {
        val timerToCancel =
            mutex.withLock {
                val serverKey = signal.serverId?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_REALTIME_STATE_KEY
                val state = stateByServer.getOrPut(serverKey) { ServerRealtimeState(serverId = signal.serverId) }
                if (signal.serverId != null) {
                    state.serverId = signal.serverId
                }

                if (signal.connected) {
                    val pending = state.pendingTimer.also { state.pendingTimer = null }
                    val wasDegraded = state.degraded
                    val startedAt = state.disconnectedSinceMs
                    state.everConnected = true
                    state.degraded = false
                    state.disconnectedSinceMs = null
                    state.lastStateLabel = signal.stateLabel
                    state.reconnectAttempts = 0
                    if (wasDegraded) {
                        val durationSec =
                            startedAt?.let { ((signal.timestampMs - it).coerceAtLeast(0L)) / MILLIS_PER_SECOND } ?: 0L
                        emitter.emit(
                            WebhookEvent.ServerRealtimeRestored(
                                serverId = state.serverId,
                                degradedDurationSec = durationSec,
                                timestampMs = signal.timestampMs,
                            ),
                        )
                    }
                    pending
                } else {
                    state.lastStateLabel = signal.stateLabel
                    if (signal.reconnectAttempt > state.reconnectAttempts) {
                        state.reconnectAttempts = signal.reconnectAttempt
                    }
                    if (state.disconnectedSinceMs == null) {
                        state.disconnectedSinceMs = signal.timestampMs
                    }
                    // Emit degradation only after the socket has dropped following a connection or entered backoff.
                    val shouldArm = !state.degraded && state.pendingTimer == null && (state.everConnected || signal.reconnectAttempt > 0)
                    if (shouldArm) {
                        if (degradedThreshold == Duration.ZERO) {
                            emitDegradedLocked(state, signal.timestampMs)
                        } else {
                            state.pendingTimer =
                                scope.launch(CoroutineName("webhook-realtime-degraded-$serverKey")) {
                                    delay(degradedThreshold)
                                    onDegradedTimerFired(serverKey)
                                }
                        }
                    }
                    null
                }
            }
        timerToCancel?.cancel()
    }

    suspend fun clearServerState(serverId: String) {
        val normalized = serverId.trim()
        if (normalized.isEmpty()) return
        val timerToCancel =
            mutex.withLock {
                stateByServer.remove(normalized)?.pendingTimer
            }
        timerToCancel?.cancelAndJoin()
    }

    suspend fun stop() {
        val timers =
            mutex.withLock {
                stateByServer.values.mapNotNull { it.pendingTimer.also { _ -> it.pendingTimer = null } }
            }
        timers.forEach { it.cancelAndJoin() }
    }

    private suspend fun onDegradedTimerFired(serverKey: String) {
        mutex.withLock {
            val state = stateByServer[serverKey] ?: return
            state.pendingTimer = null
            if (state.degraded || state.disconnectedSinceMs == null) return
            emitDegradedLocked(state, clock())
        }
    }

    private fun emitDegradedLocked(
        state: ServerRealtimeState,
        nowMs: Long,
    ) {
        state.degraded = true
        val degradedAfterSec =
            state.disconnectedSinceMs?.let { ((nowMs - it).coerceAtLeast(0L)) / MILLIS_PER_SECOND }
                ?: degradedThreshold.inWholeSeconds
        emitter.emit(
            WebhookEvent.ServerRealtimeDegraded(
                serverId = state.serverId,
                state = state.lastStateLabel,
                degradedAfterSec = degradedAfterSec,
                reconnectAttempts = state.reconnectAttempts,
                timestampMs = nowMs,
            ),
        )
    }

    companion object {
        val DEFAULT_DEGRADED_THRESHOLD: Duration = 60.seconds
    }
}
