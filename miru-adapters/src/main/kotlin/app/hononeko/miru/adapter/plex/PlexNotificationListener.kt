package app.hononeko.miru.adapter.plex

import app.hononeko.miru.adapter.BackoffPolicy
import app.hononeko.miru.adapter.http.NotificationSessionDisconnect
import app.hononeko.miru.adapter.http.NotificationSessionHandle
import app.hononeko.miru.adapter.http.ReconnectingNotificationListener
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.createMediaServerWebSocketClient
import app.hononeko.miru.adapter.http.ensureWebSocketOriginAllowed
import app.hononeko.miru.adapter.http.toWebSocketUrl
import app.hononeko.miru.config.PlexConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import org.slf4j.LoggerFactory
import kotlin.random.Random
import kotlin.time.TimeSource

private const val NOTIFICATIONS_PATH = "/:/websockets/notifications"
private const val PLEX_TOKEN_HEADER = "X-Plex-Token"

/**
 * Dedicated client for the long-lived notification socket. Kept separate from the REST client so its
 * request timeout never terminates a healthy WebSocket session.
 */
fun createPlexWebSocketClient(
    engine: HttpClientEngine? = null,
    allowedOrigins: Set<ServerOrigin>? = null,
): HttpClient = createMediaServerWebSocketClient(engine = engine, allowedOrigins = allowedOrigins)

/** Builds the notifications endpoint (`ws(s)://host:port/:/websockets/notifications`) from the Plex base URL. */
fun plexNotificationsUrl(baseUrl: String): String = toWebSocketUrl(baseUrl, NOTIFICATIONS_PATH)

/**
 * Opens a single notification session. Implementations must invoke [onConnected] once the socket is
 * established, [onFrame] for each text frame, and return (or throw) when the session ends.
 */
fun interface PlexNotificationConnector {
    suspend fun connect(
        onConnected: suspend () -> Unit,
        onFrame: suspend (String) -> Unit,
    )
}

class KtorPlexNotificationConnector(
    private val httpClient: HttpClient,
    config: PlexConfig,
) : PlexNotificationConnector {
    private val allowedOrigin = ServerOrigin.fromWebSocketBaseUrl(config.baseUrl)
    private val url = plexNotificationsUrl(config.baseUrl)
    private val token = config.token

    override suspend fun connect(
        onConnected: suspend () -> Unit,
        onFrame: suspend (String) -> Unit,
    ) {
        ensureWebSocketOriginAllowed(url, allowedOrigin)
        httpClient.webSocket(urlString = url, request = { header(PLEX_TOKEN_HEADER, token) }) {
            onConnected()
            for (frame in incoming) {
                if (frame is Frame.Text) {
                    onFrame(frame.readText())
                }
            }
        }
    }
}

/**
 * Consumes Plex's real-time notification WebSocket, exposing parsed [app.hononeko.miru.adapter.MediaServerEvent]s
 * as a hot flow and reconnecting with exponential backoff + jitter whenever the socket drops.
 */
class PlexNotificationListener(
    private val connector: PlexNotificationConnector,
    scope: CoroutineScope,
    backoff: BackoffPolicy = BackoffPolicy(),
    random: Random = Random.Default,
    timeSource: TimeSource = TimeSource.Monotonic,
    private val secretToRedact: String? = null,
) : ReconnectingNotificationListener(
        scope = scope,
        backoff = backoff,
        random = random,
        timeSource = timeSource,
        coroutineName = "plex-ws-listener",
        transportLabel = "Plex notification socket",
        stateLogKey = "plex.ws.state",
        logger = LoggerFactory.getLogger(PlexNotificationListener::class.java),
        authRejectedReason = "auth rejected by Plex (check server token)",
    ) {
    override suspend fun runSession(session: NotificationSessionHandle): NotificationSessionDisconnect? {
        connector.connect(
            onConnected = { session.markConnected() },
            onFrame = { text ->
                session.markFrameReceived()
                PlexNotificationParser.parse(text).fold(
                    ifLeft = { error -> logger.debug("Dropping unparseable Plex notification: {}", error.message) },
                    ifRight = { events -> events.forEach(session::emitEvent) },
                )
            },
        )
        return null
    }

    override fun sanitizeReason(raw: String?): String {
        val text = raw?.takeIf { it.isNotBlank() } ?: "unexpected socket error"
        val secret = secretToRedact
        return if (!secret.isNullOrEmpty()) text.replace(secret, "***") else text
    }
}
