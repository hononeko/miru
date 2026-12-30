package app.hononeko.miru.adapter.dispatcharr

import app.hononeko.miru.adapter.BackoffPolicy
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.http.JwtLease
import app.hononeko.miru.adapter.http.NotificationSessionDisconnect
import app.hononeko.miru.adapter.http.NotificationSessionHandle
import app.hononeko.miru.adapter.http.ReconnectingNotificationListener
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.createMediaServerWebSocketClient
import app.hononeko.miru.adapter.http.ensureWebSocketOriginAllowed
import app.hononeko.miru.adapter.http.toWebSocketUrl
import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readReason
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.random.Random
import kotlin.time.TimeSource

private const val DISPATCHARR_WS_PATH = "/ws/"
private val SESSION_UPDATE_TYPES =
    setOf(
        "channel_stats",
        "vod_stats",
        "timeshift_stats",
        "vod_started",
        "vod_stopped",
    )

/**
 * Dedicated Ktor WebSocket client for Dispatcharr's `/ws/` updates stream. Omits `HttpTimeout` so
 * healthy sockets stay open indefinitely across idle periods.
 */
fun createDispatcharrWebSocketClient(
    engine: HttpClientEngine? = null,
    allowedOrigins: Set<ServerOrigin>? = null,
): HttpClient = createMediaServerWebSocketClient(engine = engine, allowedOrigins = allowedOrigins)

/** Builds the Dispatcharr WebSocket URL (`ws(s)://host:port/ws/?token=<jwt>`). */
fun dispatcharrWebSocketUrl(
    baseUrl: String,
    accessToken: String,
): String {
    val encoded = URLEncoder.encode(accessToken, StandardCharsets.UTF_8)
    return toWebSocketUrl(baseUrl, "$DISPATCHARR_WS_PATH?token=$encoded")
}

/** Parsed outcome of a single inbound Dispatcharr `/ws/` text frame. */
sealed interface DispatcharrWsParseResult {
    data object ConnectionEstablished : DispatcharrWsParseResult

    data class SessionsInvalidated(
        val reason: String,
    ) : DispatcharrWsParseResult

    data object Ignored : DispatcharrWsParseResult
}

/**
 * Pure parser for Dispatcharr's `MyWebSocketConsumer` frames (`connection_established`,
 * `channel_stats`, `vod_stats`, `timeshift_stats`, `vod_started`, `vod_stopped`).
 */
object DispatcharrNotificationParser {
    fun parse(text: String): DispatcharrWsParseResult {
        val root =
            Either.catch { DispatcharrJson.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: return DispatcharrWsParseResult.Ignored
        val topType = root["type"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase(Locale.ROOT)
        if (topType == "connection_established") {
            return DispatcharrWsParseResult.ConnectionEstablished
        }
        val dataObj = root["data"] as? JsonObject
        val dataType = dataObj?.get("type")?.jsonPrimitive?.contentOrNull?.trim()?.lowercase(Locale.ROOT)
        val effectiveType = dataType ?: topType ?: return DispatcharrWsParseResult.Ignored
        return if (effectiveType in SESSION_UPDATE_TYPES) {
            DispatcharrWsParseResult.SessionsInvalidated(reason = effectiveType)
        } else {
            DispatcharrWsParseResult.Ignored
        }
    }
}

/** Close outcome of a single Dispatcharr WebSocket session. */
data class DispatcharrWsSessionClose(
    val code: Short? = null,
    val reason: String? = null,
    val receivedAnyFrame: Boolean = false,
)

/** Exception signalling that Dispatcharr rejected WebSocket JWT authentication. */
internal class DispatcharrWsAuthRejectedException(
    message: String,
) : RuntimeException(message)

/** Opens a single Dispatcharr `/ws/` WebSocket session. */
fun interface DispatcharrNotificationConnector {
    suspend fun connect(
        onConnected: suspend () -> Unit,
        onFrame: suspend (String) -> Unit,
    ): DispatcharrWsSessionClose
}

/**
 * Ktor WebSocket connector for Dispatcharr's JWT-authenticated `/ws/?token=<jwt>` endpoint.
 *
 * Dispatcharr's `JWTAuthMiddleware` closes unauthenticated or expired-JWT connections immediately
 * before sending `connection_established`. When a socket closes with zero received frames, this
 * connector refreshes the JWT once and retries before surfacing an auth rejection.
 */
class KtorDispatcharrNotificationConnector(
    private val httpClient: HttpClient,
    private val authSession: DispatcharrAuthSession,
) : DispatcharrNotificationConnector {
    private val allowedWsOrigin = ServerOrigin.fromWebSocketBaseUrl(authSession.normalizedBaseUrl)

    override suspend fun connect(
        onConnected: suspend () -> Unit,
        onFrame: suspend (String) -> Unit,
    ): DispatcharrWsSessionClose {
        val initialLease =
            authSession.currentJwtLease().fold(
                ifLeft = { err -> throw mapJwtError(err) },
                ifRight = { it },
            )
        val firstAttempt =
            Either.catch { openOnceWithAuthInvalidation(initialLease, onConnected, onFrame) }
        val firstClose =
            firstAttempt.fold(
                ifLeft = { err ->
                    if (err is CancellationException) throw err
                    if (!ReconnectingNotificationListener.isDefaultAuthFailure(err)) {
                        throw err
                    }
                    null
                },
                ifRight = { close -> close },
            )
        if (firstClose != null && firstClose.receivedAnyFrame) {
            return firstClose
        }

        // Dispatcharr rejects/closes expired JWT sockets with HTTP 401/403 or before connection_established.
        val refreshedLease =
            authSession.refreshJwtAfterUnauthorized(initialLease).fold(
                ifLeft = { err -> throw mapJwtError(err) },
                ifRight = { it },
            )
        val retryClose =
            Either
                .catch { openOnceWithAuthInvalidation(refreshedLease, onConnected, onFrame) }
                .fold(
                    ifLeft = { err ->
                        if (err is CancellationException) throw err
                        if (ReconnectingNotificationListener.isDefaultAuthFailure(err)) {
                            throw DispatcharrWsAuthRejectedException(
                                err.message?.takeIf { it.isNotBlank() }
                                    ?: "Dispatcharr rejected WebSocket authentication after JWT refresh",
                            )
                        }
                        throw err
                    },
                    ifRight = { it },
                )
        if (!retryClose.receivedAnyFrame) {
            authSession.invalidateJwtToken(refreshedLease.accessToken)
            throw DispatcharrWsAuthRejectedException(
                "Dispatcharr closed WebSocket immediately after JWT refresh (check admin credentials)",
            )
        }
        return retryClose
    }

    private suspend fun openOnceWithAuthInvalidation(
        lease: JwtLease<Unit>,
        onConnected: suspend () -> Unit,
        onFrame: suspend (String) -> Unit,
    ): DispatcharrWsSessionClose =
        Either
            .catch { openOnce(lease, onConnected, onFrame) }
            .fold(
                ifLeft = { err ->
                    if (err is CancellationException) throw err
                    if (ReconnectingNotificationListener.isDefaultAuthFailure(err)) {
                        val sanitized = authSession.sanitize(err.message.orEmpty())
                        authSession.invalidateJwtToken(lease.accessToken)
                        throw DispatcharrWsAuthRejectedException(sanitized)
                    }
                    throw err
                },
                ifRight = { it },
            )

    private suspend fun openOnce(
        lease: JwtLease<Unit>,
        onConnected: suspend () -> Unit,
        onFrame: suspend (String) -> Unit,
    ): DispatcharrWsSessionClose {
        val wsUrl = dispatcharrWebSocketUrl(authSession.normalizedBaseUrl, lease.accessToken)
        ensureWebSocketOriginAllowed(wsUrl, allowedWsOrigin)
        var closeCode: Short? = null
        var closeReasonText: String? = null
        var receivedAnyFrame = false

        httpClient.webSocket(urlString = wsUrl) {
            for (frame in incoming) {
                when (frame) {
                    is Frame.Text -> {
                        if (!receivedAnyFrame) {
                            receivedAnyFrame = true
                            onConnected()
                        }
                        onFrame(frame.readText())
                    }

                    is Frame.Close -> {
                        val parsed = frame.readReason()
                        closeCode = parsed?.code
                        closeReasonText = parsed?.message
                    }

                    else -> Unit
                }
            }
            if (closeCode == null) {
                val reason = closeReason.await()
                if (reason != null) {
                    closeCode = reason.code
                    closeReasonText = reason.message
                }
            }
        }
        return DispatcharrWsSessionClose(
            code = closeCode,
            reason = closeReasonText,
            receivedAnyFrame = receivedAnyFrame,
        )
    }

    private fun mapJwtError(err: MiruError): Exception =
        if (err is MiruError.UpstreamAuthError) {
            DispatcharrWsAuthRejectedException(authSession.sanitize(err.message))
        } else {
            IOException(authSession.sanitize(err.message))
        }
}

/**
 * [app.hononeko.miru.adapter.MediaServerNotificationSource] consuming Dispatcharr's `/ws/`
 * WebSocket (`channel_stats`, `vod_stats`, `timeshift_stats`, `vod_started`, `vod_stopped`) and
 * emitting [MediaServerEvent.SessionsInvalidated] cues to trigger debounced session reconciliation.
 */
class DispatcharrNotificationListener(
    private val connector: DispatcharrNotificationConnector,
    scope: CoroutineScope,
    backoff: BackoffPolicy = BackoffPolicy(),
    random: Random = Random.Default,
    timeSource: TimeSource = TimeSource.Monotonic,
    private val sanitizer: (String) -> String = { UrlRedactor.sanitizeErrorText(it) },
) : ReconnectingNotificationListener(
        scope = scope,
        backoff = backoff,
        random = random,
        timeSource = timeSource,
        coroutineName = "dispatcharr-ws-listener",
        transportLabel = "Dispatcharr notification socket",
        stateLogKey = "dispatcharr.ws.state",
        logger = LoggerFactory.getLogger(DispatcharrNotificationListener::class.java),
        authRejectedReason = "auth rejected by Dispatcharr (check admin username/password)",
        // connection_established arrives immediately on connect; measure stability by uptime.
        countFrameAsStable = false,
        defaultClosedReason = "Dispatcharr WebSocket closed",
    ) {
    override suspend fun runSession(session: NotificationSessionHandle): NotificationSessionDisconnect {
        val close =
            connector.connect(
                onConnected = { session.markConnected() },
                onFrame = { text ->
                    session.markFrameReceived()
                    when (val parsed = DispatcharrNotificationParser.parse(text)) {
                        is DispatcharrWsParseResult.SessionsInvalidated -> {
                            session.emitEvent(MediaServerEvent.SessionsInvalidated(reason = parsed.reason))
                        }

                        DispatcharrWsParseResult.ConnectionEstablished,
                        DispatcharrWsParseResult.Ignored,
                        -> Unit
                    }
                },
            )
        val reason =
            close.reason?.takeIf { it.isNotBlank() }?.let(::sanitizeReason)
                ?: "Dispatcharr WebSocket closed"
        return NotificationSessionDisconnect(reason = reason)
    }

    override fun sanitizeReason(raw: String?): String =
        sanitizer(raw?.takeIf { it.isNotBlank() } ?: "Dispatcharr WebSocket closed")

    override fun isAuthFailure(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.any { it is DispatcharrWsAuthRejectedException } ||
            super.isAuthFailure(error)

    override fun classifyFailure(error: Throwable): NotificationSessionDisconnect =
        if (isAuthFailure(error)) {
            NotificationSessionDisconnect(
                authFailure = true,
                reason = sanitizeReason(error.message),
            )
        } else {
            super.classifyFailure(error)
        }
}
