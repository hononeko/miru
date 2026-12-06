package app.hononeko.miru.adapter

import kotlin.time.Duration

/** Lifecycle of a real-time background component (notification listener, reconciler, collector, etc.). */
interface RealtimeLifecycle {
    fun start()

    suspend fun stop()
}

sealed interface ConnectionState {
    data object Disconnected : ConnectionState

    data class Connecting(
        val attempt: Int,
    ) : ConnectionState

    data object Connected : ConnectionState

    data class Backoff(
        val attempt: Int,
        val delay: Duration,
    ) : ConnectionState

    data object Stopped : ConnectionState
}

internal fun ConnectionState.toRealtimeConnectionSignal(
    timestampMs: Long,
    serverId: String?,
): RealtimeConnectionSignal? =
    when (this) {
        ConnectionState.Connected ->
            RealtimeConnectionSignal(
                connected = true,
                stateLabel = "CONNECTED",
                timestampMs = timestampMs,
                serverId = serverId,
                reconnectAttempt = 0,
            )

        is ConnectionState.Backoff ->
            RealtimeConnectionSignal(
                connected = false,
                stateLabel = "BACKOFF",
                timestampMs = timestampMs,
                serverId = serverId,
                reconnectAttempt = attempt,
            )

        is ConnectionState.Connecting ->
            if (attempt > 1) {
                RealtimeConnectionSignal(
                    connected = false,
                    stateLabel = "CONNECTING",
                    timestampMs = timestampMs,
                    serverId = serverId,
                    reconnectAttempt = attempt,
                )
            } else {
                null
            }

        ConnectionState.Disconnected,
        ConnectionState.Stopped,
        -> null
    }
