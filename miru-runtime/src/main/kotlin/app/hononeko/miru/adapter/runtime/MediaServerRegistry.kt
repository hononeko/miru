package app.hononeko.miru.adapter.runtime

import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.DelegatingMediaServerAdapter
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.RealtimeConnectionSignal
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.adapter.ReconcileHealthSignal
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ServerAuthMethod
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.ServerRuntimeOptions
import app.hononeko.miru.adapter.ServerSummary
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.config.DeclaredMediaServerConfig
import app.hononeko.miru.config.MediaServersConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.library.collector.LibraryStatsCollector
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.adapter.SessionReconcileTrigger
import app.hononeko.miru.library.LibrarySyncTrigger
import app.hononeko.miru.session.event.SessionEvent
import app.hononeko.miru.session.SessionStateEngine
import arrow.core.Either
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private val DEFAULT_DISCONNECTED_STATE: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

/** Per-server real-time WebSocket connectivity snapshot emitted by [MediaServerRegistry]. */
data class ServerWebsocketStateEvent(
    val runtimeKey: String,
    val serverId: String?,
    val serverName: String?,
    val connected: Boolean,
    val removed: Boolean = false,
)

/** Per-server real-time WebSocket reconnection notification emitted by [MediaServerRegistry]. */
data class ServerWebsocketReconnectEvent(
    val runtimeKey: String,
    val serverId: String?,
    val serverName: String?,
)

/** Factory creating a new [ManagedMediaServerRuntime] for a dynamic server instance. */
fun interface ServerRuntimeFactory {
    fun create(
        provider: MediaServerProvider,
        runtimeKey: String,
        options: ServerRuntimeOptions,
        targetServerId: String?,
        onServerIdResolved: suspend (runtimeKey: String, serverId: String, machineId: String?) -> Unit,
    ): ManagedMediaServerRuntime
}

/**
 * Runtime contract shared by managed media server instances so [MediaServerRegistry] can manage
 * lifecycles, event streams, sync workers, and server-scoped routing uniformly.
 */
@Suppress("TooManyFunctions")
interface ManagedMediaServerRuntime : RealtimeLifecycle {
    val runtimeKey: String
        get() = cachedServerIdOrNull() ?: serverType
    val serverType: String
    val provider: MediaServerProvider?
        get() = null
    val capabilities: MediaServerCapabilities
        get() = provider?.capabilities ?: MediaServerCapabilities.FULL
    val displayName: String
        get() = provider?.displayName ?: serverType.replaceFirstChar { it.uppercase() }
    val adapter: DelegatingMediaServerAdapter
    val sessionEngine: SessionStateEngine
    val serverIdProvider: suspend () -> Either<MiruError, String>
    val libraryStatsCollector: LibraryStatsCollector?
        get() = null
    val userSyncService: MediaUserSyncService?
        get() = null
    val reconcileHealth: SharedFlow<ReconcileHealthSignal>
    val realtimeConnection: SharedFlow<RealtimeConnectionSignal>?
        get() = null
    val statusChanges: Flow<Unit>
        get() = emptyFlow()
    val websocketConnected: StateFlow<Boolean>
        get() = DEFAULT_DISCONNECTED_STATE
    val websocketReconnected: Flow<Unit>
        get() = emptyFlow()

    fun isConfigured(): Boolean

    fun currentBaseUrl(): String?

    fun currentMachineId(): String?

    fun cachedServerIdOrNull(): String?

    fun websocketEnabled(): Boolean

    fun pollIntervalSeconds(): Int = ServerRuntimeOptions.DEFAULT_POLL_INTERVAL_SECONDS

    fun isEnvConfigured(): Boolean = false

    fun envKey(): String? = null

    fun configuredEnvBaseUrl(): String? = null

    fun configuredEnvName(): String? = null

    fun configuredEnvSlug(): String? = null

    fun configuredEnvAllowSelfLinking(): Boolean? = null

    fun defaultClientIdentifier(): String? = null

    fun currentCredentialSource(): CredentialSource = CredentialSource.NOT_CONFIGURED

    fun currentAuthMethod(): ServerAuthMethod? = null

    fun currentAuthUsername(): String? = null

    fun connectionState(): ConnectionState

    fun usesManagedRealtimeCredential(): Boolean = false

    fun lastReconcileHealth(): ReconcileHealthSignal?

    fun lastServerIdentity(): ServerIdentity? = null

    suspend fun currentServerName(): String? = currentServerSummary()?.name

    suspend fun currentServerSummary(): ServerSummary?

    fun invalidateCachedSummary() = Unit

    /** Explicit lifecycle hook registering a newly activated server into persistence when needed. */
    suspend fun ensureServerRegistered(): Either<MiruError, String> = serverIdProvider()

    fun attachSyncWorkers(
        libraryStatsCollector: LibraryStatsCollector?,
        userSyncService: MediaUserSyncService?,
    ) = Unit

    fun setOnReloadLibrarySync(callback: (suspend () -> Unit)?)

    suspend fun initialize(): Either<MiruError, Boolean> = reloadFromStoredCredentials()

    suspend fun reloadFromStoredCredentials(): Either<MiruError, Boolean> = Either.Right(false)

    suspend fun disconnect(serverId: String? = null): Either<MiruError, Int> = Either.Right(0)

    /** Drops live sessions belonging to [excludedSectionKeys] without recording them to playback history. */
    suspend fun discardExcludedSessions(
        serverId: String,
        excludedSectionKeys: Set<String>,
    ): Either<MiruError, Int> =
        sessionEngine.discardSessionsForSections(serverId, excludedSectionKeys).map { it.size }

    /** Drops live sessions belonging to ignored [userIds] without recording them to playback history. */
    suspend fun discardIgnoredUserSessions(
        serverId: String,
        userIds: Set<String>,
    ): Either<MiruError, Int> =
        sessionEngine.discardSessionsForUsers(serverId, userIds).map { it.size }

    /** Clears absorbed WebSocket keys so re-enabled users are picked up on the next playback event. */
    fun clearSuppressedIgnoredSessions() = Unit

    /** Nudges the active [app.hononeko.miru.session.SessionReconciler] to run an immediate poll. */
    fun requestSessionReconcile(): Boolean = false

    /**
     * Records a live health probe result into the runtime's latest reachability snapshot without
     * emitting onto [reconcileHealth] (which feeds consecutive-failure webhooks).
     */
    suspend fun recordHealthCheck(outcome: Either<MiruError, ServerIdentity>) = Unit
}

/**
 * Facade coordinating all configured media server runtimes via cohesive internal collaborators:
 * - [RuntimeSupervisor] (lifecycle, boot, hot activation/reload, dynamic realtime flips, shutdown)
 * - [ServerEventHub] (unified session/health/realtime/WebSocket event merging bus)
 * - [ServerTopologyResolver] (cached sorted runtime snapshot, cached summaries, read-only adapter lookup)
 * - [CrossServerSyncCoordinator] (cross-server library, access, metadata, and user sync dispatch)
 */
@Suppress("TooManyFunctions")
class MediaServerRegistry(
    mediaServerRepository: MediaServerRepository,
    providers: Map<String, MediaServerProvider> = emptyMap(),
    private val mediaServersConfig: MediaServersConfig = MediaServersConfig(),
    runtimeFactory: ServerRuntimeFactory? = null,
    private val staticRuntimes: List<ManagedMediaServerRuntime> = emptyList(),
    enabledFeatures: Set<MiruFeature> = emptySet(),
    onSkippedDisabledServer: (suspend (serverId: String) -> Unit)? = null,
) : RealtimeLifecycle,
    ServerAdapterResolver,
    LibrarySyncTrigger,
    SessionReconcileTrigger {
    constructor(
        runtimes: List<ManagedMediaServerRuntime>,
        mediaServerRepository: MediaServerRepository,
        mediaServersConfig: MediaServersConfig = MediaServersConfig(),
    ) : this(
        mediaServerRepository = mediaServerRepository,
        providers = runtimes.mapNotNull { rt -> rt.provider?.let { it.serverType.lowercase(Locale.ROOT) to it } }.toMap(),
        mediaServersConfig = mediaServersConfig,
        runtimeFactory = null,
        staticRuntimes = runtimes,
    )

    val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy(enabledFeatures)

    private val providersByType: Map<String, MediaServerProvider> =
        providers.entries
            .filter { (_, v) -> featurePolicy.isProviderEnabled(v) }
            .associate { (k, v) -> k.lowercase(Locale.ROOT) to v }

    private val disabledFeatureByProviderType: Map<String, MiruFeature> =
        providers.entries
            .mapNotNull { (k, v) ->
                val required = v.requiredFeature ?: return@mapNotNull null
                if (required in enabledFeatures) null else k.lowercase(Locale.ROOT) to required
            }.toMap()

    private val activeRuntimes =
        ConcurrentHashMap<String, ManagedMediaServerRuntime>().apply {
            for (runtime in staticRuntimes) {
                put(runtime.runtimeKey, runtime)
            }
        }

    private val eventHub = ServerEventHub()

    private val topology =
        ServerTopologyResolver(
            mediaServerRepository = mediaServerRepository,
            activeRuntimes = activeRuntimes,
            staticRuntimes = staticRuntimes,
            isDynamic = runtimeFactory != null,
            providersByType = providersByType,
            disabledFeatureByProviderType = disabledFeatureByProviderType,
            mediaServersConfig = mediaServersConfig,
            enabledFeatures = enabledFeatures,
            featurePolicy = featurePolicy,
        )

    private val supervisor =
        RuntimeSupervisor(
            mediaServerRepository = mediaServerRepository,
            providersByType = providersByType,
            mediaServersConfig = mediaServersConfig,
            runtimeFactory = runtimeFactory,
            activeRuntimes = activeRuntimes,
            eventHub = eventHub,
            topology = topology,
            onSkippedDisabledServer = onSkippedDisabledServer,
        )

    private val syncCoordinator =
        CrossServerSyncCoordinator(
            mediaServerRepository = mediaServerRepository,
            topology = topology,
            scopeProvider = supervisor::currentScope,
        )

    val runtimes: List<ManagedMediaServerRuntime>
        get() = topology.runtimes()

    val maxServers: Int
        get() = mediaServersConfig.maxServers

    val declaredServers: List<DeclaredMediaServerConfig>
        get() = mediaServersConfig.servers

    val sessionEvents: SharedFlow<SessionEvent>
        get() = eventHub.sessionEvents

    val reconcileHealth: SharedFlow<ReconcileHealthSignal>
        get() = eventHub.reconcileHealth

    val realtimeConnection: SharedFlow<RealtimeConnectionSignal>
        get() = eventHub.realtimeConnection

    val serverStatusChanges: SharedFlow<Unit>
        get() = eventHub.serverStatusChanges

    val websocketStateChanges: SharedFlow<ServerWebsocketStateEvent>
        get() = eventHub.websocketStateChanges

    val websocketReconnected: SharedFlow<ServerWebsocketReconnectEvent>
        get() = eventHub.websocketReconnected

    fun topologyVersion(): Long = supervisor.topologyVersion()

    fun setSyncWorkerAttacher(attacher: (ManagedMediaServerRuntime) -> Unit) =
        supervisor.setSyncWorkerAttacher(attacher)

    fun librarySyncEvents(): Flow<LibrarySyncSummary> =
        eventHub.librarySyncEvents(
            isDynamic = supervisor.isDynamic,
            started = supervisor.isStarted(),
            staticRuntimes = staticRuntimes,
        )

    suspend fun currentWebsocketStates(): List<ServerWebsocketStateEvent> =
        topology.currentWebsocketStates()

    suspend fun runDeepLibraryScanAll(): Either<MiruError, String> =
        syncCoordinator.runDeepLibraryScanAll()

    suspend fun runLibraryAccessSyncAll(): Either<MiruError, String> =
        syncCoordinator.runLibraryAccessSyncAll()

    suspend fun runUserSyncAll(): Either<MiruError, String> =
        syncCoordinator.runUserSyncAll()

    suspend fun runLibraryMetadataEnrichAll(): Either<MiruError, String> =
        syncCoordinator.runLibraryMetadataEnrichAll()

    suspend fun syncUsersOf(serverId: String) =
        syncCoordinator.syncUsersOf(serverId)

    override suspend fun triggerSync(
        deep: Boolean,
        sectionKey: String?,
    ): Either<MiruError, LibrarySyncSummary> =
        syncCoordinator.triggerSync(deep = deep, sectionKey = sectionKey, serverId = null)

    override suspend fun triggerSync(
        deep: Boolean,
        sectionKey: String?,
        serverId: String?,
    ): Either<MiruError, LibrarySyncSummary> =
        syncCoordinator.triggerSync(deep = deep, sectionKey = sectionKey, serverId = serverId)

    override suspend fun triggerSessionReconcile(serverId: String?): Either<MiruError, Unit> =
        syncCoordinator.triggerSessionReconcile(serverId)

    fun invalidateSummaries() {
        topology.invalidateSummaries()
    }

    fun notifyServerStatusChanged() {
        topology.invalidateSummaries()
        eventHub.notifyServerStatusChanged()
    }

    suspend fun discardExcludedSessions(
        serverId: String,
        excludedSectionKeys: Set<String>,
    ): Either<MiruError, Int> =
        syncCoordinator.discardExcludedSessions(serverId, excludedSectionKeys)

    suspend fun discardIgnoredUserSessions(
        serverId: String,
        userIds: Set<String>,
    ): Either<MiruError, Int> =
        syncCoordinator.discardIgnoredUserSessions(serverId, userIds)

    fun clearSuppressedIgnoredSessions(serverId: String) =
        syncCoordinator.clearSuppressedIgnoredSessions(serverId)

    fun triggerSectionsCatchUpSyncAsync(
        serverId: String,
        sectionKeys: Set<String>,
    ) = syncCoordinator.triggerSectionsCatchUpSyncAsync(serverId, sectionKeys)

    override fun start() = supervisor.start()

    suspend fun bootConfiguredServers(awaitInitialize: Boolean = true) =
        supervisor.bootConfiguredServers(awaitInitialize)

    suspend fun activateStoredServer(record: MediaServerRecord): Either<MiruError, Boolean> =
        supervisor.activateStoredServer(record)

    suspend fun disconnectServer(serverId: String): Either<MiruError, Int> =
        supervisor.disconnectServer(serverId)

    override suspend fun stop() = supervisor.stop()

    fun currentSessions(): List<ActiveSessionRecord> =
        runtimes.flatMap { it.sessionEngine.currentSessions() }

    fun currentLiveTechnical(): Map<ActiveSessionKey, StreamTechnicalInfo> =
        buildMap {
            for (runtime in runtimes) {
                putAll(runtime.sessionEngine.currentLiveTechnical())
            }
        }

    fun activeAdapters(): List<MediaServerAdapter> = topology.activeAdapters()

    override suspend fun activeServerAdapters(): List<Pair<String?, MediaServerAdapter>> =
        topology.activeServerAdapters()

    override fun configuredBaseUrls(): List<String> = topology.configuredBaseUrls()

    override suspend fun adapterForServer(serverId: String?): MediaServerAdapter? =
        topology.adapterForServer(serverId)

    suspend fun serverMap(): Map<String, MediaServerRecord> = topology.serverMap()

    suspend fun serverSummaryById(serverId: String?): ServerSummary? =
        topology.serverSummaryById(serverId)

    suspend fun currentDefaultServerName(): String? = topology.currentDefaultServerName()

    fun supportedServerTypes(): List<String> = topology.supportedServerTypes()

    fun registeredProviders(): List<MediaServerProvider> = topology.registeredProviders()

    fun disabledFeatureForType(serverType: String): MiruFeature? =
        topology.disabledFeatureForType(serverType)

    fun runtimeForServerType(serverType: String): ManagedMediaServerRuntime? =
        topology.runtimeForServerType(serverType)

    fun runtimeForServerId(serverId: String): ManagedMediaServerRuntime? =
        topology.runtimeForServerId(serverId)

    fun runtimeForRecord(record: MediaServerRecord): ManagedMediaServerRuntime? =
        topology.runtimeForRecord(record)

    override suspend fun capabilitiesForServer(serverId: String?): MediaServerCapabilities =
        topology.capabilitiesForServer(serverId)

    override fun providerForType(serverType: String): MediaServerProvider? =
        topology.providerForType(serverType)

    fun envKeyForRecord(record: MediaServerRecord): String? = topology.envKeyForRecord(record)

    fun envKeyForMachineId(
        machineId: String,
        serverType: String,
        baseUrl: String,
    ): String? = topology.envKeyForMachineId(machineId, serverType, baseUrl)

    fun isEnvManaged(record: MediaServerRecord): Boolean = topology.isEnvManaged(record)

    fun isRuntimeActiveForRecord(record: MediaServerRecord): Boolean =
        topology.isRuntimeActiveForRecord(record)

    fun activeServerCount(
        dbServers: List<MediaServerRecord>,
        excludingMachineId: String? = null,
    ): Int = topology.activeServerCount(dbServers, excludingMachineId)

    fun matchRecordForRuntime(
        runtime: ManagedMediaServerRuntime,
        dbServers: List<MediaServerRecord>,
    ): MediaServerRecord? = topology.matchRecordForRuntime(runtime, dbServers)

    companion object {
        private const val ENV_RUNTIME_KEY_PREFIX = "env:"

        fun envRuntimeKey(envKey: String): String = "$ENV_RUNTIME_KEY_PREFIX$envKey"
    }
}
