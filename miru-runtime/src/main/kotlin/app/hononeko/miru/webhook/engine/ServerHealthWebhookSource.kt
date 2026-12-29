package app.hononeko.miru.webhook.engine

import app.hononeko.miru.adapter.ReconcileHealthSignal
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import app.hononeko.miru.webhook.WebhookUrlSafety

private const val MILLIS_PER_SECOND = 1_000L
private const val DEFAULT_SERVER_STATE_KEY = "__default__"

/**
 * Stateful webhook event source that tracks media server reachability independently per `serverId`
 * and emits [WebhookEvent.ServerUnreachable] and [WebhookEvent.ServerRecovered] onto [emitter].
 */
class ServerHealthWebhookSource(
    private val emitter: WebhookEmitter,
    private val unreachableFailureThreshold: Int = DEFAULT_UNREACHABLE_FAILURE_THRESHOLD,
) {
    init {
        require(unreachableFailureThreshold >= 1) { "unreachableFailureThreshold must be >= 1" }
    }

    private data class ServerHealthState(
        var consecutiveFailures: Int = 0,
        var firstFailureAtMs: Long? = null,
        var markedUnreachable: Boolean = false,
        var outageStartedAtMs: Long? = null,
    )

    private val mutex = Mutex()
    private val stateByServer = linkedMapOf<String, ServerHealthState>()

    suspend fun onHealthSignal(signal: ReconcileHealthSignal) {
        mutex.withLock {
            val serverKey = signal.serverId?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_SERVER_STATE_KEY
            if (!signal.reachable) {
                val state = stateByServer.getOrPut(serverKey) { ServerHealthState() }
                state.consecutiveFailures++
                if (state.firstFailureAtMs == null) {
                    state.firstFailureAtMs = signal.timestampMs
                }
                if (state.markedUnreachable || state.consecutiveFailures < unreachableFailureThreshold) {
                    return
                }
                state.markedUnreachable = true
                state.outageStartedAtMs = state.firstFailureAtMs ?: signal.timestampMs
                emitter.emit(
                    WebhookEvent.ServerUnreachable(
                        serverId = signal.serverId,
                        consecutiveFailures = state.consecutiveFailures,
                        reason = WebhookUrlSafety.sanitizeErrorMessage(signal.errorMessage),
                        timestampMs = signal.timestampMs,
                    ),
                )
                return
            }

            val previous = stateByServer.remove(serverKey)
            if (previous == null || !previous.markedUnreachable) {
                return
            }
            val outageDurationSec =
                previous.outageStartedAtMs?.let { ((signal.timestampMs - it).coerceAtLeast(0L)) / MILLIS_PER_SECOND } ?: 0L
            emitter.emit(
                WebhookEvent.ServerRecovered(
                    serverId = signal.serverId,
                    outageDurationSec = outageDurationSec,
                    timestampMs = signal.timestampMs,
                ),
            )
        }
    }

    suspend fun clearServerState(serverId: String) {
        val normalized = serverId.trim()
        if (normalized.isEmpty()) return
        mutex.withLock {
            stateByServer.remove(normalized)
        }
    }

    companion object {
        const val DEFAULT_UNREACHABLE_FAILURE_THRESHOLD = 3
    }
}
