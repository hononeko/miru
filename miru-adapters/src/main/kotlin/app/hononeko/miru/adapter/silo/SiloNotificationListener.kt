package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.BackoffPolicy
import app.hononeko.miru.adapter.http.NotificationSessionDisconnect
import app.hononeko.miru.adapter.http.NotificationSessionHandle
import app.hononeko.miru.adapter.http.ReconnectingNotificationListener
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.createMediaServerWebSocketClient
import app.hononeko.miru.adapter.http.ensureWebSocketOriginAllowed
import app.hononeko.miru.adapter.http.requireAllowedHttpOrigin
import app.hononeko.miru.adapter.http.toWebSocketUrl
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.logging.kv
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val EVENTS_WS_PATH = "/api/v2/events/ws"
private const val EVENTS_WS_TICKET_PATH = "/api/v2/events/ws-ticket"
private const val EVENTS_WS_PROTOCOL = "silo.events.v2"
private const val EVENTS_WS_TICKET_PREFIX = "silo.ticket."
private const val DEFAULT_DECLARED_CHANNELS = "sessions,catalog"
private const val CLOSE_CODE_ACCESS_CHANGED: Short = 4001
private const val CLOSE_CODE_CREDENTIAL_INVALID: Short = 4002
private const val CLOSE_CODE_LIFETIME_ENDED: Short = 4003
private const val MAX_IMMEDIATE_COMPANION_RETRIES = 1
private const val MAX_CONSECUTIVE_COMPANION_INVALIDATIONS = 3
private const val MAX_RATE_LIMIT_DELAY_SECONDS = 60L
private val IMMEDIATE_RECONNECT_DELAY: Duration = 100.milliseconds

private val BEARER_TOKEN_REGEX = Regex("""(\bBearer\s+)[^\s,"']+""", RegexOption.IGNORE_CASE)
private val SILO_TICKET_PROTOCOL_REGEX = Regex("""(silo\.ticket\.)[^\s,"']+""", RegexOption.IGNORE_CASE)
private val SILO_API_KEY_REGEX = Regex("""\bsa_[A-Za-z0-9_\-.+/=]+""")
private val JSON_SECRET_FIELD_REGEX =
    Regex("""("(?:key|ticket|token|secret|api_key|apiKey)"\s*:\s*")([^"]*)(")""", RegexOption.IGNORE_CASE)

/**
 * Dedicated client for the long-lived Silo events WebSocket. Intentionally omits `HttpTimeout` so
 * healthy WebSocket sessions are never cut off by REST timeouts; ticket minting uses the REST client.
 */
fun createSiloWebSocketClient(
    engine: HttpClientEngine? = null,
    allowedOrigins: Set<ServerOrigin>? = null,
): HttpClient = createMediaServerWebSocketClient(engine = engine, allowedOrigins = allowedOrigins)

/** Builds the Silo events WebSocket endpoint (`ws(s)://host:port/api/v2/events/ws?channels=...`). */
fun siloWebSocketUrl(
    baseUrl: String,
    channels: String = DEFAULT_DECLARED_CHANNELS,
): String {
    val suffix =
        if (channels.isNotBlank()) {
            "$EVENTS_WS_PATH?channels=${URLEncoder.encode(channels, StandardCharsets.UTF_8)}"
        } else {
            EVENTS_WS_PATH
        }
    return toWebSocketUrl(baseUrl, suffix)
}

/** Redacts Bearer tokens, Silo API keys, single-use WS tickets, JSON secrets, and explicit secrets before logging. */
internal fun redactSiloSecrets(
    raw: String?,
    secret: String? = null,
): String {
    var text = raw?.takeIf { it.isNotBlank() } ?: "unexpected socket error"
    text = BEARER_TOKEN_REGEX.replace(text, "$1***")
    text = SILO_TICKET_PROTOCOL_REGEX.replace(text, "$1***")
    text = SILO_API_KEY_REGEX.replace(text, "***")
    text = JSON_SECRET_FIELD_REGEX.replace(text, "$1***$3")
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

/** Exception indicating Silo rate-limited ticket or companion-key provisioning with optional Retry-After. */
internal class SiloWsRateLimitedException(
    val retryAfter: Duration?,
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
    private val ticketHttpClient: HttpClient = httpClient,
    private val realtimeKeyManager: SiloRealtimeKeyManager? = null,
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
        val cachedCompanionKey = realtimeKeyManager?.activeKeyOrNull()
        if (cachedCompanionKey != null) {
            return mintTicketWithCachedCompanionKey(cachedCompanionKey)
        }
        return mintTicketStartingWithPrimary(replaceIfKey = null)
    }

    private suspend fun mintTicketStartingWithPrimary(replaceIfKey: String?): SiloEventsSocketTicketDto {
        return when (val primaryOutcome = requestSocketTicket(config.apiKey)) {
            is TicketRequestOutcome.Success -> {
                realtimeKeyManager?.markPrimaryKeyAuthenticated()
                primaryOutcome.ticket
            }

            is TicketRequestOutcome.AuthRejected -> {
                if (primaryOutcome.statusCode == HttpStatusCode.Forbidden.value && realtimeKeyManager != null) {
                    return provisionAndMintWithCompanionKey(
                        primaryRejection = primaryOutcome,
                        replaceIfKey = replaceIfKey,
                    )
                }
                throw primaryOutcome.toException()
            }
        }
    }

    private suspend fun mintTicketWithCachedCompanionKey(companionKey: String): SiloEventsSocketTicketDto {
        val firstAttempt = requestSocketTicket(companionKey)
        if (firstAttempt is TicketRequestOutcome.Success) {
            realtimeKeyManager?.markCompanionAuthenticated(companionKey)
            return firstAttempt.ticket
        }
        // Cached companion key was rejected (e.g., externally deleted or Silo upgraded to fix #7221).
        // Revoke/clear it and try the primary key first before minting a replacement.
        realtimeKeyManager?.revokeIfMatches(companionKey)
        return mintTicketStartingWithPrimary(replaceIfKey = companionKey)
    }

    private suspend fun provisionAndMintWithCompanionKey(
        primaryRejection: TicketRequestOutcome.AuthRejected,
        replaceIfKey: String?,
    ): SiloEventsSocketTicketDto {
        val manager = realtimeKeyManager ?: throw primaryRejection.toException()
        return when (val provisioned = manager.ensureCompanionKey(replaceIfKey = replaceIfKey)) {
            is SiloCompanionKeyResult.Provisioned -> {
                when (val companionOutcome = requestSocketTicket(provisioned.key)) {
                    is TicketRequestOutcome.Success -> {
                        manager.markCompanionAuthenticated(provisioned.key)
                        companionOutcome.ticket
                    }

                    is TicketRequestOutcome.AuthRejected -> {
                        manager.revokeIfMatches(provisioned.key)
                        throw companionOutcome.toException()
                    }
                }
            }

            is SiloCompanionKeyResult.NotPermitted -> throw primaryRejection.toException()

            is SiloCompanionKeyResult.TransientFailure -> {
                val retryAfter =
                    provisioned.retryAfterSeconds?.coerceAtMost(MAX_RATE_LIMIT_DELAY_SECONDS)?.seconds
                if (retryAfter != null) {
                    throw SiloWsRateLimitedException(retryAfter = retryAfter, message = provisioned.reason)
                }
                throw IllegalStateException(provisioned.reason)
            }
        }
    }

    private sealed interface TicketRequestOutcome {
        data class Success(
            val ticket: SiloEventsSocketTicketDto,
        ) : TicketRequestOutcome

        data class AuthRejected(
            val statusCode: Int,
            val message: String,
        ) : TicketRequestOutcome {
            fun toException(): SiloWsAuthRejectedException =
                SiloWsAuthRejectedException(statusCode = statusCode, message = message)
        }
    }

    private suspend fun requestSocketTicket(bearerToken: String): TicketRequestOutcome {
        val validatedUrl =
            requireAllowedHttpOrigin(ticketUrl, allowedHttpOrigins).fold(
                ifLeft = { throw it },
                ifRight = { it },
            )
        val response =
            ticketHttpClient.post(validatedUrl) {
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                header(HttpHeaders.Authorization, "Bearer $bearerToken")
            }
        if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
            val detail =
                Either.catch { response.bodyAsText() }.getOrNull()?.let {
                    extractRedactedProblemDetail(it, bearerToken)
                }
            val suffix = detail?.let { ": $it" }.orEmpty()
            return TicketRequestOutcome.AuthRejected(
                statusCode = response.status.value,
                message = "Silo rejected WebSocket ticket request (HTTP ${response.status.value})$suffix",
            )
        }
        if (response.status == HttpStatusCode.TooManyRequests) {
            Either.catch { response.bodyAsText() }.fold(ifLeft = {}, ifRight = {})
            val retryAfter =
                parseRetryAfterSeconds(response.headers[HttpHeaders.RetryAfter])
                    ?.coerceAtMost(MAX_RATE_LIMIT_DELAY_SECONDS)
                    ?.seconds
            throw SiloWsRateLimitedException(
                retryAfter = retryAfter,
                message = "Silo rate-limited WebSocket ticket request (HTTP 429)",
            )
        }
        if (!response.status.isSuccess()) {
            Either.catch { response.bodyAsText() }.fold(ifLeft = {}, ifRight = {})
            throw IllegalStateException("Silo returned HTTP ${response.status.value} while minting WebSocket ticket")
        }
        val body = response.bodyAsText()
        // Never expose JsonDecodingException.message because it embeds the raw JSON ticket payload.
        val ticket =
            Either
                .catch { MiruJson.decodeFromString<SiloEventsSocketTicketDto>(body) }
                .fold(
                    ifLeft = { err ->
                        throw IllegalStateException(
                            "Failed to decode Silo WebSocket ticket response (${err::class.simpleName})",
                        )
                    },
                    ifRight = { it },
                )
        return TicketRequestOutcome.Success(ticket)
    }
}

/**
 * Consumes Silo's ticket-authenticated `/api/v2/events/ws` WebSocket (`sessions` and `catalog`
 * channels), emits canonical [app.hononeko.miru.adapter.MediaServerEvent]s, and reconnects cleanly
 * across Silo's 4-hour connection lifetime (`4003`), access changes (`4001`), and transient outages.
 */
class SiloNotificationListener(
    private val connector: SiloNotificationConnector,
    scope: CoroutineScope,
    backoff: BackoffPolicy = BackoffPolicy(),
    random: Random = Random.Default,
    timeSource: TimeSource = TimeSource.Monotonic,
    private val secretToRedact: String? = null,
    private val subscribedChannels: List<String> =
        listOf(
            SiloNotificationParser.CHANNEL_SESSIONS,
            SiloNotificationParser.CHANNEL_CATALOG,
        ),
    private val realtimeKeyManager: SiloRealtimeKeyManager? = null,
) : ReconnectingNotificationListener(
        scope = scope,
        backoff = backoff,
        random = random,
        timeSource = timeSource,
        coroutineName = "silo-ws-listener",
        transportLabel = "Silo notification socket",
        stateLogKey = "silo.ws.state",
        logger = LoggerFactory.getLogger(SiloNotificationListener::class.java),
        authRejectedReason = "auth rejected by Silo (check server API key and admin:monitor:read scope)",
    ) {
    private val stableSessionResetAfter: Duration = backoff.resetAfter
    private var consecutiveRapidCompanionInvalidations: Int = 0

    override val usesManagedCompanionCredential: Boolean
        get() = realtimeKeyManager?.isUsingManagedCompanionKey == true

    override suspend fun stop() {
        try {
            super.stop()
        } finally {
            realtimeKeyManager?.revokeActiveKey()
        }
    }

    override suspend fun runSession(session: NotificationSessionHandle): NotificationSessionDisconnect {
        var accessChangedFrame = false
        var connectedMark: TimeMark? = null
        val closeOutcome =
            Either
                .catch {
                    connector.connect(
                        onConnected = { _ ->
                            connectedMark = timeSource.markNow()
                            session.markConnected()
                        },
                        onFrame = { text, sendText ->
                            session.markFrameReceived()
                            if (handleFrame(text, sendText, session)) {
                                accessChangedFrame = true
                            }
                        },
                    )
                }.fold(
                    ifLeft = { err ->
                        if (err is CancellationException) throw err
                        if (connectedMark?.let { it.elapsedNow() >= stableSessionResetAfter } == true) {
                            consecutiveRapidCompanionInvalidations = 0
                        }
                        val handshakeCompanionFailure =
                            err !is SiloWsAuthRejectedException &&
                                isDefaultAuthFailure(err) &&
                                realtimeKeyManager?.hasCachedCompanionKey == true
                        if (handshakeCompanionFailure) {
                            realtimeKeyManager.revokeActiveKey()
                            return buildCompanionInvalidationDisconnect()
                        }
                        throw err
                    },
                    ifRight = { it },
                )

        val closeCode = closeOutcome.code
        val stayedStable = connectedMark?.let { it.elapsedNow() >= stableSessionResetAfter } == true
        if (stayedStable || closeCode != CLOSE_CODE_CREDENTIAL_INVALID) {
            consecutiveRapidCompanionInvalidations = 0
        }

        val companionInvalidated =
            closeCode == CLOSE_CODE_CREDENTIAL_INVALID && realtimeKeyManager?.hasCachedCompanionKey == true
        if (companionInvalidated) {
            realtimeKeyManager.invalidateCachedKey()
            return buildCompanionInvalidationDisconnect()
        }

        val authFailure = closeCode == CLOSE_CODE_CREDENTIAL_INVALID
        val immediateRotate =
            !authFailure &&
                (
                    accessChangedFrame ||
                        closeCode == CLOSE_CODE_ACCESS_CHANGED ||
                        closeCode == CLOSE_CODE_LIFETIME_ENDED
                )
        val reason =
            when {
                authFailure -> "auth rejected by Silo (check server API key and admin:monitor:read scope)"
                closeCode == CLOSE_CODE_LIFETIME_ENDED -> "Silo socket lifetime ended; rotating ticket"
                accessChangedFrame || closeCode == CLOSE_CODE_ACCESS_CHANGED -> "Silo access changed; rotating ticket"
                !closeOutcome.reason.isNullOrBlank() -> sanitizeReason(closeOutcome.reason)
                else -> "socket closed"
            }
        return NotificationSessionDisconnect(
            authFailure = authFailure,
            immediateReconnectDelay = if (immediateRotate) IMMEDIATE_RECONNECT_DELAY else null,
            reason = reason,
        )
    }

    private fun buildCompanionInvalidationDisconnect(): NotificationSessionDisconnect {
        consecutiveRapidCompanionInvalidations += 1
        return when {
            consecutiveRapidCompanionInvalidations <= MAX_IMMEDIATE_COMPANION_RETRIES ->
                NotificationSessionDisconnect(
                    authFailure = false,
                    immediateReconnectDelay = IMMEDIATE_RECONNECT_DELAY,
                    reason = "Silo realtime companion key invalidated; provisioning replacement",
                )

            consecutiveRapidCompanionInvalidations <= MAX_CONSECUTIVE_COMPANION_INVALIDATIONS ->
                NotificationSessionDisconnect(
                    authFailure = false,
                    immediateReconnectDelay = null,
                    reason = "Silo realtime companion key repeatedly invalidated; retrying with backoff",
                )

            else ->
                NotificationSessionDisconnect(
                    authFailure = true,
                    immediateReconnectDelay = null,
                    reason = "Silo realtime companion key rejected repeatedly; backing off",
                )
        }
    }

    override fun sanitizeReason(raw: String?): String {
        var text = redactSiloSecrets(raw, secretToRedact)
        for (secret in realtimeKeyManager?.secretsToRedact().orEmpty()) {
            text = redactSiloSecrets(text, secret)
        }
        return text
    }

    override fun isAuthFailure(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.any { it is SiloWsAuthRejectedException } ||
            super.isAuthFailure(error)

    override fun classifyFailure(error: Throwable): NotificationSessionDisconnect =
        when (error) {
            is SiloWsAuthRejectedException ->
                NotificationSessionDisconnect(
                    authFailure = true,
                    reason = sanitizeReason(error.message),
                )

            is SiloWsRateLimitedException ->
                NotificationSessionDisconnect(
                    authFailure = false,
                    minimumReconnectDelay = error.retryAfter,
                    reason = sanitizeReason(error.message),
                )

            else -> super.classifyFailure(error)
        }

    /** Returns true when Silo sent `access_changed` and the connection is rotating immediately. */
    private suspend fun handleFrame(
        text: String,
        sendText: suspend (String) -> Unit,
        session: NotificationSessionHandle,
    ): Boolean {
        var accessChanged = false
        SiloNotificationParser.parse(text).fold(
            ifLeft = { error ->
                logger.debug("Dropping unparseable Silo notification: {}", sanitizeReason(error.message))
            },
            ifRight = { result ->
                when (result) {
                    is SiloWsParseResult.Hello -> {
                        if (result.requiresSubscribe) {
                            sendText(MiruJson.encodeToString(SiloWsSubscribeFrame(channels = subscribedChannels)))
                        }
                    }

                    is SiloWsParseResult.SessionLifecycle -> session.emitEvent(result.event)

                    SiloWsParseResult.SessionsRefreshCue -> session.emitReconnectCue()

                    is SiloWsParseResult.CatalogChanged -> session.emitEvent(result.event)

                    SiloWsParseResult.AccessChanged -> accessChanged = true

                    is SiloWsParseResult.ServerError -> {
                        logger.warn(
                            "Silo WebSocket server error {} {}",
                            kv("code", result.code ?: "unknown"),
                            kv("reason", sanitizeReason(result.message ?: "unknown error")),
                        )
                    }

                    SiloWsParseResult.Ignored -> Unit
                }
                Unit
            },
        )
        return accessChanged
    }
}
