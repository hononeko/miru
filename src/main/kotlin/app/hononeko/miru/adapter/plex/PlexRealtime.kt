package app.hononeko.miru.adapter.plex

import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.adapter.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.webSocketAllowedOrigins
import app.hononeko.miru.config.PlexConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.session.ActiveSessionsSink
import app.hononeko.miru.session.LoggingActiveSessionsSink
import app.hononeko.miru.session.SessionReconciler
import app.hononeko.miru.session.SessionStateEngine
import arrow.core.Either
import arrow.core.flatMap
import arrow.core.left
import arrow.core.right
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.websocket.WebSocketCapability
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

private val logger = LoggerFactory.getLogger("app.hononeko.miru.adapter.plex.PlexRealtime")

class PlexRealtime(
    private val listener: PlexNotificationListener?,
    private val reconciler: SessionReconciler,
    private val ownedScope: CoroutineScope? = null,
    private val onClose: () -> Unit = {},
) : RealtimeLifecycle {
    override fun start() {
        listener?.start()
        reconciler.start()
    }

    override suspend fun stop() {
        try {
            coroutineScope {
                launch { reconciler.stop() }
                listener?.let { active -> launch { active.stop() } }
            }
        } finally {
            ownedScope?.cancel()
            onClose()
        }
    }
}

/** Wiring for the Plex adapter and its real-time pipeline. */
class PlexRuntime(
    val adapter: MediaServerAdapter,
    val realtime: PlexRealtime,
    val sessionEngine: SessionStateEngine? = null,
    val serverIdProvider: (suspend () -> Either<MiruError, String>)? = null,
)

fun buildPlexRuntime(
    config: PlexConfig,
    sink: ActiveSessionsSink? = null,
    databaseHandle: DatabaseHandle? = null,
    sessionConfig: SessionConfig = SessionConfig(),
    httpClientEngine: HttpClientEngine? = null,
    plexTvBaseUrl: String? = PlexMediaServerAdapter.DEFAULT_PLEX_TV_BASE_URL,
): PlexRuntime {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("plex-realtime"))
    val ownedSharedEngine = if (httpClientEngine == null) SharedMediaServerHttpEngine() else null
    val resolvedRestEngine = httpClientEngine ?: ownedSharedEngine?.engine
    val resolvedWsEngine =
        when {
            ownedSharedEngine != null -> ownedSharedEngine.engine
            httpClientEngine != null && WebSocketCapability in httpClientEngine.supportedCapabilities -> httpClientEngine
            else -> null
        }
    val restClient =
        createPlexHttpClient(
            engine = resolvedRestEngine,
            requestTimeoutMs = config.requestTimeoutSeconds * 1_000L,
            allowedOrigins = plexAllowedRestOrigins(config.baseUrl, plexTvBaseUrl),
        )
    val wsClient =
        if (config.websocketEnabled) {
            createPlexWebSocketClient(
                engine = resolvedWsEngine,
                allowedOrigins = webSocketAllowedOrigins(config.baseUrl),
            )
        } else {
            null
        }

    val listener =
        wsClient?.let {
            PlexNotificationListener(
                connector = KtorPlexNotificationConnector(httpClient = it, config = config),
                scope = scope,
                secretToRedact = config.token,
            )
        }
    val adapter =
        PlexMediaServerAdapter(
            config = config,
            httpClient = restClient,
            plexTvBaseUrl = plexTvBaseUrl,
            eventSource = listener?.events ?: emptyFlow(),
        )
    val serverIdProvider =
        databaseHandle?.let { handle ->
            createLazyServerIdProvider(
                adapter = adapter,
                baseUrl = config.baseUrl,
                mediaServerRepository = ExposedMediaServerRepository(handle),
            )
        }
    val sessionEngine =
        if (sink == null && databaseHandle != null && serverIdProvider != null) {
            val userRepository = ExposedUserRepository(databaseHandle)
            val activeSessionRepository = ExposedActiveSessionRepository(databaseHandle)
            val playbackHistoryRepository = ExposedPlaybackHistoryRepository(databaseHandle)
            SessionStateEngine(
                serverIdProvider = serverIdProvider,
                userRepository = userRepository,
                activeSessionRepository = activeSessionRepository,
                playbackHistoryRepository = playbackHistoryRepository,
                config = sessionConfig,
            )
        } else {
            sink as? SessionStateEngine
        }
    val resolvedSink = sink ?: sessionEngine ?: LoggingActiveSessionsSink()
    val reconciler =
        SessionReconciler(
            adapter = adapter,
            sink = resolvedSink,
            scope = scope,
            interval = config.pollIntervalSeconds.seconds,
            reconnectSignals = listener?.reconnected ?: emptyFlow(),
        )
    val realtime =
        PlexRealtime(
            listener = listener,
            reconciler = reconciler,
            ownedScope = scope,
            onClose = {
                runCatching { wsClient?.close() }
                    .onFailure { logger.debug("Failed to close Plex WebSocket client: {}", it.message) }
                runCatching { restClient.close() }
                    .onFailure { logger.debug("Failed to close Plex HTTP client: {}", it.message) }
                runCatching { ownedSharedEngine?.close() }
                    .onFailure { logger.debug("Failed to close owned Plex HTTP engine: {}", it.message) }
            },
        )
    return PlexRuntime(
        adapter = adapter,
        realtime = realtime,
        sessionEngine = sessionEngine,
        serverIdProvider = serverIdProvider,
    )
}

internal fun createLazyServerIdProvider(
    adapter: MediaServerAdapter,
    baseUrl: String,
    mediaServerRepository: MediaServerRepository,
    clock: () -> Long = System::currentTimeMillis,
    idGenerator: () -> String = { UUID.randomUUID().toString() },
): suspend () -> Either<MiruError, String> {
    val mutex = Mutex()
    var cachedServerId: String? = null
    val normalizedBaseUrl = baseUrl.trimEnd('/')

    return {
        cachedServerId?.right()
            ?: mutex.withLock {
                cachedServerId?.right()
                    ?: resolveAndCacheServerId(
                        adapter = adapter,
                        normalizedBaseUrl = normalizedBaseUrl,
                        mediaServerRepository = mediaServerRepository,
                        clock = clock,
                        idGenerator = idGenerator,
                    ).onRight { resolved -> cachedServerId = resolved }
            }
    }
}

private suspend fun resolveAndCacheServerId(
    adapter: MediaServerAdapter,
    normalizedBaseUrl: String,
    mediaServerRepository: MediaServerRepository,
    clock: () -> Long,
    idGenerator: () -> String,
): Either<MiruError, String> =
    adapter.checkHealth().fold(
        ifRight = { identity ->
            val nowMs = clock()
            val record =
                MediaServerRecord(
                    id = idGenerator(),
                    name = identity.friendlyName,
                    serverType = adapter.serverType,
                    machineId = identity.machineIdentifier,
                    baseUrl = normalizedBaseUrl,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                )
            mediaServerRepository.upsert(record).map { it.id }
        },
        ifLeft = { healthError ->
            mediaServerRepository.findAll().flatMap { servers ->
                val matching =
                    servers.firstOrNull { server ->
                        server.serverType == adapter.serverType &&
                            server.baseUrl.trimEnd('/') == normalizedBaseUrl
                    }
                matching?.id?.right() ?: healthError.left()
            }
        },
    )
