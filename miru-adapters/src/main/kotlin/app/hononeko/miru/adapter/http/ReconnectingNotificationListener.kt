package app.hononeko.miru.adapter.http

import app.hononeko.miru.adapter.BackoffPolicy
import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaServerNotificationSource
import app.hononeko.miru.domain.logging.kv
import arrow.core.Either
import io.ktor.client.plugins.ResponseException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.Logger
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val NOTIFICATION_EVENT_BUFFER_CAPACITY = 256

/**
 * Disconnect classification returned by [ReconnectingNotificationListener.runSession] or
 * [ReconnectingNotificationListener.classifyFailure] to control failure counting, backoff delay,
 * and structured state-transition logging.
 */
data class NotificationSessionDisconnect(
    val authFailure: Boolean = false,
    val immediateReconnectDelay: Duration? = null,
    val minimumReconnectDelay: Duration? = null,
    val reason: String? = null,
)

/**
 * Session callback surface passed into [ReconnectingNotificationListener.runSession] so concrete
 * WebSocket/SSE connectors can report connection establishment, inbound frames, canonical events,
 * and reconnect cues without managing reconnection state directly.
 */
interface NotificationSessionHandle {
    fun markConnected()

    fun markFrameReceived()

    fun emitEvent(event: MediaServerEvent)

    fun emitReconnectCue()
}

/**
 * Shared reconnection, exponential backoff + jitter, [ConnectionState] flow, `wakeUp()`, and
 * start/stop lifecycle state machine for all push-based [MediaServerNotificationSource] listeners
 * (Plex WebSocket, Jellyfin WebSocket, Silo WebSocket, and Navidrome SSE).
 */
@Suppress("LongParameterList")
abstract class ReconnectingNotificationListener(
    private val scope: CoroutineScope,
    protected val backoff: BackoffPolicy = BackoffPolicy(),
    private val random: Random = Random.Default,
    protected val timeSource: TimeSource = TimeSource.Monotonic,
    private val coroutineName: String,
    private val transportLabel: String,
    private val stateLogKey: String,
    protected val logger: Logger,
    private val countFrameAsStable: Boolean = true,
    private val defaultClosedReason: String = "socket closed",
    private val authRejectedReason: String = "authentication rejected",
) : MediaServerNotificationSource {
    private val lock = Any()
    private var job: Job? = null

    private val _events =
        MutableSharedFlow<MediaServerEvent>(
            extraBufferCapacity = NOTIFICATION_EVENT_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    override val events: SharedFlow<MediaServerEvent> = _events.asSharedFlow()

    private val _reconnected =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val reconnected: Flow<Unit> = _reconnected.asSharedFlow()

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _state.asStateFlow()

    private val wakeupChannel = Channel<Unit>(Channel.CONFLATED)

    override fun wakeUp() {
        if (_state.value is ConnectionState.Backoff) {
            wakeupChannel.trySend(Unit)
        }
    }

    override fun start(): Job =
        synchronized(lock) {
            job?.takeIf { it.isActive }
                ?: scope.launch(CoroutineName(coroutineName)) { runLoop() }.also { job = it }
        }

    override suspend fun stop() {
        val current = synchronized(lock) { job.also { job = null } }
        current?.cancelAndJoin()
        val stillStopped = synchronized(lock) { job == null }
        if (stillStopped) {
            transition(ConnectionState.Stopped, reason = "stopped")
        }
    }

    /**
     * Runs a single upstream notification session (WebSocket or SSE), returning an optional
     * [NotificationSessionDisconnect] when the session terminates without throwing.
     */
    protected abstract suspend fun runSession(session: NotificationSessionHandle): NotificationSessionDisconnect?

    protected open fun sanitizeReason(raw: String?): String =
        raw?.takeIf { it.isNotBlank() } ?: "unexpected socket error"

    protected open fun isAuthFailure(error: Throwable): Boolean = isDefaultAuthFailure(error)

    protected open fun classifyFailure(error: Throwable): NotificationSessionDisconnect {
        val auth = isAuthFailure(error)
        return NotificationSessionDisconnect(
            authFailure = auth,
            reason = if (auth) authRejectedReason else sanitizeReason(error.message ?: error::class.simpleName),
        )
    }

    private suspend fun runLoop() {
        var failures = 0
        var everConnected = false
        while (currentCoroutineContext().isActive) {
            transition(ConnectionState.Connecting(failures + 1), reason = "connecting")
            var connectedAt: TimeMark? = null
            var receivedFrame = false
            val sessionHandle =
                object : NotificationSessionHandle {
                    override fun markConnected() {
                        connectedAt = timeSource.markNow()
                        transition(ConnectionState.Connected, reason = "connected")
                        if (everConnected) {
                            _reconnected.tryEmit(Unit)
                        }
                        everConnected = true
                    }

                    override fun markFrameReceived() {
                        receivedFrame = true
                    }

                    override fun emitEvent(event: MediaServerEvent) {
                        _events.tryEmit(event)
                    }

                    override fun emitReconnectCue() {
                        _reconnected.tryEmit(Unit)
                    }
                }

            val disconnect =
                Either
                    .catch { runSession(sessionHandle) }
                    .fold(
                        ifLeft = { err ->
                            if (err is CancellationException) throw err
                            classifyFailure(err)
                        },
                        ifRight = { outcome ->
                            outcome ?: NotificationSessionDisconnect(reason = defaultClosedReason)
                        },
                    )

            currentCoroutineContext().ensureActive()

            val stable =
                (countFrameAsStable && receivedFrame) ||
                    connectedAt?.let { it.elapsedNow() >= backoff.resetAfter } == true
            val immediateDelay = disconnect.immediateReconnectDelay?.takeUnless { disconnect.authFailure }
            failures =
                when {
                    immediateDelay != null -> 0
                    stable -> 1
                    else -> failures + 1
                }
            val baseDelay =
                when {
                    disconnect.authFailure -> backoff.max
                    immediateDelay != null -> immediateDelay
                    else -> backoff.delayFor(failures, random)
                }
            val delay =
                disconnect.minimumReconnectDelay?.let { minDelay ->
                    if (minDelay > baseDelay) minDelay else baseDelay
                } ?: baseDelay
            val reason = sanitizeReason(disconnect.reason ?: defaultClosedReason)
            if (disconnect.authFailure) {
                logger.error(
                    "$transportLabel authentication failed {} {}",
                    kv(stateLogKey, "auth_error"),
                    kv("reason", reason),
                )
            }

            // Discard any stale wakeups that raced with the previous connection attempt.
            while (wakeupChannel.tryReceive().isSuccess) {
                // drain
            }
            transition(ConnectionState.Backoff(failures, delay), reason = reason)
            val woken = withTimeoutOrNull(delay) { wakeupChannel.receive() } != null
            if (woken) {
                failures = 0
            }
        }
    }

    private fun transition(
        state: ConnectionState,
        reason: String,
    ) {
        _state.value = state
        val name =
            when (state) {
                is ConnectionState.Disconnected -> "disconnected"
                is ConnectionState.Connecting -> "connecting"
                is ConnectionState.Connected -> "connected"
                is ConnectionState.Backoff -> "backoff"
                is ConnectionState.Stopped -> "stopped"
            }
        val attempt =
            when (state) {
                is ConnectionState.Connecting -> state.attempt
                is ConnectionState.Backoff -> state.attempt
                else -> null
            }
        val delayMs = (state as? ConnectionState.Backoff)?.delay?.inWholeMilliseconds
        val event = if (state is ConnectionState.Backoff && attempt != 0) logger.atWarn() else logger.atInfo()
        event
            .setMessage("$transportLabel state change {} {} {} {}")
            .addArgument(kv(stateLogKey, name))
            .addArgument(kv("attempt", attempt))
            .addArgument(kv("delayMs", delayMs))
            .addArgument(kv("reason", sanitizeReason(reason)))
            .log()
    }

    companion object {
        private val AUTH_STATUS_REGEX =
            Regex("""(?:status(?:\s+code)?|HTTP(?:/\d(?:\.\d)?)?|was)\s+['"]?(401|403)\b""", RegexOption.IGNORE_CASE)

        /** Default upstream auth-rejection detection across Ktor HTTP responses and JDK WebSocket handshakes. */
        fun isDefaultAuthFailure(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.any { cause ->
                when (cause) {
                    is ResponseException ->
                        cause.response.status == HttpStatusCode.Unauthorized ||
                            cause.response.status == HttpStatusCode.Forbidden

                    is java.net.http.WebSocketHandshakeException ->
                        cause.response?.statusCode() == HttpStatusCode.Unauthorized.value ||
                            cause.response?.statusCode() == HttpStatusCode.Forbidden.value

                    else -> AUTH_STATUS_REGEX.containsMatchIn(cause.message.orEmpty())
                }
            }
    }
}
