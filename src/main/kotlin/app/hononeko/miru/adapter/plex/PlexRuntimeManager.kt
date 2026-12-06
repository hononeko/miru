package app.hononeko.miru.adapter.plex

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.ManagedMediaServerRuntime
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.MediaUserRoster
import app.hononeko.miru.adapter.RealtimeConnectionSignal
import app.hononeko.miru.adapter.ReconcileHealthSignal
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.ServerSummary
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.config.PlexConfig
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

private val runtimeLogger = LoggerFactory.getLogger("app.hononeko.miru.adapter.plex.PlexRuntimeManager")

/**
 * Thread-safe delegating [MediaServerAdapter] with a stable [events] flow so downstream consumers
 * ([SessionStateEngine], [app.hononeko.miru.library.LibraryStatsCollector], SSE routes) stay subscribed across hot-reloads.
 */
class DelegatingMediaServerAdapter(
    initialDelegate: MediaServerAdapter? = null,
    override val serverType: String = PLEX_SERVER_TYPE,
) : MediaServerAdapter {
    private val delegateRef = AtomicReference<MediaServerAdapter?>(initialDelegate)
    private val _events =
        MutableSharedFlow<MediaServerEvent>(
            extraBufferCapacity = EVENT_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    fun setDelegate(adapter: MediaServerAdapter?) {
        delegateRef.set(adapter)
    }

    fun currentDelegate(): MediaServerAdapter? = delegateRef.get()

    suspend fun emitEvent(event: MediaServerEvent) {
        _events.emit(event)
    }

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        withDelegate { it.checkHealth() }

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        withDelegate { it.fetchActiveSessions() }

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> =
        withDelegate { it.fetchUsers() }

    override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> =
        withDelegate { it.fetchUserRoster() }

    override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
        withDelegate { it.fetchUserLibraryAccess() }

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
        withDelegate { it.fetchLibrarySections() }

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        mediaTypeCode: Int?,
    ): Either<MiruError, Int> =
        withDelegate { it.fetchLibraryCount(sectionKey, mediaTypeCode) }

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        mediaTypeCode: Int?,
    ): Either<MiruError, LibraryItemsPage> =
        withDelegate { it.fetchLibraryItems(sectionKey, start, size, mediaTypeCode) }

    override suspend fun fetchRecentLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        mediaTypeCode: Int?,
    ): Either<MiruError, LibraryItemsPage> =
        withDelegate { it.fetchRecentLibraryItems(sectionKey, start, size, mediaTypeCode) }

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        withDelegate { it.fetchMediaDetails(ratingKey) }

    override suspend fun fetchMediaSectionKey(ratingKey: String): Either<MiruError, String?> =
        withDelegate { it.fetchMediaSectionKey(ratingKey) }

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String = delegateRef.get()?.mediaArtworkPath(ratingKey, isBackdrop) ?: super.mediaArtworkPath(ratingKey, isBackdrop)

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> =
        withDelegate { it.fetchArtwork(path, width, height) }

    override suspend fun fetchScaledImage(
        source: String,
        maxDimension: Int,
    ): Either<MiruError, ArtworkData> = withDelegate { it.fetchScaledImage(source, maxDimension) }

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> =
        withDelegate { it.terminateSession(sessionId, reason) }

    override fun events(): Flow<MediaServerEvent> = _events.asSharedFlow()

    private inline fun <T> withDelegate(block: (MediaServerAdapter) -> Either<MiruError, T>): Either<MiruError, T> {
        val current = delegateRef.get() ?: return notConfiguredError().left()
        return block(current)
    }

    private fun notConfiguredError(): MiruError.UpstreamUnavailable =
        MiruError.UpstreamUnavailable(
            provider = serverType,
            message =
                if (serverType == PLEX_SERVER_TYPE) {
                    "Plex server is not configured"
                } else {
                    "Media server ($serverType) is not configured"
                },
        )

    private companion object {
        const val PLEX_SERVER_TYPE = "plex"
        const val EVENT_BUFFER_CAPACITY = 256
    }
}

/**
 * Manages the active Plex adapter, WebSocket listener, and [SessionReconciler] lifecycle,
 * supporting zero-config startup and live hot-reload after Plex PIN OAuth server selection.
 */
class PlexRuntimeManager(
    private val plexConfig: PlexConfig,
    databaseHandle: DatabaseHandle,
    sessionConfig: SessionConfig = SessionConfig(),
    private val mediaServerRepository: MediaServerRepository = ExposedMediaServerRepository(databaseHandle),
    private val httpClientEngineFactory: () -> HttpClientEngine = { Java.create() },
    private val wsClientFactory: (() -> HttpClient)? = null,
    private val plexTvBaseUrl: String? = plexConfig.plexTvBaseUrl,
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
        val listener: PlexNotificationListener?,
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
                    .onFailure { runtimeLogger.debug("Failed to close Plex WebSocket client: {}", it.message) }
                runCatching { restClient.close() }
                    .onFailure { runtimeLogger.debug("Failed to close Plex HTTP client: {}", it.message) }
            }
        }
    }

    override val serverType: String = "plex"
    override val adapter: DelegatingMediaServerAdapter = DelegatingMediaServerAdapter()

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

    private val _websocketConnected = MutableStateFlow(false)
    val websocketConnected: StateFlow<Boolean> = _websocketConnected.asStateFlow()

    private val _websocketReconnected =
        MutableSharedFlow<Unit>(
            extraBufferCapacity = WS_RECONNECT_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val websocketReconnected: SharedFlow<Unit> = _websocketReconnected.asSharedFlow()

    private val lifecycleLock = Any()
    private val reloadMutex = Mutex()
    private val serverIdMutex = Mutex()
    private var managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("plex-runtime-manager"))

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

    override fun currentBaseUrl(): String? = activeBaseUrl

    override fun currentMachineId(): String? = activeMachineId

    override fun cachedServerIdOrNull(): String? = cachedServerId

    fun currentCredentialSource(): PlexCredentialSource = activeCredentialSource

    override fun isConfigured(): Boolean = adapter.currentDelegate() != null

    override fun websocketEnabled(): Boolean = plexConfig.websocketEnabled

    override fun isEnvConfigured(): Boolean = plexConfig.isStaticConfigured

    override fun connectionState(): ConnectionState =
        activePipeline?.listener?.connectionState?.value ?: ConnectionState.Disconnected

    override fun lastReconcileHealth(): ReconcileHealthSignal? = latestReconcileHealth

    suspend fun currentServerName(): String? = currentServerSummary()?.name

    override suspend fun currentServerSummary(): ServerSummary? {
        if (!isConfigured()) return null
        val machineId = activeMachineId
        val baseUrl = activeBaseUrl?.trimEnd('/')
        val servers = mediaServerRepository.findAll().getOrNull().orEmpty()
        val matched =
            machineId?.let { mid -> servers.firstOrNull { it.machineId == mid } }
                ?: baseUrl?.let { url -> servers.firstOrNull { it.baseUrl.trimEnd('/') == url } }
                ?: servers.firstOrNull { it.serverType.equals("plex", ignoreCase = true) }
                ?: servers.firstOrNull()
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
            if (plexConfig.isStaticConfigured) {
                reloadLocked(
                    baseUrl = plexConfig.baseUrl,
                    token = plexConfig.token,
                    machineId = null,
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
            if (plexConfig.isStaticConfigured) {
                false.right()
            } else {
                loadAndActivateStoredLocked(triggerSync = true)
            }
        }

    suspend fun reload(
        baseUrl: String,
        token: String,
        machineId: String? = null,
        source: PlexCredentialSource = PlexCredentialSource.STORED_ENCRYPTED,
    ) {
        reloadMutex.withLock {
            reloadLocked(
                baseUrl = baseUrl,
                token = token,
                machineId = machineId,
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
                runtimeLogger.info("Disconnected Plex runtime {} closedSessions={}", targetServerId ?: "none", closedSessions)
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
            managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("plex-runtime-manager"))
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
        _websocketConnected.value = false
    }

    private suspend fun loadAndActivateStoredLocked(triggerSync: Boolean): Either<MiruError, Boolean> =
        either {
            val servers = mediaServerRepository.findAll().bind()
            val stored = servers.findActiveStoredServer(serverType)
            if (stored == null) {
                runtimeLogger.info("No Plex server configured yet; Miru is running in zero-config mode awaiting Plex OAuth setup")
                return@either false
            }

            val encrypted = stored.encryptedToken ?: return@either false
            val decrypted =
                CredentialCrypto
                    .decrypt(
                        encrypted = encrypted,
                        encryptionKey = plexConfig.encryptionKey,
                        purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                        recordId = stored.machineId,
                    ).fold(
                    ifLeft = { error ->
                        runtimeLogger.warn(
                            "Found stored Plex credentials for '{}' but failed to decrypt ({}); " +
                                "waiting for valid MIRU_ENCRYPTION_KEY or re-auth",
                            stored.name,
                            error.message,
                        )
                        raise(error)
                    },
                    ifRight = { it },
                )

            reloadLocked(
                baseUrl = stored.baseUrl,
                token = decrypted,
                machineId = stored.machineId,
                source = PlexCredentialSource.STORED_ENCRYPTED,
                triggerSync = triggerSync,
            )
            true
        }

    private suspend fun reloadLocked(
        baseUrl: String,
        token: String,
        machineId: String?,
        source: PlexCredentialSource,
        triggerSync: Boolean,
    ) {
        stopActivePipelineLocked()

        val normalizedBaseUrl = baseUrl.trim().trimEnd('/')
        val runtimePlexConfig =
            plexConfig.copy(
                baseUrl = normalizedBaseUrl,
                token = token,
            )
        val pipelineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("plex-realtime"))
        val restClient = createPlexHttpClient(engine = httpClientEngineFactory())
        val wsClient =
            if (runtimePlexConfig.websocketEnabled) {
                wsClientFactory?.invoke() ?: createPlexWebSocketClient()
            } else {
                null
            }

        val listener =
            wsClient?.let {
                PlexNotificationListener(
                    connector = KtorPlexNotificationConnector(httpClient = it, config = runtimePlexConfig),
                    scope = pipelineScope,
                    secretToRedact = token,
                )
            }
        val wsDisconnectSignals =
            MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val wsConnectSignals =
            MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val forwarderJob =
            listener?.let { startEventForwarder(it, pipelineScope, wsDisconnectSignals, wsConnectSignals) }
        if (listener == null) {
            _websocketConnected.value = false
        }
        val concreteAdapter =
            PlexMediaServerAdapter(
                config = runtimePlexConfig,
                httpClient = restClient,
                plexTvBaseUrl = plexTvBaseUrl,
                eventSource = listener?.events ?: emptyFlow(),
            )
        val sink: ActiveSessionsSink = sessionEngine
        val reconciler =
            createReconciler(
                concreteAdapter = concreteAdapter,
                sink = sink,
                pipelineScope = pipelineScope,
                runtimePlexConfig = runtimePlexConfig,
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

        runtimeLogger.info(
            "Activated Plex runtime for {} (source={})",
            normalizedBaseUrl,
            source,
        )

        if (triggerSync) {
            onReloadLibrarySync?.let { syncCallback ->
                synchronized(lifecycleLock) {
                    postReloadSyncJob?.cancel()
                    postReloadSyncJob =
                        ensureManagerScopeLocked().launch(CoroutineName("plex-post-reload-sync")) {
                            try {
                                syncCallback()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                runtimeLogger.warn("Post-reload library sync failed: {}", e.message)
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
        activeListener: PlexNotificationListener,
        pipelineScope: CoroutineScope,
        wsDisconnectSignals: MutableSharedFlow<Unit>,
        wsConnectSignals: MutableSharedFlow<Unit>,
    ): Job =
        pipelineScope.launch(CoroutineName("plex-event-forwarder")) {
            launch(CoroutineName("plex-ws-state-forwarder")) {
                var previousState: ConnectionState? = null
                activeListener.connectionState.collect { state ->
                    val prev = previousState
                    previousState = state
                    _websocketConnected.value = (state == ConnectionState.Connected)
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
            launch(CoroutineName("plex-ws-reconnect-forwarder")) {
                activeListener.reconnected.collect {
                    _websocketReconnected.tryEmit(Unit)
                }
            }
            activeListener.events.collect { event ->
                adapter.emitEvent(event)
            }
        }

    private fun createReconciler(
        concreteAdapter: PlexMediaServerAdapter,
        sink: ActiveSessionsSink,
        pipelineScope: CoroutineScope,
        runtimePlexConfig: PlexConfig,
        listener: PlexNotificationListener?,
        wsDisconnectSignals: MutableSharedFlow<Unit>,
        wsConnectSignals: MutableSharedFlow<Unit>,
    ): SessionReconciler =
        SessionReconciler(
            adapter = concreteAdapter,
            sink = sink,
            scope = pipelineScope,
            interval = runtimePlexConfig.pollIntervalSeconds.seconds,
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
        try {
            current?.stopAndClose()
        } finally {
            _websocketConnected.value = false
        }
    }

    private suspend fun resolveCurrentServerId(): Either<MiruError, String> {
        val normalizedBaseUrl =
            activeBaseUrl?.trimEnd('/')
                ?: return MiruError.UpstreamUnavailable("plex", "Plex server is not configured").left()

        return adapter.checkHealth().fold(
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
                        activeMachineId?.let { mid -> servers.firstOrNull { it.machineId == mid } }
                            ?: servers.firstOrNull { server ->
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
        const val WS_RECONNECT_BUFFER_CAPACITY = 16
    }
}
