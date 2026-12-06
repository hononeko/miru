package app.hononeko.miru.adapter.jellyfin

import app.hononeko.miru.adapter.ManagedMediaServerRuntime
import app.hononeko.miru.adapter.RealtimeConnectionSignal
import app.hononeko.miru.adapter.ReconcileHealthSignal
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.ServerSummary
import app.hononeko.miru.adapter.plex.ConnectionState
import app.hononeko.miru.adapter.plex.DelegatingMediaServerAdapter
import app.hononeko.miru.adapter.plex.toRealtimeConnectionSignal
import app.hononeko.miru.adapter.plex.RealtimeLifecycle
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.config.JellyfinConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.PlexCredentialSource
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.findActiveStoredServer
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.session.ActiveSessionsSink
import app.hononeko.miru.session.SessionReconciler
import app.hononeko.miru.session.SessionStateEngine
import arrow.core.Either
import arrow.core.flatMap
import arrow.core.left
import arrow.core.raise.either
import arrow.core.right
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.java.Java
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

private val jellyfinRuntimeLogger = LoggerFactory.getLogger("app.hononeko.miru.adapter.jellyfin.JellyfinRuntimeManager")

/**
 * Manages the active Jellyfin adapter, WebSocket listener, and [SessionReconciler] lifecycle,
 * supporting zero-config startup, stored encrypted credentials, and live hot-reload after Quick Connect.
 */
class JellyfinRuntimeManager(
    private val jellyfinConfig: JellyfinConfig,
    databaseHandle: DatabaseHandle,
    sessionConfig: SessionConfig = SessionConfig(),
    private val mediaServerRepository: MediaServerRepository = ExposedMediaServerRepository(databaseHandle),
    private val httpClientEngineFactory: () -> HttpClientEngine = { Java.create() },
    private val wsClientFactory: (() -> HttpClient)? = null,
    private val encryptionKey: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    // Injected so the caller can wrap them, for example to invalidate cached stats when a play is recorded
    userRepository: UserRepository = ExposedUserRepository(databaseHandle),
    playbackHistoryRepository: PlaybackHistoryRepository = ExposedPlaybackHistoryRepository(databaseHandle),
    transactionRunner: DatabaseTransactionRunner = ExposedTransactionRunner(databaseHandle),
) : RealtimeLifecycle,
    ManagedMediaServerRuntime {
    private data class ActivePipeline(
        val scope: CoroutineScope,
        val restClient: HttpClient,
        val wsClient: HttpClient?,
        val listener: JellyfinNotificationListener?,
        val reconciler: SessionReconciler,
        val eventForwarderJob: Job?,
    ) {
        suspend fun stopAndClose() {
            try {
                coroutineScope {
                    launch { reconciler.stop() }
                    listener?.let { active -> launch { active.stop() } }
                }
                eventForwarderJob?.cancelAndJoin()
            } finally {
                scope.cancel()
                runCatching { wsClient?.close() }
                    .onFailure { jellyfinRuntimeLogger.debug("Failed to close Jellyfin WebSocket client: {}", it.message) }
                runCatching { restClient.close() }
                    .onFailure { jellyfinRuntimeLogger.debug("Failed to close Jellyfin HTTP client: {}", it.message) }
            }
        }
    }

    override val serverType: String = JellyfinMediaServerAdapter.PROVIDER_NAME
    override val adapter: DelegatingMediaServerAdapter =
        DelegatingMediaServerAdapter(serverType = JellyfinMediaServerAdapter.PROVIDER_NAME)

    private val _reconcileHealth =
        MutableSharedFlow<ReconcileHealthSignal>(
            extraBufferCapacity = RECONCILE_HEALTH_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    override val reconcileHealth: SharedFlow<ReconcileHealthSignal> = _reconcileHealth.asSharedFlow()

    private val _realtimeConnection =
        MutableSharedFlow<RealtimeConnectionSignal>(
            extraBufferCapacity = RECONCILE_HEALTH_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    override val realtimeConnection: SharedFlow<RealtimeConnectionSignal> = _realtimeConnection.asSharedFlow()

    private val _statusChanges =
        MutableSharedFlow<Unit>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    override val statusChanges: SharedFlow<Unit> = _statusChanges.asSharedFlow()

    private val lifecycleLock = Any()
    private val reloadMutex = Mutex()
    private val serverIdMutex = Mutex()
    private var managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("jellyfin-runtime-manager"))

    @Volatile
    private var activeBaseUrl: String? = null

    @Volatile
    private var activeMachineId: String? = null

    @Volatile
    private var cachedServerId: String? = null

    @Volatile
    private var latestReconcileHealth: ReconcileHealthSignal? = null

    @Volatile
    private var activeCredentialSource: PlexCredentialSource = PlexCredentialSource.NOT_CONFIGURED

    @Volatile
    private var onReloadLibrarySync: (suspend () -> Unit)? = null

    @Volatile
    private var activePipeline: ActivePipeline? = null
    private var startupJob: Job? = null
    private var postReloadSyncJob: Job? = null

    override val serverIdProvider: suspend () -> Either<MiruError, String> = {
        cachedServerId?.right()
            ?: serverIdMutex.withLock {
                cachedServerId?.right()
                    ?: resolveCurrentServerId().onRight { resolved -> cachedServerId = resolved }
            }
    }

    override val sessionEngine: SessionStateEngine =
        SessionStateEngine(
            serverIdProvider = serverIdProvider,
            userRepository = userRepository,
            activeSessionRepository = ExposedActiveSessionRepository(databaseHandle),
            playbackHistoryRepository = playbackHistoryRepository,
            config = sessionConfig,
            clock = clock,
            idGenerator = idGenerator,
            transactionRunner = transactionRunner,
        )

    override fun setOnReloadLibrarySync(callback: (suspend () -> Unit)?) {
        onReloadLibrarySync = callback
    }

    override fun isConfigured(): Boolean = adapter.currentDelegate() != null

    override fun currentBaseUrl(): String? = activeBaseUrl

    override fun currentMachineId(): String? = activeMachineId

    override fun cachedServerIdOrNull(): String? = cachedServerId

    fun currentCredentialSource(): PlexCredentialSource = activeCredentialSource

    override fun websocketEnabled(): Boolean = jellyfinConfig.websocketEnabled

    override fun isEnvConfigured(): Boolean = jellyfinConfig.isConfigured

    override fun connectionState(): ConnectionState =
        activePipeline?.listener?.connectionState?.value ?: ConnectionState.Disconnected

    override fun lastReconcileHealth(): ReconcileHealthSignal? = latestReconcileHealth

    override suspend fun currentServerSummary(): ServerSummary? {
        if (!isConfigured()) return null
        val machineId = activeMachineId
        val baseUrl = activeBaseUrl?.trimEnd('/')
        val servers = mediaServerRepository.findAll().getOrNull().orEmpty()
        val matched =
            machineId?.let { mid -> servers.firstOrNull { it.machineId == mid } }
                ?: baseUrl?.let { url -> servers.firstOrNull { it.baseUrl.trimEnd('/') == url } }
                ?: servers.firstOrNull { it.serverType.equals(serverType, ignoreCase = true) }
        val id = cachedServerId ?: matched?.id ?: return null
        val name = matched?.name?.trim()?.takeIf { it.isNotEmpty() }
        val externalUrl = matched?.externalUrl?.trim()?.takeIf { it.isNotEmpty() }
        return ServerSummary(id = id, name = name, externalUrl = externalUrl)
    }

    override fun start() {
        synchronized(lifecycleLock) {
            if (startupJob?.isActive == true) return
            val scope = ensureManagerScopeLocked()
            startupJob =
                scope.launch {
                    initialize()
                }
        }
    }

    suspend fun initialize(): Either<MiruError, Boolean> =
        reloadMutex.withLock {
            if (jellyfinConfig.isConfigured) {
                activateLocked(
                    baseUrl = jellyfinConfig.baseUrl,
                    apiKey = jellyfinConfig.apiKey,
                    machineId = null,
                    clientIdentifier = jellyfinConfig.clientIdentifier,
                    source = PlexCredentialSource.ENV_OVERRIDE,
                    triggerSync = true,
                )
                true.right()
            } else {
                loadAndActivateStoredLocked(triggerSync = true)
            }
        }

    suspend fun reloadFromStoredCredentials(): Either<MiruError, Boolean> =
        reloadMutex.withLock {
            if (jellyfinConfig.isConfigured) {
                false.right()
            } else {
                loadAndActivateStoredLocked(triggerSync = true)
            }
        }

    suspend fun reload(
        baseUrl: String,
        apiKey: String,
        machineId: String? = null,
        clientIdentifier: String? = jellyfinConfig.clientIdentifier,
        source: PlexCredentialSource = PlexCredentialSource.STORED_ENCRYPTED,
    ) {
        reloadMutex.withLock {
            activateLocked(
                baseUrl = baseUrl,
                apiKey = apiKey,
                machineId = machineId,
                clientIdentifier = clientIdentifier,
                source = source,
                triggerSync = true,
            )
        }
    }

    override suspend fun disconnect(serverId: String?): Either<MiruError, Int> {
        val (pendingStartup, pendingSync) =
            synchronized(lifecycleLock) {
                startupJob.also { startupJob = null } to postReloadSyncJob.also { postReloadSyncJob = null }
            }
        pendingStartup?.cancelAndJoin()
        pendingSync?.cancelAndJoin()

        return reloadMutex.withLock {
            either {
                stopActivePipelineLocked()
                val targetServerId = serverId ?: cachedServerId
                val closedSessions =
                    if (!targetServerId.isNullOrBlank()) {
                        sessionEngine.closeAllSessionsForServer(targetServerId).bind().size
                    } else {
                        0
                    }
                clearActiveStateLocked()
                _statusChanges.tryEmit(Unit)
                jellyfinRuntimeLogger.info("Disconnected Jellyfin runtime {} closedSessions={}", targetServerId ?: "none", closedSessions)
                closedSessions
            }
        }
    }

    override suspend fun stop() {
        val (pendingStartup, pendingSync) =
            synchronized(lifecycleLock) {
                startupJob.also { startupJob = null } to postReloadSyncJob.also { postReloadSyncJob = null }
            }
        pendingStartup?.cancelAndJoin()
        pendingSync?.cancelAndJoin()

        reloadMutex.withLock {
            stopActivePipelineLocked()
            clearActiveStateLocked()
            sessionEngine.resetInMemoryState()
        }
        synchronized(lifecycleLock) {
            managerScope.cancel()
        }
    }

    private fun ensureManagerScopeLocked(): CoroutineScope {
        if (!managerScope.isActive) {
            managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("jellyfin-runtime-manager"))
        }
        return managerScope
    }

    private fun clearActiveStateLocked() {
        adapter.setDelegate(null)
        activeBaseUrl = null
        activeMachineId = null
        cachedServerId = null
        latestReconcileHealth = null
        activeCredentialSource = PlexCredentialSource.NOT_CONFIGURED
    }

    private suspend fun loadAndActivateStoredLocked(triggerSync: Boolean): Either<MiruError, Boolean> =
        either {
            val servers = mediaServerRepository.findAll().bind()
            val stored = servers.findActiveStoredServer(serverType)
            if (stored == null) {
                jellyfinRuntimeLogger.debug("Jellyfin is not configured; Jellyfin runtime remains dormant")
                return@either false
            }

            val encrypted = stored.encryptedToken ?: return@either false
            val decrypted =
                CredentialCrypto
                    .decrypt(
                        encrypted = encrypted,
                        encryptionKey = encryptionKey,
                        purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                        recordId = stored.machineId,
                    ).fold(
                    ifLeft = { error ->
                        jellyfinRuntimeLogger.warn(
                            "Found stored Jellyfin credentials for '{}' but failed to decrypt ({}); " +
                                "waiting for valid MIRU_ENCRYPTION_KEY or Quick Connect re-auth",
                            stored.name,
                            error.message,
                        )
                        raise(error)
                    },
                    ifRight = { it },
                )

            activateLocked(
                baseUrl = stored.baseUrl,
                apiKey = decrypted,
                machineId = stored.machineId,
                clientIdentifier = stored.clientIdentifier ?: jellyfinConfig.clientIdentifier,
                source = PlexCredentialSource.STORED_ENCRYPTED,
                triggerSync = triggerSync,
            )
            true
        }

    @Suppress("LongParameterList")
    private suspend fun activateLocked(
        baseUrl: String,
        apiKey: String,
        machineId: String?,
        clientIdentifier: String?,
        source: PlexCredentialSource,
        triggerSync: Boolean,
    ) {
        stopActivePipelineLocked()

        val normalizedBaseUrl = baseUrl.trim().trimEnd('/')
        val runtimeConfig =
            jellyfinConfig.copy(
                baseUrl = normalizedBaseUrl,
                apiKey = apiKey,
                clientIdentifier = clientIdentifier ?: jellyfinConfig.clientIdentifier,
            )
        val pipelineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("jellyfin-realtime"))
        val restClient = createJellyfinHttpClient(engine = httpClientEngineFactory())
        val wsClient =
            if (runtimeConfig.websocketEnabled) {
                wsClientFactory?.invoke() ?: createJellyfinWebSocketClient()
            } else {
                null
            }

        val listener =
            wsClient?.let {
                JellyfinNotificationListener(
                    connector = KtorJellyfinNotificationConnector(httpClient = it, config = runtimeConfig),
                    scope = pipelineScope,
                    secretToRedact = runtimeConfig.apiKey,
                )
            }
        val wsDisconnectSignals =
            MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val wsConnectSignals =
            MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val forwarderJob =
            listener?.let { startEventForwarder(it, pipelineScope, wsDisconnectSignals, wsConnectSignals) }
        val concreteAdapter =
            JellyfinMediaServerAdapter(
                config = runtimeConfig,
                httpClient = restClient,
                eventSource = listener?.events ?: emptyFlow(),
            )
        val sink: ActiveSessionsSink = sessionEngine
        val reconciler =
            createReconciler(
                concreteAdapter = concreteAdapter,
                sink = sink,
                pipelineScope = pipelineScope,
                runtimeConfig = runtimeConfig,
                listener = listener,
                wsDisconnectSignals = wsDisconnectSignals,
                wsConnectSignals = wsConnectSignals,
            )

        activePipeline =
            ActivePipeline(
                scope = pipelineScope,
                restClient = restClient,
                wsClient = wsClient,
                listener = listener,
                reconciler = reconciler,
                eventForwarderJob = forwarderJob,
            )

        activeBaseUrl = normalizedBaseUrl
        activeMachineId = machineId
        activeCredentialSource = source
        cachedServerId = null
        latestReconcileHealth = null
        adapter.setDelegate(concreteAdapter)

        listener?.start()
        reconciler.start()
        _statusChanges.tryEmit(Unit)

        jellyfinRuntimeLogger.info("Activated Jellyfin runtime for {} (source={})", normalizedBaseUrl, source)

        if (triggerSync) {
            onReloadLibrarySync?.let { syncCallback ->
                synchronized(lifecycleLock) {
                    postReloadSyncJob?.cancel()
                    postReloadSyncJob =
                        ensureManagerScopeLocked().launch(CoroutineName("jellyfin-post-reload-sync")) {
                            try {
                                syncCallback()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                jellyfinRuntimeLogger.warn("Post-reload Jellyfin library sync failed: {}", e.message)
                            }
                        }
                }
            }
        }
    }

    override suspend fun recordHealthCheck(outcome: Either<MiruError, ServerIdentity>) {
        if (!isConfigured()) return
        val nowMs = clock()
        val resolvedServerId = cachedServerId ?: currentServerSummary()?.id
        val previousHealth = latestReconcileHealth
        val signal =
            outcome.fold(
                ifLeft = { err ->
                    ReconcileHealthSignal(
                        reachable = false,
                        errorMessage = err.message,
                        timestampMs = nowMs,
                        serverId = resolvedServerId,
                    )
                },
                ifRight = {
                    ReconcileHealthSignal(
                        reachable = true,
                        errorMessage = null,
                        timestampMs = nowMs,
                        serverId = resolvedServerId,
                    )
                },
            )
        latestReconcileHealth = signal
        if (previousHealth?.reachable != signal.reachable) {
            _statusChanges.tryEmit(Unit)
        }
        if (previousHealth?.reachable == false && signal.reachable) {
            activePipeline?.listener?.wakeUp()
        }
    }

    private fun startEventForwarder(
        activeListener: JellyfinNotificationListener,
        pipelineScope: CoroutineScope,
        wsDisconnectSignals: MutableSharedFlow<Unit>,
        wsConnectSignals: MutableSharedFlow<Unit>,
    ): Job =
        pipelineScope.launch(CoroutineName("jellyfin-event-forwarder")) {
            launch(CoroutineName("jellyfin-ws-state-forwarder")) {
                var previousState: ConnectionState? = null
                activeListener.connectionState.collect { state ->
                    val prev = previousState
                    previousState = state
                    state.toRealtimeConnectionSignal(clock(), cachedServerId ?: currentServerSummary()?.id)?.let {
                        _realtimeConnection.tryEmit(it)
                    }
                    if (prev == ConnectionState.Connected && state is ConnectionState.Backoff) {
                        wsDisconnectSignals.tryEmit(Unit)
                    }
                    if (state == ConnectionState.Connected && prev != ConnectionState.Connected &&
                        latestReconcileHealth?.reachable == false
                    ) {
                        wsConnectSignals.tryEmit(Unit)
                    }
                    if (prev != null && state != prev) {
                        _statusChanges.tryEmit(Unit)
                    }
                }
            }
            activeListener.events.collect { event ->
                adapter.emitEvent(event)
            }
        }

    private fun createReconciler(
        concreteAdapter: JellyfinMediaServerAdapter,
        sink: ActiveSessionsSink,
        pipelineScope: CoroutineScope,
        runtimeConfig: JellyfinConfig,
        listener: JellyfinNotificationListener?,
        wsDisconnectSignals: MutableSharedFlow<Unit>,
        wsConnectSignals: MutableSharedFlow<Unit>,
    ): SessionReconciler =
        SessionReconciler(
            adapter = concreteAdapter,
            sink = sink,
            scope = pipelineScope,
            interval = runtimeConfig.pollIntervalSeconds.seconds,
            reconnectSignals = listener?.let { merge(it.reconnected, wsConnectSignals) } ?: emptyFlow(),
            disconnectSignals = if (listener != null) wsDisconnectSignals else emptyFlow(),
            onReconcileOutcome = { outcome ->
                val nowMs = clock()
                val resolvedServerId = cachedServerId ?: currentServerSummary()?.id
                val previousHealth = latestReconcileHealth
                val signal =
                    outcome.fold(
                        ifLeft = { err ->
                            ReconcileHealthSignal(
                                reachable = false,
                                errorMessage = err.message,
                                timestampMs = nowMs,
                                serverId = resolvedServerId,
                            )
                        },
                        ifRight = {
                            ReconcileHealthSignal(
                                reachable = true,
                                errorMessage = null,
                                timestampMs = nowMs,
                                serverId = resolvedServerId,
                            )
                        },
                    )
                latestReconcileHealth = signal
                _reconcileHealth.tryEmit(signal)
                if (previousHealth?.reachable != signal.reachable) {
                    _statusChanges.tryEmit(Unit)
                }
                if (previousHealth?.reachable == false && signal.reachable) {
                    listener?.wakeUp()
                }
            },
        )

    private suspend fun stopActivePipelineLocked() {
        val current = activePipeline
        activePipeline = null
        current?.stopAndClose()
    }

    private suspend fun resolveCurrentServerId(): Either<MiruError, String> {
        val normalizedBaseUrl =
            activeBaseUrl?.trimEnd('/')
                ?: return MiruError.UpstreamUnavailable(serverType, "Jellyfin server is not configured").left()

        return adapter.checkHealth().fold(
            ifRight = { identity ->
                activeMachineId = identity.machineIdentifier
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
                            server.serverType.equals(adapter.serverType, ignoreCase = true) &&
                                server.baseUrl.trimEnd('/') == normalizedBaseUrl
                        }
                    matching?.id?.right() ?: healthError.left()
                }
            },
        )
    }

    private companion object {
        const val RECONCILE_HEALTH_BUFFER_CAPACITY = 64
    }
}
