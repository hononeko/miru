package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.BackoffPolicy
import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaServerNotificationSource
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.ServerOriginGuard
import app.hononeko.miru.adapter.http.createHardenedMediaServerHttpClient
import app.hononeko.miru.adapter.http.ensureWebSocketOriginAllowed
import app.hononeko.miru.adapter.http.validateHttpOriginBeforeCredentials
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.logging.kv
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.websocket.Frame
import io.ktor.websocket.readReason
import io.ktor.websocket.readText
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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val WS_PING_INTERVAL_MS = 30_000L
private const val WS_CONNECT_TIMEOUT_MS = 10_000L
private const val TICKET_REQUEST_TIMEOUT_MS = 10_000L
private const val EVENT_BUFFER_CAPACITY = 256
private const val EVENTS_WS_PATH = "/api/v2/events/ws"
private const val EVENTS_WS_TICKET_PATH = "/api/v2/events/ws-ticket"
private const val EVENTS_WS_PROTOCOL = "silo.events.v2"
private const val EVENTS_WS_TICKET_PREFIX = "silo.ticket."
private const val DEFAULT_DECLARED_CHANNELS = "sessions,catalog"
private const val CLOSE_CODE_ACCESS_CHANGED: Short = 4001
private const val CLOSE_CODE_CREDENTIAL_INVALID: Short = 4002
private const val CLOSE_CODE_LIFETIME_ENDED: Short = 4003
private val IMMEDIATE_RECONNECT_DELAY: Duration = 100.milliseconds

private val BEARER_TOKEN_REGEX = Regex("""(\bBearer\s+)[^\s,"']+""", RegexOption.IGNORE_CASE)
private val SILO_TICKET_PROTOCOL_REGEX = Regex("""(silo\.ticket\.)[^\s,"']+""", RegexOption.IGNORE_CASE)
private val SILO_API_KEY_REGEX = Regex("""\bsa_[A-Za-z0-9_\-.]+""")

fun createSiloWebSocketClient(
    engine: HttpClientEngine? = null,
    allowedOrigins: Set<ServerOrigin>? = null,
): HttpClient =
    createHardenedMediaServerHttpClient(
        engine = engine,
        connectTimeoutMs = WS_CONNECT_TIMEOUT_MS,
    ) {
        expectSuccess = false
        followRedirects = false
        if (allowedOrigins != null) {
            install(ServerOriginGuard) {
                this.allowedOrigins = allowedOrigins
            }
        }
        install(HttpTimeout) {
            requestTimeoutMillis = TICKET_REQUEST_TIMEOUT_MS
            connectTimeoutMillis = WS_CONNECT_TIMEOUT_MS
        }
        install(WebSockets) {
            pingIntervalMillis = WS_PING_INTERVAL_MS
        }
    }

/** Builds the Silo events WebSocket endpoint (`ws(s)://host:port/api/v2/events/ws?channels=...`). */
fun siloWebSocketUrl(
    baseUrl: String,
    channels: String = DEFAULT_DECLARED_CHANNELS,
): String {
    val trimmed = baseUrl.trimEnd('/')
    val uri = URI(trimmed)
    val wsScheme = if (uri.scheme.equals("https", ignoreCase = true)) "wss" else "ws"
    val suffix =
        if (channels.isNotBlank()) {
            "$EVENTS_WS_PATH?channels=${URLEncoder.encode(channels, StandardCharsets.UTF_8)}"
        } else {
            EVENTS_WS_PATH
        }
    return "$wsScheme${trimmed.substring(uri.scheme.length)}$suffix"
}

/** Redacts Bearer tokens, Silo API keys, single-use WS tickets, and explicit secrets before logging. */
internal fun redactSiloSecrets(
    raw: String?,
    secret: String? = null,
): String {
    var text = raw?.takeIf { it.isNotBlank() } ?: "unexpected socket error"
    text = BEARER_TOKEN_REGEX.replace(text, "$1***")
    text = SILO_TICKET_PROTOCOL_REGEX.replace(text, "$1***")
    text = SILO_API_KEY_REGEX.replace(text, "***")
    if (!secret.isNullOrEmpty()) {
        text = text.replace(secret, "***")
        val encoded = URLEncoder.encode(secret, StandardCharsets.UTF_8)
        if (encoded.isNotEmpty()) {
            text = text.replace(encoded, "***")
        }
    }
    return text
}

private const val MAX_PROBLEM_DETAIL_LENGTH = 300

internal fun extractRedactedProblemDetail(
    body: String,
    secret: String? = null,
): String? {
    val detail =
        Either
            .catch {
                MiruJson
                    .parseToJsonElement(body)
                    .jsonObject["detail"]
                    ?.jsonPrimitive
                    ?.contentOrNull
            }.getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
    return redactSiloSecrets(detail, secret).take(MAX_PROBLEM_DETAIL_LENGTH)
}

/** Close outcome returned by a single Silo WebSocket session. */
data class SiloWsSessionClose(
    val code: Short? = null,
    val reason: String? = null,
)

/** Exception indicating the upstream rejected authentication during ticket minting or WS upgrade. */
internal class SiloWsAuthRejectedException(
    val statusCode: Int,
    message: String,
) : RuntimeException(message)

/**
 * Opens a single Silo events WebSocket session (including single-use ticket minting), invokes
 * [onConnected] once upgraded, [onFrame] for each inbound text frame, and returns the close outcome.
 */
fun interface SiloNotificationConnector {
    suspend fun connect(
        onConnected: suspend (sendText: suspend (String) -> Unit) -> Unit,
        onFrame: suspend (String, suspend (String) -> Unit) -> Unit,
    ): SiloWsSessionClose
}

class KtorSiloNotificationConnector(
    private val httpClient: HttpClient,
    private val config: SiloConfig,
    channels: String = DEFAULT_DECLARED_CHANNELS,
) : SiloNotificationConnector {
    private val baseUrl = config.baseUrl.trimEnd('/')
    private val ticketUrl = "$baseUrl$EVENTS_WS_TICKET_PATH"
    private val wsUrl = siloWebSocketUrl(baseUrl, channels)
    private val allowedHttpOrigins = siloAllowedRestOrigins(baseUrl)
    private val allowedWsOrigin = ServerOrigin.fromWebSocketBaseUrl(baseUrl)

    override suspend fun connect(
        onConnected: suspend (sendText: suspend (String) -> Unit) -> Unit,
        onFrame: suspend (String, suspend (String) -> Unit) -> Unit,
    ): SiloWsSessionClose {
        val ticket = mintSocketTicket()
        val protocol = ticket.protocol.trim().ifEmpty { EVENTS_WS_PROTOCOL }
        val ticketToken = ticket.ticket.trim()
        if (ticketToken.isEmpty()) {
            throw IllegalStateException("Silo returned an empty WebSocket ticket")
        }

        ensureWebSocketOriginAllowed(wsUrl, allowedWsOrigin)
        var closeInfo = SiloWsSessionClose()
        httpClient.webSocket(
            urlString = wsUrl,
            request = {
                // Append each subprotocol as a separate header value so Ktor's JavaHttpWebSocket
                // forwards them as distinct arguments to WebSocket.Builder.subprotocols(...).
                header(HttpHeaders.SecWebSocketProtocol, protocol)
                header(HttpHeaders.SecWebSocketProtocol, "$EVENTS_WS_TICKET_PREFIX$ticketToken")
            },
        ) {
            val sendText: suspend (String) -> Unit = { payload ->
                send(Frame.Text(payload))
            }
            onConnected(sendText)
            for (frame in incoming) {
                when (frame) {
                    is Frame.Text -> {
                        val text = frame.readText()
                        onFrame(text, sendText)
                    }

                    is Frame.Close -> {
                        val parsed = frame.readReason()
                        closeInfo = SiloWsSessionClose(code = parsed?.code, reason = parsed?.message)
                    }

                    else -> Unit
                }
            }
            if (closeInfo.code == null) {
                val reason = closeReason.await()
                if (reason != null) {
                    closeInfo = SiloWsSessionClose(code = reason.code, reason = reason.message)
                }
            }
        }
        return closeInfo
    }

    private suspend fun mintSocketTicket(): SiloEventsSocketTicketDto {
        validateHttpOriginBeforeCredentials(ticketUrl, allowedHttpOrigins)
        val response =
            httpClient.post(ticketUrl) {
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                header(HttpHeaders.Authorization, "Bearer ${config.apiKey}")
            }
        if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
            val detail = Either.catch { response.bodyAsText() }.getOrNull()?.let {
                extractRedactedProblemDetail(it, config.apiKey)
            }
            val suffix = detail?.let { ": $it" }.orEmpty()
            throw SiloWsAuthRejectedException(
                statusCode = response.status.value,
                message = "Silo rejected WebSocket ticket request (HTTP ${response.status.value})$suffix",
            )
        }
        if (!response.status.isSuccess()) {
            throw IllegalStateException("Silo returned HTTP ${response.status.value} while minting WebSocket ticket")
        }
        val body = response.bodyAsText()
        return MiruJson.decodeFromString<SiloEventsSocketTicketDto>(body)
    }
}

/**
 * Consumes Silo's ticket-authenticated `/api/v2/events/ws` WebSocket (`sessions` and `catalog`
 * channels), emits canonical [MediaServerEvent]s, and reconnects cleanly across Silo's 4-hour
 * connection lifetime (`4003`), access changes (`4001`), and transient outages.
 */
class SiloNotificationListener(
    private val connector: SiloNotificationConnector,
    private val scope: CoroutineScope,
    private val backoff: BackoffPolicy = BackoffPolicy(),
    private val random: Random = Random.Default,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val secretToRedact: String? = null,
    private val subscribedChannels: List<String> = listOf(
        SiloNotificationParser.CHANNEL_SESSIONS,
        SiloNotificationParser.CHANNEL_CATALOG,
    ),
) : MediaServerNotificationSource {
    private val logger = LoggerFactory.getLogger(SiloNotificationListener::class.java)
    private val lock = Any()
    private var job: Job? = null

    private val _events =
        MutableSharedFlow<MediaServerEvent>(
            extraBufferCapacity = EVENT_BUFFER_CAPACITY,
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
                ?: scope.launch(CoroutineName("silo-ws-listener")) { runLoop() }.also { job = it }
        }

    override suspend fun stop() {
        val current = synchronized(lock) { job.also { job = null } }
        current?.cancelAndJoin()
        val stillStopped = synchronized(lock) { job == null }
        if (stillStopped) {
            transition(ConnectionState.Stopped, reason = "stopped")
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun runLoop() {
        var failures = 0
        var everConnected = false
        while (currentCoroutineContext().isActive) {
            transition(ConnectionState.Connecting(failures + 1), reason = "connecting")
            var connectedAt: TimeMark? = null
            var receivedFrame = false
            var accessChangedFrame = false

            var closeOutcome: SiloWsSessionClose? = null
            val failure =
                try {
                    closeOutcome =
                        connector.connect(
                            onConnected = { _ ->
                                connectedAt = timeSource.markNow()
                                transition(ConnectionState.Connected, reason = "connected")
                                if (everConnected) {
                                    _reconnected.tryEmit(Unit)
                                }
                                everConnected = true
                            },
                            onFrame = { text, sendText ->
                                receivedFrame = true
                                if (handleFrame(text, sendText)) {
                                    accessChangedFrame = true
                                }
                            },
                        )
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e
                }

            currentCoroutineContext().ensureActive()

            val closeCode = closeOutcome?.code
            val immediateRotate =
                accessChangedFrame ||
                    closeCode == CLOSE_CODE_ACCESS_CHANGED ||
                    closeCode == CLOSE_CODE_LIFETIME_ENDED
            val authFailure =
                closeCode == CLOSE_CODE_CREDENTIAL_INVALID ||
                    (failure != null && isAuthFailure(failure))

            val stable = receivedFrame || connectedAt?.let { it.elapsedNow() >= backoff.resetAfter } == true
            failures =
                when {
                    immediateRotate -> 0
                    stable -> 1
                    else -> failures + 1
                }

            val delay =
                when {
                    authFailure -> backoff.max
                    immediateRotate -> IMMEDIATE_RECONNECT_DELAY
                    else -> backoff.delayFor(failures, random)
                }

            val reason =
                when {
                    failure is SiloWsAuthRejectedException ->
                        redactSiloSecrets(failure.message, secretToRedact)
                    authFailure -> "auth rejected by Silo (check server API key and admin:monitor:read scope)"
                    closeCode == CLOSE_CODE_LIFETIME_ENDED -> "Silo socket lifetime ended; rotating ticket"
                    accessChangedFrame || closeCode == CLOSE_CODE_ACCESS_CHANGED -> "Silo access changed; rotating ticket"
                    failure != null -> redactSiloSecrets(failure.message ?: failure::class.simpleName, secretToRedact)
                    !closeOutcome?.reason.isNullOrBlank() -> redactSiloSecrets(closeOutcome.reason, secretToRedact)
                    else -> "socket closed"
                }

            if (authFailure) {
                logger.error(
                    "Silo notification socket authentication failed {} {}",
                    kv("silo.ws.state", "auth_error"),
                    kv("reason", reason),
                )
            }

            while (wakeupChannel.tryReceive().isSuccess) {
                // drain stale wakeups
            }
            transition(ConnectionState.Backoff(failures, delay), reason = reason)
            val woken = withTimeoutOrNull(delay) { wakeupChannel.receive() } != null
            if (woken) {
                failures = 0
            }
        }
    }

    /** Returns true when Silo sent `access_changed` and the connection is rotating immediately. */
    private suspend fun handleFrame(
        text: String,
        sendText: suspend (String) -> Unit,
    ): Boolean {
        var accessChanged = false
        SiloNotificationParser.parse(text).fold(
            ifLeft = { error ->
                logger.debug("Dropping unparseable Silo notification: {}", redactSiloSecrets(error.message, secretToRedact))
            },
            ifRight = { result ->
                when (result) {
                    is SiloWsParseResult.Hello -> {
                        if (result.requiresSubscribe) {
                            sendText(MiruJson.encodeToString(SiloWsSubscribeFrame(channels = subscribedChannels)))
                        }
                    }

                    is SiloWsParseResult.SessionLifecycle -> {
                        _events.tryEmit(result.event)
                    }

                    SiloWsParseResult.SessionsRefreshCue -> {
                        _reconnected.tryEmit(Unit)
                    }

                    is SiloWsParseResult.CatalogChanged -> {
                        _events.tryEmit(result.event)
                    }

                    SiloWsParseResult.AccessChanged -> {
                        accessChanged = true
                    }

                    is SiloWsParseResult.ServerError -> {
                        logger.warn(
                            "Silo WebSocket server error {} {}",
                            kv("code", result.code ?: "unknown"),
                            kv("reason", redactSiloSecrets(result.message ?: "unknown error", secretToRedact)),
                        )
                    }

                    SiloWsParseResult.Ignored -> Unit
                }
                Unit
            },
        )
        return accessChanged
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
            .setMessage("Silo notification socket state change {} {} {} {}")
            .addArgument(kv("silo.ws.state", name))
            .addArgument(kv("attempt", attempt))
            .addArgument(kv("delayMs", delayMs))
            .addArgument(kv("reason", redactSiloSecrets(reason, secretToRedact)))
            .log()
    }

    private fun isAuthFailure(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.any { cause ->
            when (cause) {
                is SiloWsAuthRejectedException -> true
                is ResponseException ->
                    cause.response.status == HttpStatusCode.Unauthorized ||
                        cause.response.status == HttpStatusCode.Forbidden
                is java.net.http.WebSocketHandshakeException ->
                    cause.response?.statusCode() == HttpStatusCode.Unauthorized.value ||
                        cause.response?.statusCode() == HttpStatusCode.Forbidden.value
                else -> AUTH_STATUS_REGEX.containsMatchIn(cause.message.orEmpty())
            }
        }

    private companion object {
        val AUTH_STATUS_REGEX =
            Regex("""(?:status(?:\s+code)?|HTTP(?:/\d(?:\.\d)?)?|was)\s+(401|403)\b""", RegexOption.IGNORE_CASE)
    }
}
