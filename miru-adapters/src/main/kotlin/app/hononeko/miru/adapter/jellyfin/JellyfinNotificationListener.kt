package app.hononeko.miru.adapter.jellyfin

import app.hononeko.miru.adapter.BackoffPolicy
import app.hononeko.miru.adapter.http.NotificationSessionDisconnect
import app.hononeko.miru.adapter.http.NotificationSessionHandle
import app.hononeko.miru.adapter.http.ReconnectingNotificationListener
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.createMediaServerWebSocketClient
import app.hononeko.miru.adapter.http.ensureWebSocketOriginAllowed
import app.hononeko.miru.adapter.http.toWebSocketUrl
import app.hononeko.miru.config.JellyfinConfig
import app.hononeko.miru.domain.MiruJson
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import org.slf4j.LoggerFactory
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlin.random.Random
import kotlin.time.TimeSource

private const val SOCKET_PATH = "/socket"
private const val DEFAULT_SESSIONS_START_DATA = "0,1500"

fun createJellyfinWebSocketClient(
    engine: HttpClientEngine? = null,
    allowedOrigins: Set<ServerOrigin>? = null,
): HttpClient = createMediaServerWebSocketClient(engine = engine, allowedOrigins = allowedOrigins)

/** Builds the Jellyfin WebSocket endpoint (`ws(s)://host:port/socket`) from the Jellyfin base URL. */
fun jellyfinWebSocketUrl(baseUrl: String): String = toWebSocketUrl(baseUrl, SOCKET_PATH)

/** Redacts query API keys, MediaBrowser header tokens, and explicit secret literals from strings before logging. */
internal fun redactJellyfinSecrets(
    raw: String?,
    secret: String? = null,
): String {
    var text = raw?.takeIf { it.isNotBlank() } ?: "unexpected socket error"
    text = API_KEY_QUERY_REGEX.replace(text, "$1***")
    text = MEDIA_BROWSER_TOKEN_REGEX.replace(text, "$1***")
    if (!secret.isNullOrEmpty()) {
        text = text.replace(secret, "***")
        val encoded = URLEncoder.encode(secret, StandardCharsets.UTF_8)
        if (encoded.isNotEmpty()) {
            text = text.replace(encoded, "***")
        }
    }
    return text
}

private val API_KEY_QUERY_REGEX = Regex("([?&](?:api_key|apikey)=)[^&\\s]+", RegexOption.IGNORE_CASE)
private val MEDIA_BROWSER_TOKEN_REGEX = Regex("""(\bToken="?)([^",\s]+)""", RegexOption.IGNORE_CASE)

/**
 * Opens a single Jellyfin WebSocket session, invoking [onConnected] with a `sendText` callback
 * once connected, [onFrame] for each inbound text frame, and returning when the session ends.
 */
fun interface JellyfinNotificationConnector {
    suspend fun connect(
        onConnected: suspend (sendText: suspend (String) -> Unit) -> Unit,
        onFrame: suspend (String, suspend (String) -> Unit) -> Unit,
    )
}

class KtorJellyfinNotificationConnector(
    private val httpClient: HttpClient,
    config: JellyfinConfig,
    appVersion: String = "1.0.0",
) : JellyfinNotificationConnector {
    private val allowedOrigin = ServerOrigin.fromWebSocketBaseUrl(config.baseUrl)
    private val deviceId = config.clientIdentifier?.trim()?.takeIf { it.isNotEmpty() } ?: "miru"
    private val url = jellyfinWebSocketUrl(config.baseUrl)
    private val authHeaderValue = buildMediaBrowserAuthHeader(config.apiKey, deviceId, appVersion)

    override suspend fun connect(
        onConnected: suspend (sendText: suspend (String) -> Unit) -> Unit,
        onFrame: suspend (String, suspend (String) -> Unit) -> Unit,
    ) {
        ensureWebSocketOriginAllowed(url, allowedOrigin)
        httpClient.webSocket(
            urlString = url,
            request = {
                header(HttpHeaders.Authorization, authHeaderValue)
            },
        ) {
            val sendText: suspend (String) -> Unit = { payload ->
                send(Frame.Text(payload))
            }
            onConnected(sendText)
            for (frame in incoming) {
                if (frame is Frame.Text) {
                    onFrame(frame.readText(), sendText)
                }
            }
        }
    }
}

/**
 * Consumes Jellyfin's `/socket` WebSocket, sends `SessionsStart`, responds to `ForceKeepAlive`,
 * emits [app.hononeko.miru.adapter.MediaServerEvent]s, and reconnects with exponential backoff + jitter.
 */
class JellyfinNotificationListener(
    private val connector: JellyfinNotificationConnector,
    scope: CoroutineScope,
    backoff: BackoffPolicy = BackoffPolicy(),
    random: Random = Random.Default,
    timeSource: TimeSource = TimeSource.Monotonic,
    private val secretToRedact: String? = null,
    private val sessionsStartData: String = DEFAULT_SESSIONS_START_DATA,
) : ReconnectingNotificationListener(
        scope = scope,
        backoff = backoff,
        random = random,
        timeSource = timeSource,
        coroutineName = "jellyfin-ws-listener",
        transportLabel = "Jellyfin notification socket",
        stateLogKey = "jellyfin.ws.state",
        logger = LoggerFactory.getLogger(JellyfinNotificationListener::class.java),
        authRejectedReason = "auth rejected by Jellyfin (check server API key)",
    ) {
    private val activeWsSessions = linkedMapOf<String, String?>()

    override suspend fun runSession(session: NotificationSessionHandle): NotificationSessionDisconnect? {
        activeWsSessions.clear()
        connector.connect(
            onConnected = { sendText ->
                sendText(
                    MiruJson.encodeToString(
                        JellyfinWsOutboundFrame(
                            messageType = "SessionsStart",
                            data = sessionsStartData,
                        ),
                    ),
                )
                session.markConnected()
            },
            onFrame = { text, sendText ->
                session.markFrameReceived()
                handleFrame(text, sendText, session)
            },
        )
        return null
    }

    override fun sanitizeReason(raw: String?): String = redactJellyfinSecrets(raw, secretToRedact)

    private suspend fun handleFrame(
        text: String,
        sendText: suspend (String) -> Unit,
        session: NotificationSessionHandle,
    ) {
        JellyfinNotificationParser.parse(text).fold(
            ifLeft = { error ->
                logger.debug("Dropping unparseable Jellyfin notification: {}", redactJellyfinSecrets(error.message, secretToRedact))
            },
            ifRight = { result ->
                when (result) {
                    JellyfinWsParseResult.KeepAliveRequested -> {
                        sendText(MiruJson.encodeToString(JellyfinWsOutboundFrame(messageType = "KeepAlive")))
                    }

                    JellyfinWsParseResult.KeepAliveAck,
                    JellyfinWsParseResult.Ignored,
                    -> Unit

                    is JellyfinWsParseResult.SessionsUpdate -> {
                        val events = JellyfinNotificationParser.toPlayingEvents(result.sessions, activeWsSessions)
                        events.forEach(session::emitEvent)
                    }

                    is JellyfinWsParseResult.LibraryUpdate -> {
                        result.events.forEach(session::emitEvent)
                    }
                }
            },
        )
    }
}
