package app.hononeko.miru.metrics

import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.adapter.runtime.ServerWebsocketReconnectEvent
import app.hononeko.miru.adapter.runtime.ServerWebsocketStateEvent
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.artwork.ArtworkCacheTierStats
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.MetricsScraper
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.session.event.SessionEvent
import arrow.core.Either
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory

/**
 * Thin coordinator exposing bounded-cardinality Prometheus telemetry for Miru by wiring reactive
 * session/library/WebSocket streams to dedicated domain meter binders ([LiveStreamMetricsBinder],
 * [LibraryMetricsBinder], and [MiruMetricsTelemetry]'s cache/analytics, database/job, and
 * system/backup binders).
 */
@Suppress("LongParameterList")
class MiruMetricsService(
    private val registry: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT),
    private val sessionEvents: Flow<SessionEvent> = emptyFlow(),
    private val activeSessionsProvider: suspend () -> List<ActiveSessionRecord> = { emptyList() },
    private val librarySectionsProvider: suspend () -> Either<MiruError, List<LibrarySectionRecord>> = { Either.Right(emptyList()) },
    private val librarySyncEvents: Flow<LibrarySyncSummary> = emptyFlow(),
    private val websocketConnected: StateFlow<Boolean> = MutableStateFlow(false),
    private val websocketReconnected: Flow<Unit> = emptyFlow(),
    serverNameByIdProvider: suspend (String) -> String? = { null },
    activeWebsocketServerLabelProvider: suspend () -> String? = { null },
    allServerNamesProvider: (suspend () -> Map<String, String>)? = null,
    private val websocketStateEvents: Flow<ServerWebsocketStateEvent>? = null,
    private val websocketReconnectEvents: Flow<ServerWebsocketReconnectEvent>? = null,
    private val currentWebsocketStatesProvider: (suspend () -> List<ServerWebsocketStateEvent>)? = null,
    artworkCacheStatsProvider: ((ArtworkCacheTier) -> ArtworkCacheTierStats)? = null,
    statsCacheBytesProvider: (() -> Long)? = null,
    statsCacheEntriesProvider: (() -> Int)? = null,
    private val scope: CoroutineScope? = null,
    val telemetry: MiruMetricsTelemetry = MiruMetricsTelemetry(registry),
) : RealtimeLifecycle,
    MetricsScraper,
    AutoCloseable {
    private val logger = LoggerFactory.getLogger(MiruMetricsService::class.java)
    private val lifecycleLock = Any()
    private val gaugePublishLock = Any()
    private val stateMutex = Mutex()
    private var collectorJob: Job? = null
    private val useMultiServerWebsocket: Boolean =
        websocketStateEvents != null || currentWebsocketStatesProvider != null || websocketReconnectEvents != null

    val liveStreamBinder =
        LiveStreamMetricsBinder(
            registry = registry,
            gaugePublishLock = gaugePublishLock,
            serverNameByIdProvider = serverNameByIdProvider,
            activeWebsocketServerLabelProvider = activeWebsocketServerLabelProvider,
            allServerNamesProvider = allServerNamesProvider,
            useMultiServerWebsocket = useMultiServerWebsocket,
            initialWebsocketConnected = websocketConnected.value,
        )

    val libraryBinder =
        LibraryMetricsBinder(
            registry = registry,
            gaugePublishLock = gaugePublishLock,
        )

    init {
        artworkCacheStatsProvider?.let { telemetry.cacheAndAnalyticsBinder.registerArtworkCacheGauges(it) }
        if (statsCacheBytesProvider != null && statsCacheEntriesProvider != null) {
            registerStatsCacheGauges(statsCacheBytesProvider, statsCacheEntriesProvider)
        }
    }

    /** Registers live stats cache bytes/entries gauges once (safe to call from runtime wiring). */
    fun registerStatsCacheGauges(
        bytesProvider: () -> Long,
        entriesProvider: () -> Int,
    ) = telemetry.cacheAndAnalyticsBinder.registerStatsCacheGauges(bytesProvider, entriesProvider)

    override fun scrape(): String = synchronized(gaugePublishLock) { registry.scrape() }

    override fun start() {
        val targetScope = scope ?: return
        synchronized(lifecycleLock) {
            if (collectorJob?.isActive == true) return
            collectorJob =
                targetScope.launch(CoroutineName("miru-metrics-collectors")) {
                    runCollectors()
                }
        }
    }

    override suspend fun stop() {
        val current = synchronized(lifecycleLock) { collectorJob.also { collectorJob = null } }
        current?.cancelAndJoin()
    }

    override fun close() {
        registry.close()
    }

    private suspend fun runCollectors() {
        coroutineScope {
            launch(CoroutineName("miru-metrics-sessions")) {
                val stream =
                    if (sessionEvents is SharedFlow<SessionEvent>) {
                        sessionEvents.onSubscription { safeRun("refreshActiveSessions") { refreshActiveSessions() } }
                    } else {
                        safeRun("refreshActiveSessions") { refreshActiveSessions() }
                        sessionEvents
                    }
                stream
                    .catch { e -> logger.warn("Metrics session event stream failed: {}", e.message) }
                    .collect { event ->
                        safeRun("handleSessionEvent") { handleSessionEvent(event) }
                    }
            }

            launch(CoroutineName("miru-metrics-libraries")) {
                val stream =
                    if (librarySyncEvents is SharedFlow<LibrarySyncSummary>) {
                        librarySyncEvents.onSubscription { safeRun("refreshLibraryStats") { refreshLibraryStats() } }
                    } else {
                        safeRun("refreshLibraryStats") { refreshLibraryStats() }
                        librarySyncEvents
                    }
                stream
                    .catch { e -> logger.warn("Metrics library sync stream failed: {}", e.message) }
                    .collect {
                        safeRun("refreshLibraryStats") { refreshLibraryStats() }
                    }
            }

            if (useMultiServerWebsocket) {
                launch(CoroutineName("miru-metrics-multi-ws-state")) {
                    val wsStream = websocketStateEvents
                    val stream =
                        if (wsStream is SharedFlow<ServerWebsocketStateEvent>) {
                            wsStream.onSubscription {
                                safeRun("refreshAllWebsocketStates") { refreshAllWebsocketStates() }
                            }
                        } else {
                            safeRun("refreshAllWebsocketStates") { refreshAllWebsocketStates() }
                            wsStream
                        }
                    stream
                        ?.catch { e -> logger.warn("Metrics multi-server websocket state stream failed: {}", e.message) }
                        ?.collect { event ->
                            safeRun("handleWebsocketStateEvent") { handleWebsocketStateEvent(event) }
                        }
                }
                launch(CoroutineName("miru-metrics-multi-ws-reconnects")) {
                    websocketReconnectEvents
                        ?.catch { e -> logger.warn("Metrics multi-server websocket reconnect stream failed: {}", e.message) }
                        ?.collect { event ->
                            safeRun("recordServerWebsocketReconnect") { recordServerWebsocketReconnect(event) }
                        }
                }
            } else {
                launch(CoroutineName("miru-metrics-ws-state")) {
                    websocketConnected.collect { connected ->
                        safeRun("refreshWebsocketState") { refreshWebsocketState(connected) }
                    }
                }

                launch(CoroutineName("miru-metrics-ws-reconnects")) {
                    websocketReconnected
                        .catch { e -> logger.warn("Metrics websocket reconnect stream failed: {}", e.message) }
                        .collect {
                            safeRun("recordWebsocketReconnect") { recordWebsocketReconnect() }
                        }
                }
            }
        }
    }

    private suspend fun safeRun(
        action: String,
        block: suspend () -> Unit,
    ) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Metrics action {} failed: {}", action, e.message)
        }
    }

    suspend fun refreshActiveSessions() {
        val sessions = activeSessionsProvider()
        stateMutex.withLock {
            liveStreamBinder.replaceActiveSessions(sessions)
        }
    }

    suspend fun handleSessionEvent(event: SessionEvent) {
        stateMutex.withLock {
            liveStreamBinder.onSessionEvent(event)
        }
    }

    suspend fun refreshLibraryStats() {
        val sections =
            librarySectionsProvider().fold(
                ifLeft = { error ->
                    logger.warn("Failed refreshing library metrics: {}", error.message)
                    return
                },
                ifRight = { it },
            )
        stateMutex.withLock {
            liveStreamBinder.clearServerNameCache()
            liveStreamBinder.refreshServerNameCache()
            libraryBinder.publish(sections) { serverId -> liveStreamBinder.resolveServerLabel(serverId) }
            liveStreamBinder.publishWebsocketGauges()
        }
    }

    suspend fun refreshWebsocketState(connected: Boolean) {
        stateMutex.withLock {
            liveStreamBinder.updateSingleWebsocketState(connected)
        }
    }

    suspend fun refreshAllWebsocketStates() {
        val snapshot = currentWebsocketStatesProvider?.invoke().orEmpty()
        stateMutex.withLock {
            liveStreamBinder.replaceWebsocketStates(snapshot)
        }
    }

    suspend fun handleWebsocketStateEvent(event: ServerWebsocketStateEvent) {
        stateMutex.withLock {
            liveStreamBinder.onWebsocketStateEvent(event)
        }
    }

    suspend fun recordServerWebsocketReconnect(event: ServerWebsocketReconnectEvent) {
        stateMutex.withLock {
            liveStreamBinder.recordServerWebsocketReconnect(event)
        }
    }

    suspend fun onServerDisconnected(serverId: String? = null) {
        if (useMultiServerWebsocket) {
            stateMutex.withLock {
                if (!serverId.isNullOrBlank()) {
                    liveStreamBinder.removeWebsocketServer(serverId)
                }
            }
            refreshAllWebsocketStates()
        } else {
            refreshWebsocketState(websocketConnected.value)
        }
        refreshActiveSessions()
    }

    suspend fun onServerRemoved(serverId: String) {
        stateMutex.withLock {
            liveStreamBinder.removeServerFromCache(serverId)
            liveStreamBinder.removeWebsocketServer(serverId)
        }
        if (useMultiServerWebsocket) {
            refreshAllWebsocketStates()
        }
        refreshActiveSessions()
        refreshLibraryStats()
    }

    suspend fun recordWebsocketReconnect() {
        stateMutex.withLock {
            liveStreamBinder.recordSingleWebsocketReconnect()
        }
    }
}
