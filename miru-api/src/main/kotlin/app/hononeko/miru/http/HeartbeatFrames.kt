package app.hononeko.miru.http

import app.hononeko.miru.domain.MiruJson
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn
import kotlin.time.Duration

/**
 * Broadcasts one pre-encoded SSE `heartbeat` frame per [interval] across all connected SSE
 * subscribers while at least one subscriber is active, avoiding per-client timers and JSON encoding.
 */
class HeartbeatFrames(
    private val interval: Duration,
    scope: CoroutineScope,
    clock: () -> Long = System::currentTimeMillis,
) {
    init {
        require(interval.isPositive()) { "interval must be positive" }
    }

    val frames: SharedFlow<ServerSentEvent> =
        flow {
            while (true) {
                delay(interval)
                emit(encodeHeartbeat(clock()))
            }
        }.buffer(1, BufferOverflow.DROP_OLDEST)
            .shareIn(
                scope = scope,
                started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 0L, replayExpirationMillis = 0L),
                replay = 0,
            )

    companion object {
        fun encodeHeartbeat(serverTimeMs: Long): ServerSentEvent =
            ServerSentEvent(
                event = "heartbeat",
                data = MiruJson.encodeToString(HeartbeatEventDto(serverTimeMs = serverTimeMs)),
            )
    }
}
