package app.hononeko.miru.metrics

import app.hononeko.miru.adapter.runtime.ServerWebsocketReconnectEvent
import app.hononeko.miru.adapter.runtime.ServerWebsocketStateEvent
import app.hononeko.miru.domain.EffectiveStreamDecision
import app.hononeko.miru.domain.classifyStreamDecision
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.session.SessionEvent
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MultiGauge
import io.micrometer.core.instrument.Tags
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry

private const val DEFAULT_SERVER_LABEL = "unknown"

/**
 * Domain meter binder for real-time stream activity, bandwidth, completed play counters,
 * WebSocket connection gauges/reconnects, and bounded server label disambiguation.
 *
 * Callers serialize mutations via [MiruMetricsService]'s state mutex and pass the shared
 * [gaugePublishLock] so Prometheus scrapes never observe partially-updated MultiGauges.
 */
class LiveStreamMetricsBinder(
    private val registry: PrometheusMeterRegistry,
    private val gaugePublishLock: Any = Any(),
    private val serverNameByIdProvider: suspend (String) -> String? = { null },
    private val activeWebsocketServerLabelProvider: suspend () -> String? = { null },
    private val allServerNamesProvider: (suspend () -> Map<String, String>)? = null,
    private val useMultiServerWebsocket: Boolean = false,
    initialWebsocketConnected: Boolean = false,
) {
    private data class ActiveStreamSeriesKey(
        val server: String,
        val decision: String,
        val location: String,
        val mediaType: String,
        val hwTranscode: String,
    )

    private data class BandwidthSeriesKey(
        val server: String,
        val location: String,
    )

    private val trackedSessions = linkedMapOf<ActiveSessionKey, ActiveSessionRecord>()
    private val serverNameCache = linkedMapOf<String, String>()
    private val trackedWebsocketStates = linkedMapOf<String, ServerWebsocketStateEvent>()
    private var lastWebsocketConnected: Boolean = initialWebsocketConnected

    private val activeStreamsGauge: MultiGauge =
        MultiGauge
            .builder(MiruMetricsService.METRIC_ACTIVE_STREAMS)
            .description("Current number of active media playback streams")
            .register(registry)

    private val activeBandwidthGauge: MultiGauge =
        MultiGauge
            .builder(MiruMetricsService.METRIC_ACTIVE_BANDWIDTH_KBPS)
            .description("Current aggregate bandwidth of active streams in kbps")
            .register(registry)

    private val websocketConnectedGauge: MultiGauge =
        MultiGauge
            .builder(MiruMetricsService.METRIC_WEBSOCKET_CONNECTED)
            .description("Media server real-time WebSocket connection status (1=connected, 0=disconnected)")
            .register(registry)

    suspend fun replaceActiveSessions(sessions: List<ActiveSessionRecord>) {
        refreshServerNameCache()
        trackedSessions.clear()
        for (session in sessions) {
            trackedSessions[session.key] = session
        }
        updateActiveSessionGauges()
        publishWebsocketGauges()
    }

    suspend fun onSessionEvent(event: SessionEvent) {
        refreshServerNameCache()
        when (event) {
            is SessionEvent.SessionStarted -> {
                trackedSessions[event.key] = event.session
                updateActiveSessionGauges()
                publishWebsocketGauges()
            }

            is SessionEvent.SessionUpdated -> {
                trackedSessions[event.key] = event.session
                updateActiveSessionGauges()
            }

            is SessionEvent.SessionStopped -> {
                trackedSessions.remove(event.key)
                updateActiveSessionGauges()
                val history = event.historyRecord
                if (history != null && !event.mergedIntoHistory) {
                    val server = resolveServerLabel(history.serverId)
                    val decision =
                        classifyStreamDecision(
                            streamDecision = history.streamTech.streamDecision,
                            videoDecision = history.streamTech.videoDecision,
                            audioDecision = history.streamTech.audioDecision,
                            hwTranscode = history.streamTech.hwTranscode,
                            mediaType = history.media.mediaType,
                        ).metricDecision
                    val mediaType = MiruMetricsService.normalizeMediaType(history.media.mediaType)
                    Counter
                        .builder(MiruMetricsService.METRIC_PLAYS_COMPLETED_TOTAL)
                        .description("Total completed playback sessions persisted to history")
                        .tags(
                            MiruMetricsService.TAG_SERVER,
                            server,
                            MiruMetricsService.TAG_DECISION,
                            decision,
                            MiruMetricsService.TAG_MEDIA_TYPE,
                            mediaType,
                        ).register(registry)
                        .increment()
                }
            }
        }
    }

    suspend fun updateSingleWebsocketState(connected: Boolean) {
        lastWebsocketConnected = connected
        publishWebsocketGauges()
    }

    suspend fun replaceWebsocketStates(snapshot: List<ServerWebsocketStateEvent>) {
        refreshServerNameCache()
        trackedWebsocketStates.clear()
        for (entry in snapshot) {
            if (!entry.removed) {
                trackedWebsocketStates[entry.runtimeKey] = entry
            }
        }
        publishMultiServerWebsocketGauge()
    }

    suspend fun onWebsocketStateEvent(event: ServerWebsocketStateEvent) {
        if (event.removed) {
            trackedWebsocketStates.remove(event.runtimeKey)
        } else {
            trackedWebsocketStates[event.runtimeKey] = event
        }
        refreshServerNameCache()
        publishMultiServerWebsocketGauge()
    }

    suspend fun recordServerWebsocketReconnect(event: ServerWebsocketReconnectEvent) {
        refreshServerNameCache()
        val server = resolveWebsocketEventLabel(event.serverId, event.serverName, event.runtimeKey)
        Counter
            .builder(MiruMetricsService.METRIC_WEBSOCKET_RECONNECTS_TOTAL)
            .description("Total media server real-time WebSocket reconnections")
            .tag(MiruMetricsService.TAG_SERVER, server)
            .register(registry)
            .increment()
    }

    suspend fun recordSingleWebsocketReconnect() {
        val server = resolveActiveWebsocketServerLabel()
        Counter
            .builder(MiruMetricsService.METRIC_WEBSOCKET_RECONNECTS_TOTAL)
            .description("Total media server real-time WebSocket reconnections")
            .tag(MiruMetricsService.TAG_SERVER, server)
            .register(registry)
            .increment()
    }

    fun removeWebsocketServer(serverId: String) {
        val trimmed = serverId.trim()
        trackedWebsocketStates.entries.removeAll { (key, state) ->
            key == trimmed || state.serverId == trimmed
        }
    }

    fun removeServerFromCache(serverId: String) {
        serverNameCache.remove(serverId.trim())
    }

    fun clearServerNameCache() {
        serverNameCache.clear()
    }

    suspend fun refreshServerNameCache() {
        val provider = allServerNamesProvider ?: return
        val disambiguated = MiruMetricsService.disambiguateServerLabels(provider())
        serverNameCache.clear()
        serverNameCache.putAll(disambiguated)
    }

    suspend fun resolveServerLabel(serverId: String): String {
        val normalizedId = serverId.trim().ifEmpty { DEFAULT_SERVER_LABEL }
        serverNameCache[normalizedId]?.let { return it }
        if (allServerNamesProvider != null) {
            refreshServerNameCache()
            serverNameCache[normalizedId]?.let { return it }
        }
        val resolved =
            serverNameByIdProvider(normalizedId)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: return normalizedId
        serverNameCache[normalizedId] = resolved
        return resolved
    }

    suspend fun publishWebsocketGauges() {
        if (useMultiServerWebsocket) {
            publishMultiServerWebsocketGauge()
        } else {
            updateSingleWebsocketGauge(lastWebsocketConnected)
        }
    }

    private suspend fun updateActiveSessionGauges() {
        if (trackedSessions.isEmpty()) {
            synchronized(gaugePublishLock) {
                activeStreamsGauge.register(emptyList(), true)
                activeBandwidthGauge.register(emptyList(), true)
            }
            return
        }

        val streamCounts = linkedMapOf<ActiveStreamSeriesKey, Int>()
        val bandwidthSums = linkedMapOf<BandwidthSeriesKey, Long>()

        for (session in trackedSessions.values) {
            val server = resolveServerLabel(session.serverId)
            val effective =
                classifyStreamDecision(
                    streamDecision = session.streamTech.streamDecision,
                    videoDecision = session.streamTech.videoDecision,
                    audioDecision = session.streamTech.audioDecision,
                    hwTranscode = session.streamTech.hwTranscode,
                    mediaType = session.media.mediaType,
                )
            val decision = effective.metricDecision
            val location = MiruMetricsService.normalizeLocation(session.player.location)
            val mediaType = MiruMetricsService.normalizeMediaType(session.media.mediaType)
            val hwTranscode = (effective == EffectiveStreamDecision.HW_TRANSCODE).toString()

            val streamKey =
                ActiveStreamSeriesKey(
                    server = server,
                    decision = decision,
                    location = location,
                    mediaType = mediaType,
                    hwTranscode = hwTranscode,
                )
            streamCounts[streamKey] = (streamCounts[streamKey] ?: 0) + 1

            val bwKey = BandwidthSeriesKey(server = server, location = location)
            val kbps = (session.streamTech.bandwidthKbps ?: 0).coerceAtLeast(0).toLong()
            bandwidthSums[bwKey] = (bandwidthSums[bwKey] ?: 0L) + kbps
        }

        val streamRows =
            streamCounts.map { (key, count) ->
                MultiGauge.Row.of(
                    Tags.of(
                        MiruMetricsService.TAG_SERVER,
                        key.server,
                        MiruMetricsService.TAG_DECISION,
                        key.decision,
                        MiruMetricsService.TAG_LOCATION,
                        key.location,
                        MiruMetricsService.TAG_MEDIA_TYPE,
                        key.mediaType,
                        MiruMetricsService.TAG_HW_TRANSCODE,
                        key.hwTranscode,
                    ),
                    count,
                )
            }
        val bandwidthRows =
            bandwidthSums.map { (key, totalKbps) ->
                MultiGauge.Row.of(
                    Tags.of(
                        MiruMetricsService.TAG_SERVER,
                        key.server,
                        MiruMetricsService.TAG_LOCATION,
                        key.location,
                    ),
                    totalKbps,
                )
            }

        synchronized(gaugePublishLock) {
            activeStreamsGauge.register(streamRows, true)
            activeBandwidthGauge.register(bandwidthRows, true)
        }
    }

    private suspend fun publishMultiServerWebsocketGauge() {
        if (trackedWebsocketStates.isEmpty()) {
            synchronized(gaugePublishLock) {
                websocketConnectedGauge.register(emptyList(), true)
            }
            return
        }
        val states = trackedWebsocketStates.values.toList()
        val rawLabelsByKey = linkedMapOf<String, String>()
        val keyByRuntimeKey = linkedMapOf<String, String>()
        for (state in states) {
            val disambigKey =
                state.serverId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: state.runtimeKey.removePrefix("env:").trim().ifEmpty { state.runtimeKey }
            val uniqueKey = if (disambigKey in rawLabelsByKey) state.runtimeKey else disambigKey
            keyByRuntimeKey[state.runtimeKey] = uniqueKey
            rawLabelsByKey[uniqueKey] = resolveWebsocketEventLabel(state.serverId, state.serverName, state.runtimeKey)
        }
        val finalLabels = MiruMetricsService.disambiguateServerLabels(rawLabelsByKey)
        val rows =
            states.map { state ->
                val uniqueKey = keyByRuntimeKey[state.runtimeKey] ?: state.runtimeKey
                val label = finalLabels[uniqueKey] ?: DEFAULT_SERVER_LABEL
                val value = if (state.connected) 1.0 else 0.0
                MultiGauge.Row.of(Tags.of(MiruMetricsService.TAG_SERVER, label), value)
            }
        synchronized(gaugePublishLock) {
            websocketConnectedGauge.register(rows, true)
        }
    }

    private suspend fun resolveWebsocketEventLabel(
        serverId: String?,
        serverName: String?,
        runtimeKey: String,
    ): String {
        val trimmedId = serverId?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmedId != null) {
            return resolveServerLabel(trimmedId)
        }
        return serverName?.trim()?.takeIf { it.isNotEmpty() }
            ?: runtimeKey.trim().takeIf { it.isNotEmpty() }
            ?: DEFAULT_SERVER_LABEL
    }

    private suspend fun updateSingleWebsocketGauge(connected: Boolean) {
        val server = resolveActiveWebsocketServerLabel()
        val value = if (connected) 1.0 else 0.0
        synchronized(gaugePublishLock) {
            websocketConnectedGauge.register(
                listOf(MultiGauge.Row.of(Tags.of(MiruMetricsService.TAG_SERVER, server), value)),
                true,
            )
        }
    }

    private suspend fun resolveActiveWebsocketServerLabel(): String =
        activeWebsocketServerLabelProvider()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: serverNameCache.values.firstOrNull()
            ?: DEFAULT_SERVER_LABEL
}
