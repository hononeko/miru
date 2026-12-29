package app.hononeko.miru.adapter.runtime

import app.hononeko.miru.adapter.RealtimeConnectionSignal
import app.hononeko.miru.adapter.ReconcileHealthSignal
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.session.event.SessionEvent
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unified single event and telemetry merging bus owned by [MediaServerRegistry].
 *
 * Collects per-runtime session, health, realtime connection, status change, library sync, and
 * WebSocket connectivity flows into registry-wide shared streams, and dynamically handles live
 * `capabilities.supportsRealtime` flips (`false -> true` or `true -> false`) on any reload path.
 */
internal class ServerEventHub {
    private val runtimeCollectorJobs = ConcurrentHashMap<String, List<Job>>()
    private val realtimeCollectorJobs = ConcurrentHashMap<String, List<Job>>()
    private val liveWebsocketStateEmitted = ConcurrentHashMap<String, AtomicBoolean>()

    private val _sessionEvents =
        MutableSharedFlow<SessionEvent>(
            extraBufferCapacity = MERGED_EVENT_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val sessionEvents: SharedFlow<SessionEvent> = _sessionEvents.asSharedFlow()

    private val _reconcileHealth =
        MutableSharedFlow<ReconcileHealthSignal>(
            extraBufferCapacity = MERGED_HEALTH_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val reconcileHealth: SharedFlow<ReconcileHealthSignal> = _reconcileHealth.asSharedFlow()

    private val _realtimeConnection =
        MutableSharedFlow<RealtimeConnectionSignal>(
            extraBufferCapacity = MERGED_HEALTH_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val realtimeConnection: SharedFlow<RealtimeConnectionSignal> = _realtimeConnection.asSharedFlow()

    private val _serverStatusChanges =
        MutableSharedFlow<Unit>(
            extraBufferCapacity = MERGED_HEALTH_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val serverStatusChanges: SharedFlow<Unit> = _serverStatusChanges.asSharedFlow()

    private val _librarySyncEvents =
        MutableSharedFlow<LibrarySyncSummary>(
            extraBufferCapacity = MERGED_HEALTH_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    private val _websocketStateChanges =
        MutableSharedFlow<ServerWebsocketStateEvent>(
            extraBufferCapacity = MERGED_HEALTH_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val websocketStateChanges: SharedFlow<ServerWebsocketStateEvent> = _websocketStateChanges.asSharedFlow()

    private val _websocketReconnected =
        MutableSharedFlow<ServerWebsocketReconnectEvent>(
            extraBufferCapacity = MERGED_HEALTH_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val websocketReconnected: SharedFlow<ServerWebsocketReconnectEvent> = _websocketReconnected.asSharedFlow()

    fun librarySyncEvents(
        isDynamic: Boolean,
        started: Boolean,
        staticRuntimes: List<ManagedMediaServerRuntime>,
    ): Flow<LibrarySyncSummary> =
        if (!isDynamic && !started) {
            val flows = staticRuntimes.mapNotNull { it.libraryStatsCollector?.syncEvents }
            if (flows.isEmpty()) _librarySyncEvents.asSharedFlow() else flows.merge()
        } else {
            _librarySyncEvents.asSharedFlow()
        }

    fun notifyServerStatusChanged() {
        _serverStatusChanges.tryEmit(Unit)
    }

    fun emitWebsocketState(event: ServerWebsocketStateEvent) {
        _websocketStateChanges.tryEmit(event)
    }

    fun attach(
        runtime: ManagedMediaServerRuntime,
        targetScope: CoroutineScope,
    ) {
        val key = runtime.runtimeKey
        if (!runtimeCollectorJobs.containsKey(key)) {
            val jobs = mutableListOf<Job>()
            jobs +=
                targetScope.launch(CoroutineName("registry-sessions-$key")) {
                    runtime.sessionEngine.sessionEvents.collect { event ->
                        _sessionEvents.emit(event)
                    }
                }
            jobs +=
                targetScope.launch(CoroutineName("registry-health-$key")) {
                    runtime.reconcileHealth.collect { signal ->
                        _reconcileHealth.emit(signal)
                    }
                }
            runtime.realtimeConnection?.let { rtFlow ->
                jobs +=
                    targetScope.launch(CoroutineName("registry-realtime-$key")) {
                        rtFlow.collect { signal ->
                            _realtimeConnection.emit(signal)
                        }
                    }
            }
            jobs +=
                targetScope.launch(CoroutineName("registry-status-$key")) {
                    runtime.statusChanges.collect {
                        syncRealtimeStateOnReload(runtime, fallbackServerId = null)
                        _serverStatusChanges.emit(Unit)
                    }
                }
            runtime.libraryStatsCollector?.let { collector ->
                jobs +=
                    targetScope.launch(CoroutineName("registry-library-sync-$key")) {
                        collector.syncEvents.collect { summary ->
                            _librarySyncEvents.emit(summary)
                        }
                    }
            }
            runtimeCollectorJobs[key] = jobs
        }
        // Always attach the lightweight realtime collectors so live false -> true flips via any
        // reload path (including direct runtime.reload or static reloadFromStoredCredentials) emit
        // websocket state changes immediately without requiring a separate re-attach step.
        attachRealtimeCollectors(runtime, targetScope)
    }

    /**
     * Synchronizes per-runtime WebSocket state/reconnect collectors after a live reload when
     * `capabilities.supportsRealtime` changes (`true -> false` or `false -> true`).
     */
    suspend fun onRealtimeCapabilityChanged(
        runtime: ManagedMediaServerRuntime,
        fallbackServerId: String?,
        hadRealtime: Boolean,
        targetScope: CoroutineScope,
    ) {
        if (!realtimeCollectorJobs.containsKey(runtime.runtimeKey)) {
            attachRealtimeCollectors(runtime, targetScope)
        }
        if (hadRealtime != runtime.capabilities.supportsRealtime) {
            syncRealtimeStateOnReload(runtime, fallbackServerId = fallbackServerId)
        }
    }

    suspend fun detach(
        runtimeKey: String,
        serverId: String?,
    ) {
        val jobs =
            runtimeCollectorJobs.remove(runtimeKey).orEmpty() +
                realtimeCollectorJobs.remove(runtimeKey).orEmpty()
        liveWebsocketStateEmitted.remove(runtimeKey)
        jobs.forEach { it.cancel() }
        jobs.forEach { it.cancelAndJoin() }
        _websocketStateChanges.tryEmit(
            ServerWebsocketStateEvent(
                runtimeKey = runtimeKey,
                serverId = serverId,
                serverName = null,
                connected = false,
                removed = true,
            ),
        )
    }

    suspend fun detachAll() {
        val allJobs = runtimeCollectorJobs.values.flatten() + realtimeCollectorJobs.values.flatten()
        runtimeCollectorJobs.clear()
        realtimeCollectorJobs.clear()
        liveWebsocketStateEmitted.clear()
        allJobs.forEach { it.cancel() }
        allJobs.forEach { it.cancelAndJoin() }
    }

    private suspend fun syncRealtimeStateOnReload(
        runtime: ManagedMediaServerRuntime,
        fallbackServerId: String?,
    ) {
        val key = runtime.runtimeKey
        val liveState = liveWebsocketStateEmitted.computeIfAbsent(key) { AtomicBoolean(false) }
        val hasRealtime = runtime.capabilities.supportsRealtime
        if (!hasRealtime) {
            if (liveState.compareAndSet(true, false)) {
                _websocketStateChanges.tryEmit(
                    ServerWebsocketStateEvent(
                        runtimeKey = key,
                        serverId = runtime.cachedServerIdOrNull() ?: fallbackServerId,
                        serverName = runtime.currentServerName() ?: runtime.configuredEnvName() ?: runtime.displayName,
                        connected = false,
                        removed = true,
                    ),
                )
            }
        } else if (runtime.isConfigured() && liveState.compareAndSet(false, true)) {
            _websocketStateChanges.tryEmit(
                ServerWebsocketStateEvent(
                    runtimeKey = key,
                    serverId = runtime.cachedServerIdOrNull() ?: fallbackServerId,
                    serverName = runtime.currentServerName() ?: runtime.configuredEnvName() ?: runtime.displayName,
                    connected = runtime.websocketConnected.value,
                    removed = false,
                ),
            )
        }
    }

    private fun attachRealtimeCollectors(
        runtime: ManagedMediaServerRuntime,
        targetScope: CoroutineScope,
    ) {
        val key = runtime.runtimeKey
        if (realtimeCollectorJobs.containsKey(key)) return
        val liveState = liveWebsocketStateEmitted.computeIfAbsent(key) { AtomicBoolean(false) }
        val jobs =
            listOf(
                targetScope.launch(CoroutineName("registry-ws-state-$key")) {
                    runtime.websocketConnected.collect { connected ->
                        if (!runtime.capabilities.supportsRealtime) {
                            if (liveState.compareAndSet(true, false)) {
                                _websocketStateChanges.emit(
                                    ServerWebsocketStateEvent(
                                        runtimeKey = key,
                                        serverId = runtime.cachedServerIdOrNull(),
                                        serverName =
                                            runtime.currentServerName()
                                                ?: runtime.configuredEnvName()
                                                ?: runtime.displayName,
                                        connected = false,
                                        removed = true,
                                    ),
                                )
                            }
                            return@collect
                        }
                        if (!runtime.isConfigured() && !connected) return@collect
                        liveState.set(true)
                        _websocketStateChanges.emit(
                            ServerWebsocketStateEvent(
                                runtimeKey = key,
                                serverId = runtime.cachedServerIdOrNull(),
                                serverName =
                                    runtime.currentServerName()
                                        ?: runtime.configuredEnvName()
                                        ?: runtime.displayName,
                                connected = connected,
                            ),
                        )
                    }
                },
                targetScope.launch(CoroutineName("registry-ws-reconnect-$key")) {
                    runtime.websocketReconnected.collect {
                        if (!runtime.capabilities.supportsRealtime) return@collect
                        _websocketReconnected.emit(
                            ServerWebsocketReconnectEvent(
                                runtimeKey = key,
                                serverId = runtime.cachedServerIdOrNull(),
                                serverName =
                                    runtime.currentServerName()
                                        ?: runtime.configuredEnvName()
                                        ?: runtime.displayName,
                            ),
                        )
                    }
                },
            )
        realtimeCollectorJobs[key] = jobs
    }

    private companion object {
        const val MERGED_EVENT_BUFFER_CAPACITY = 256
        const val MERGED_HEALTH_BUFFER_CAPACITY = 64
    }
}
