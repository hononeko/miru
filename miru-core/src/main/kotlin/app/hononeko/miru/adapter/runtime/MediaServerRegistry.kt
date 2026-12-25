package app.hononeko.miru.adapter.runtime

import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.DelegatingMediaServerAdapter
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.RealtimeConnectionSignal
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.adapter.ReconcileHealthSignal
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ServerAuthMethod
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.ServerRuntimeOptions
import app.hononeko.miru.adapter.ServerSummary
import app.hononeko.miru.adapter.StaticServerConfig
import app.hononeko.miru.adapter.StreamTechnicalInfo

import app.hononeko.miru.config.DeclaredMediaServerConfig
import app.hononeko.miru.config.MediaServersConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.library.LibraryStatsCollector
import app.hononeko.miru.library.LibrarySyncMode
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.findActiveStoredServer
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.scheduler.runDeepLibraryScanAcrossServers
import app.hononeko.miru.scheduler.runLibraryAccessSyncAcrossServers
import app.hononeko.miru.scheduler.runLibraryMetadataEnrichAcrossServers
import app.hononeko.miru.scheduler.runUserSyncAcrossServers
import app.hononeko.miru.service.LibrarySyncTrigger
import app.hononeko.miru.service.resolveOptionalServerId
import app.hononeko.miru.service.MediaUserSyncService
import app.hononeko.miru.session.SessionEvent
import app.hononeko.miru.session.SessionStateEngine
import arrow.core.Either
import arrow.core.raise.either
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
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private val registryLogger = LoggerFactory.getLogger("app.hononeko.miru.adapter.MediaServerRegistry")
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

    fun defaultClientIdentifier(): String? = null

    fun currentCredentialSource(): CredentialSource = CredentialSource.NOT_CONFIGURED

    fun currentAuthMethod(): ServerAuthMethod? = null

    fun currentAuthUsername(): String? = null

    fun connectionState(): ConnectionState

    fun lastReconcileHealth(): ReconcileHealthSignal?

    fun lastServerIdentity(): ServerIdentity? = null

    suspend fun currentServerName(): String? = currentServerSummary()?.name

    suspend fun currentServerSummary(): ServerSummary?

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

    /**
     * Records a live health probe result into the runtime's latest reachability snapshot without
     * emitting onto [reconcileHealth] (which feeds consecutive-failure webhooks).
     */
    suspend fun recordHealthCheck(outcome: Either<MiruError, ServerIdentity>) = Unit
}

/**
 * Dynamic multi-instance supervisor coordinating all configured media server runtimes (both
 * declarative `MEDIA_SERVER_<KEY>_*` and stored encrypted DB servers), merging their session,
 * health, library sync, and WebSocket telemetry flows, resolving server-scoped [MediaServerAdapter]
 * instances, and dispatching cross-server sync operations.
 */
@Suppress("TooManyFunctions")
class MediaServerRegistry(
    private val mediaServerRepository: MediaServerRepository,
    providers: Map<String, MediaServerProvider> = emptyMap(),
    private val mediaServersConfig: MediaServersConfig = MediaServersConfig(),
    private val runtimeFactory: ServerRuntimeFactory? = null,
    private val staticRuntimes: List<ManagedMediaServerRuntime> = emptyList(),
    private val enabledFeatures: Set<MiruFeature> = emptySet(),
    private val onSkippedDisabledServer: (suspend (serverId: String) -> Unit)? = null,
) : RealtimeLifecycle,
    ServerAdapterResolver,
    LibrarySyncTrigger {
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
    private val isDynamic: Boolean = runtimeFactory != null

    private var scope = newRegistryScope()
    private val scopeLock = Any()
    private val lifecycleMutex = Mutex()
    private val activeRuntimes = ConcurrentHashMap<String, ManagedMediaServerRuntime>()
    private val runtimeCollectorJobs = ConcurrentHashMap<String, List<Job>>()
    private val topologyVersionCounter = AtomicLong(0L)

    @Volatile
    private var started = false

    @Volatile
    private var bootJob: Job? = null

    @Volatile
    private var syncWorkerAttacher: ((ManagedMediaServerRuntime) -> Unit)? = null

    init {
        for (runtime in staticRuntimes) {
            activeRuntimes[runtime.runtimeKey] = runtime
        }
    }

    val runtimes: List<ManagedMediaServerRuntime>
        get() =
            if (isDynamic) {
                activeRuntimes.entries
                    .sortedWith(
                        compareBy<Map.Entry<String, ManagedMediaServerRuntime>>(
                            {
                                val normalizedType = it.value.serverType.lowercase(Locale.ROOT)
                                it.value.provider?.sortOrder
                                    ?: providersByType[normalizedType]?.sortOrder
                                    ?: MediaServerProvider.DEFAULT_SORT_ORDER
                            },
                            { it.value.serverType.lowercase(Locale.ROOT) },
                            { it.key },
                        ),
                    ).map { it.value }
            } else {
                staticRuntimes
            }

    val maxServers: Int
        get() = mediaServersConfig.maxServers

    val declaredServers: List<DeclaredMediaServerConfig>
        get() = mediaServersConfig.servers

    fun topologyVersion(): Long = topologyVersionCounter.get()

    fun setSyncWorkerAttacher(attacher: (ManagedMediaServerRuntime) -> Unit) {
        syncWorkerAttacher = attacher
        for (runtime in activeRuntimes.values) {
            attacher(runtime)
        }
    }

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

    fun librarySyncEvents(): Flow<LibrarySyncSummary> =
        if (!isDynamic && !started) {
            val flows = staticRuntimes.mapNotNull { it.libraryStatsCollector?.syncEvents }
            if (flows.isEmpty()) _librarySyncEvents.asSharedFlow() else flows.merge()
        } else {
            _librarySyncEvents.asSharedFlow()
        }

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

    suspend fun currentWebsocketStates(): List<ServerWebsocketStateEvent> =
        activeRuntimes.values
            .filter { it.isConfigured() && it.capabilities.supportsRealtime }
            .map { runtime ->
                ServerWebsocketStateEvent(
                    runtimeKey = runtime.runtimeKey,
                    serverId = runtime.cachedServerIdOrNull(),
                    serverName = runtime.currentServerName() ?: runtime.configuredEnvName() ?: runtime.displayName,
                    connected = runtime.websocketConnected.value,
                )
            }

    suspend fun runDeepLibraryScanAll(): Either<MiruError, String> {
        val collectors =
            runtimes
                .filter { it.capabilities.supportsLibraries }
                .mapNotNull { runtime -> runtime.libraryStatsCollector?.let { runtime to it } }
        return if (collectors.isEmpty()) {
            val hasConfigured = runtimes.any { it.isConfigured() }
            Either.Right(if (hasConfigured) NO_LIBRARY_CAPABLE_SERVERS_MESSAGE else NO_CONFIGURED_SERVERS_MESSAGE)
        } else {
            runDeepLibraryScanAcrossServers(collectors)
        }
    }

    suspend fun runLibraryAccessSyncAll(): Either<MiruError, String> {
        val collectors =
            runtimes
                .filter { it.capabilities.supportsLibraries && it.capabilities.supportsLibraryAccess }
                .mapNotNull { runtime -> runtime.libraryStatsCollector?.let { runtime to it } }
        return if (collectors.isEmpty()) {
            val hasConfigured = runtimes.any { it.isConfigured() }
            Either.Right(if (hasConfigured) NO_LIBRARY_ACCESS_SERVERS_MESSAGE else NO_CONFIGURED_SERVERS_MESSAGE)
        } else {
            runLibraryAccessSyncAcrossServers(collectors)
        }
    }

    suspend fun runUserSyncAll(): Either<MiruError, String> {
        val userSyncs =
            runtimes
                .filter { it.capabilities.supportsUserRoster }
                .mapNotNull { runtime -> runtime.userSyncService?.let { runtime to it } }
        return if (userSyncs.isEmpty()) {
            val hasConfigured = runtimes.any { it.isConfigured() }
            Either.Right(if (hasConfigured) NO_USER_ROSTER_SERVERS_MESSAGE else NO_CONFIGURED_SERVERS_MESSAGE)
        } else {
            runUserSyncAcrossServers(userSyncs)
        }
    }

    suspend fun runLibraryMetadataEnrichAll(): Either<MiruError, String> {
        val collectors =
            runtimes
                .filter { it.capabilities.supportsLibraries }
                .mapNotNull { runtime -> runtime.libraryStatsCollector?.let { runtime to it } }
        return if (collectors.isEmpty()) {
            val hasConfigured = runtimes.any { it.isConfigured() }
            Either.Right(if (hasConfigured) NO_LIBRARY_CAPABLE_SERVERS_MESSAGE else NO_CONFIGURED_SERVERS_MESSAGE)
        } else {
            runLibraryMetadataEnrichAcrossServers(collectors)
        }
    }

    /** Re-syncs the users of the media server [serverId] now, logging (not failing on) upstream errors. */
    suspend fun syncUsersOf(serverId: String) {
        val candidates = runtimeForServerId(serverId)?.let { listOf(it) } ?: runtimes
        for (runtime in candidates) {
            if (!runtime.capabilities.supportsUserRoster) continue
            val userSync = runtime.userSyncService ?: continue
            val served =
                userSync.syncIfServes(serverId).fold(
                    ifLeft = { error ->
                        registryLogger.warn("On-demand user sync failed: {}", error.message)
                        false
                    },
                    ifRight = { it },
                )
            if (served) return
        }
    }

    override suspend fun triggerSync(
        deep: Boolean,
        sectionKey: String?,
    ): Either<MiruError, LibrarySyncSummary> =
        triggerSync(deep = deep, sectionKey = sectionKey, serverId = null)

    override suspend fun triggerSync(
        deep: Boolean,
        sectionKey: String?,
        serverId: String?,
    ): Either<MiruError, LibrarySyncSummary> {
        val normalizedServerId =
            mediaServerRepository
                .resolveOptionalServerId(serverId)
                .fold(ifLeft = { return Either.Left(it) }, ifRight = { it })
        if (normalizedServerId != null) {
            val matchedRuntime =
                runtimes.firstOrNull { runtime ->
                    runtime.isConfigured() &&
                        (
                            runtime.cachedServerIdOrNull() == normalizedServerId ||
                                runtime.serverIdProvider().getOrNull() == normalizedServerId
                            )
                }
                    ?: return Either.Left(MiruError.NotFound(resource = "Media server", id = normalizedServerId))
            if (!matchedRuntime.capabilities.supportsLibraries) {
                return Either.Left(
                    MiruError.Conflict(
                        "Media server '${matchedRuntime.displayName}' does not support library syncing",
                    ),
                )
            }
            val collector =
                matchedRuntime.libraryStatsCollector
                    ?: return Either.Left(MiruError.UpstreamUnavailable("media_server", NO_CONFIGURED_SERVERS_MESSAGE))
            return collector.triggerSync(deep = deep, sectionKey = sectionKey)
        }

        val collectors =
            runtimes
                .filter { it.capabilities.supportsLibraries }
                .mapNotNull { runtime -> runtime.libraryStatsCollector?.let { runtime to it } }
        if (collectors.isEmpty()) {
            val hasConfigured = runtimes.any { it.isConfigured() }
            return if (hasConfigured) {
                Either.Left(MiruError.Conflict(NO_LIBRARY_CAPABLE_SERVERS_MESSAGE))
            } else {
                Either.Left(MiruError.UpstreamUnavailable("media_server", NO_CONFIGURED_SERVERS_MESSAGE))
            }
        }

        val active = collectors.filter { (runtime, _) -> runtime.isConfigured() }
        if (active.isEmpty()) {
            return collectors.first().second.triggerSync(deep = deep, sectionKey = sectionKey)
        }
        val normalizedSectionKey = sectionKey?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedSectionKey != null && active.size > 1) {
            return Either.Left(
                MiruError.Conflict(
                    message =
                        "Multiple media servers are configured; specify serverId when syncing section '$normalizedSectionKey'",
                ),
            )
        }
        val results = active.map { (runtime, collector) -> runtime to collector.triggerSync(deep = deep, sectionKey = sectionKey) }
        if (results.size == 1) return results.first().second

        val successes = mutableListOf<LibrarySyncSummary>()
        var failedServers = 0
        var firstFailure: Either<MiruError, LibrarySyncSummary>? = null
        for ((runtime, outcome) in results) {
            outcome.fold(
                ifLeft = { err ->
                    failedServers++
                    if (firstFailure == null) firstFailure = outcome
                    registryLogger.warn(
                        "Library sync failed for server runtime '{}': {}",
                        runtime.runtimeKey,
                        err.message,
                    )
                },
                ifRight = { summary -> successes += summary },
            )
        }
        if (successes.isEmpty()) return firstFailure ?: results.first().second
        return Either.Right(
            LibrarySyncSummary(
                mode = if (deep) LibrarySyncMode.DEEP else LibrarySyncMode.FAST,
                syncedSections = successes.sumOf { it.syncedSections },
                failedSections = successes.sumOf { it.failedSections } + failedServers,
                totalItemsSynced = successes.sumOf { it.totalItemsSynced },
                snapshotsCreated = successes.sumOf { it.snapshotsCreated },
                prunedItems = successes.sumOf { it.prunedItems },
                syncedAtMs = successes.maxOf { it.syncedAtMs },
            ),
        )
    }

    fun notifyServerStatusChanged() {
        _serverStatusChanges.tryEmit(Unit)
    }

    /**
     * Immediately drops active sessions belonging to [excludedSectionKeys] on [serverId] without
     * recording them to playback history, returning the number of discarded live streams.
     */
    suspend fun discardExcludedSessions(
        serverId: String,
        excludedSectionKeys: Set<String>,
    ): Either<MiruError, Int> {
        if (excludedSectionKeys.isEmpty()) return Either.Right(0)
        val runtime = runtimeForServerId(serverId) ?: return Either.Right(0)
        return runtime.discardExcludedSessions(serverId, excludedSectionKeys)
    }

    /**
     * Triggers an asynchronous best-effort catch-up sync (fast counts followed by deep sync) for
     * previously excluded sections that an admin just re-enabled on [serverId].
     */
    fun triggerSectionsCatchUpSyncAsync(
        serverId: String,
        sectionKeys: Set<String>,
    ) {
        if (sectionKeys.isEmpty()) return
        val runtime = runtimeForServerId(serverId) ?: return
        val collector = runtime.libraryStatsCollector ?: return
        if (!runtime.isConfigured() || !runtime.capabilities.supportsLibraries) return
        val targetScope = synchronized(scopeLock) { ensureScopeLocked() }
        targetScope.launch(CoroutineName("reenable-library-sync-$serverId")) {
            for (sectionKey in sectionKeys) {
                val fastSummary =
                    collector.triggerSync(deep = false, sectionKey = sectionKey, allowSkipDisabled = true).fold(
                        ifLeft = { err ->
                            registryLogger.warn(
                                "Fast catch-up sync after re-enabling section '{}' on server '{}' failed: {}",
                                sectionKey,
                                serverId,
                                err.message,
                            )
                            null
                        },
                        ifRight = { it },
                    )
                if (fastSummary != null && fastSummary.syncedSections == 0) {
                    continue
                }
                collector.triggerSync(deep = true, sectionKey = sectionKey, allowSkipDisabled = true).onLeft { err ->
                    registryLogger.warn(
                        "Deep catch-up sync after re-enabling section '{}' on server '{}' failed: {}",
                        sectionKey,
                        serverId,
                        err.message,
                    )
                }
            }
        }
    }

    override fun start() {
        val targetScope =
            synchronized(scopeLock) {
                started = true
                ensureScopeLocked()
            }
        if (isDynamic) {
            synchronized(scopeLock) {
                if (bootJob?.isActive != true) {
                    bootJob =
                        targetScope.launch(CoroutineName("registry-boot-servers")) {
                            bootConfiguredServersInternal(requireStarted = true, awaitInitialize = false)
                        }
                }
            }
        } else {
            for (runtime in activeRuntimes.values) {
                attachCollectors(runtime, targetScope)
                runtime.start()
            }
        }
    }

    /**
     * Boots runtimes for every declaratively configured `MEDIA_SERVER_<KEY>_*` entry and every
     * database server row with stored encrypted credentials. Safe to call repeatedly; already-active
     * runtimes are preserved. When [awaitInitialize] is `true`, awaits each runtime's initial
     * connection/credential setup synchronously before returning.
     */
    suspend fun bootConfiguredServers(awaitInitialize: Boolean = true) {
        synchronized(scopeLock) {
            started = true
            ensureScopeLocked()
        }
        bootConfiguredServersInternal(requireStarted = false, awaitInitialize = awaitInitialize)
    }

    private suspend fun bootConfiguredServersInternal(
        requireStarted: Boolean,
        awaitInitialize: Boolean,
    ) {
        if (!isDynamic) return
        val factory = runtimeFactory ?: return
        lifecycleMutex.withLock {
            if (requireStarted && !started) return
            val targetScope = synchronized(scopeLock) { ensureScopeLocked() }
            val claimedUrls = hashSetOf<Pair<String, String>>()
            val claimedServerIds = hashSetOf<String>()

            val allDeclaredSlugs =
                mediaServersConfig.servers
                    .mapNotNull { it.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) }
                    .toSet()
            val orderedDeclaredServers =
                mediaServersConfig.servers.sortedBy { it.slug.isNullOrBlank() }

            for (declared in orderedDeclaredServers) {
                val provider = providersByType[declared.serverType.lowercase(Locale.ROOT)]
                if (provider == null) {
                    registryLogger.warn(
                        "Skipping declared MEDIA_SERVER_{}_*: unsupported serverType '{}'",
                        declared.key,
                        declared.serverType,
                    )
                    continue
                }
                claimedUrls += declared.serverType.lowercase(Locale.ROOT) to declared.baseUrl.trimEnd('/').lowercase(Locale.ROOT)

                val runtimeKey = envRuntimeKey(declared.key)
                val existingEnv = activeRuntimes[runtimeKey]
                if (existingEnv != null) {
                    existingEnv.cachedServerIdOrNull()?.let { claimedServerIds += it }
                    continue
                }

                val ownSlug = declared.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
                val siblingReservedSlugs = if (ownSlug != null) allDeclaredSlugs - ownSlug else allDeclaredSlugs

                val options =
                    ServerRuntimeOptions(
                        pollIntervalSeconds = declared.pollIntervalSeconds ?: mediaServersConfig.pollIntervalSeconds,
                        requestTimeoutSeconds = declared.requestTimeoutSeconds ?: mediaServersConfig.requestTimeoutSeconds,
                        websocketEnabled = declared.websocketEnabled ?: mediaServersConfig.websocketEnabled,
                        defaultClientIdentifier = declared.clientIdentifier,
                        staticConfig =
                            StaticServerConfig(
                                baseUrl = declared.baseUrl,
                                credentials = declared.credentials,
                                clientIdentifier = declared.clientIdentifier,
                                envKey = declared.key,
                                name = declared.name,
                                slug = declared.slug,
                                externalUrl = declared.externalUrl,
                                pollIntervalOverrideSeconds = declared.pollIntervalSeconds,
                                requestTimeoutOverrideSeconds = declared.requestTimeoutSeconds,
                                websocketEnabledOverride = declared.websocketEnabled,
                            ),
                        reservedSlugs = siblingReservedSlugs,
                    )
                val runtime = factory.create(provider, runtimeKey, options, null, ::handleServerIdResolved)
                registerAndStartRuntimeLocked(runtime, targetScope, awaitInitialize = awaitInitialize)
                if (awaitInitialize) {
                    runtime.serverIdProvider().onRight { resolvedId ->
                        claimedServerIds += resolvedId
                    }
                }
            }

            val dbServers =
                mediaServerRepository.findAll().fold(
                    ifLeft = { err ->
                        registryLogger.warn("Failed to load stored media servers on startup: {}", err.message)
                        emptyList()
                    },
                    ifRight = { it },
                )

            for (record in dbServers) {
                bootStoredServerRecordLocked(
                    record = record,
                    factory = factory,
                    targetScope = targetScope,
                    claimedServerIds = claimedServerIds,
                    claimedUrls = claimedUrls,
                    awaitInitialize = awaitInitialize,
                )
            }

            topologyVersionCounter.incrementAndGet()
            _serverStatusChanges.tryEmit(Unit)
        }
    }

    private suspend fun bootStoredServerRecordLocked(
        record: MediaServerRecord,
        factory: ServerRuntimeFactory,
        targetScope: CoroutineScope,
        claimedServerIds: Set<String>,
        claimedUrls: Set<Pair<String, String>>,
        awaitInitialize: Boolean,
    ) {
        if (isClaimedByDeclaredServer(record, claimedServerIds, claimedUrls)) {
            if (!record.encryptedToken.isNullOrBlank()) {
                registryLogger.info(
                    "Stored server '{}' ({}) matches declarative MEDIA_SERVER_* configuration; env configuration takes precedence",
                    record.name,
                    record.id,
                )
            }
            return
        }
        val disabledFeature = disabledFeatureForType(record.serverType)
        if (disabledFeature != null) {
            registryLogger.info(
                "Skipping {} server '{}' ({}): {} disabled ({}=false); database record and history preserved",
                record.serverType,
                record.name,
                record.id,
                disabledFeature.displayName,
                disabledFeature.envVar ?: disabledFeature.name,
            )
            onSkippedDisabledServer?.invoke(record.id)
            return
        }
        if (record.encryptedToken.isNullOrBlank() || activeRuntimes.containsKey(record.id)) return
        val provider = providersByType[record.serverType.lowercase(Locale.ROOT)] ?: return
        val options =
            ServerRuntimeOptions(
                pollIntervalSeconds = record.pollIntervalSeconds ?: mediaServersConfig.pollIntervalSeconds,
                requestTimeoutSeconds = mediaServersConfig.requestTimeoutSeconds,
                websocketEnabled = record.websocketEnabled ?: mediaServersConfig.websocketEnabled,
                defaultClientIdentifier = record.clientIdentifier,
            )
        val runtime = factory.create(provider, record.id, options, record.id, ::handleServerIdResolved)
        registerAndStartRuntimeLocked(runtime, targetScope, awaitInitialize = awaitInitialize)
    }

    /**
     * Dynamically spawns or reloads the runtime for a stored [MediaServerRecord] without affecting
     * sibling servers of the same type.
     */
    suspend fun activateStoredServer(record: MediaServerRecord): Either<MiruError, Boolean> =
        lifecycleMutex.withLock {
            either {
                if (!isDynamic) {
                    val staticRuntime = runtimeForRecord(record) ?: runtimeForServerType(record.serverType)
                    return@either staticRuntime?.reloadFromStoredCredentials()?.bind() ?: false
                }
                val factory = runtimeFactory ?: return@either false
                val existing = activeRuntimes[record.id]
                if (existing != null) {
                    if (existing.serverType.equals(record.serverType, ignoreCase = true)) {
                        val hadRealtime = existing.capabilities.supportsRealtime
                        val reloaded = existing.reloadFromStoredCredentials().bind()
                        if (hadRealtime && !existing.capabilities.supportsRealtime) {
                            _websocketStateChanges.tryEmit(
                                ServerWebsocketStateEvent(
                                    runtimeKey = existing.runtimeKey,
                                    serverId = existing.cachedServerIdOrNull() ?: record.id,
                                    serverName = existing.currentServerName() ?: existing.configuredEnvName() ?: existing.displayName,
                                    connected = false,
                                    removed = true,
                                ),
                            )
                        }
                        topologyVersionCounter.incrementAndGet()
                        _serverStatusChanges.tryEmit(Unit)
                        return@either reloaded
                    }
                    // Provider type changed for the same machineId (e.g. opensubsonic <-> navidrome):
                    // tear down the old runtime so the new provider adapter & pipeline take over live.
                    detachAndStopRuntimeLocked(existing.runtimeKey, serverId = record.id)
                }
                val provider =
                    providersByType[record.serverType.lowercase(Locale.ROOT)]
                        ?: raise(MiruError.InternalError("Media server provider '${record.serverType}' is not registered"))
                val targetScope = synchronized(scopeLock) { ensureScopeLocked() }
                val options =
                    ServerRuntimeOptions(
                        pollIntervalSeconds = record.pollIntervalSeconds ?: mediaServersConfig.pollIntervalSeconds,
                        requestTimeoutSeconds = mediaServersConfig.requestTimeoutSeconds,
                        websocketEnabled = record.websocketEnabled ?: mediaServersConfig.websocketEnabled,
                        defaultClientIdentifier = record.clientIdentifier,
                    )
                val runtime = factory.create(provider, record.id, options, record.id, ::handleServerIdResolved)
                syncWorkerAttacher?.invoke(runtime)
                activeRuntimes[runtime.runtimeKey] = runtime
                attachCollectors(runtime, targetScope)
                val initialized =
                    runtime.initialize().fold(
                        ifLeft = { err ->
                            detachAndStopRuntimeLocked(runtime.runtimeKey)
                            raise(err)
                        },
                        ifRight = { it },
                    )
                if (started) {
                    runtime.libraryStatsCollector?.start()
                    runtime.userSyncService?.start()
                }
                if (runtime.isConfigured() && runtime.capabilities.supportsRealtime) {
                    _websocketStateChanges.tryEmit(
                        ServerWebsocketStateEvent(
                            runtimeKey = runtime.runtimeKey,
                            serverId = runtime.cachedServerIdOrNull() ?: record.id,
                            serverName = runtime.currentServerName() ?: record.name,
                            connected = runtime.websocketConnected.value,
                        ),
                    )
                }
                topologyVersionCounter.incrementAndGet()
                _serverStatusChanges.tryEmit(Unit)
                initialized
            }
        }

    /**
     * Disconnects only the runtime monitoring [serverId] (closing its active sessions into history)
     * and tears down its dynamic collectors and sync workers without affecting sibling servers.
     */
    suspend fun disconnectServer(serverId: String): Either<MiruError, Int> =
        lifecycleMutex.withLock {
            either {
                val runtime = runtimeForServerId(serverId) ?: return@either 0
                val closedSessions = runtime.disconnect(serverId).bind()
                if (isDynamic) {
                    detachAndStopRuntimeLocked(runtime.runtimeKey, serverId = serverId)
                } else {
                    _websocketStateChanges.tryEmit(
                        ServerWebsocketStateEvent(
                            runtimeKey = runtime.runtimeKey,
                            serverId = serverId,
                            serverName = null,
                            connected = false,
                            removed = true,
                        ),
                    )
                }
                topologyVersionCounter.incrementAndGet()
                _serverStatusChanges.tryEmit(Unit)
                closedSessions
            }
        }

    override suspend fun stop() {
        val pendingBoot =
            synchronized(scopeLock) {
                started = false
                bootJob.also { bootJob = null }
            }
        pendingBoot?.cancelAndJoin()

        lifecycleMutex.withLock {
            val allJobs = runtimeCollectorJobs.values.flatten()
            runtimeCollectorJobs.clear()
            allJobs.forEach { it.cancel() }
            allJobs.forEach { it.cancelAndJoin() }

            val toStop = activeRuntimes.values.toList()
            coroutineScope {
                for (runtime in toStop) {
                    launch { runtime.stop() }
                }
            }
            if (isDynamic) {
                activeRuntimes.clear()
                topologyVersionCounter.incrementAndGet()
            }
            synchronized(scopeLock) {
                scope.cancel()
            }
        }
    }

    fun currentSessions(): List<ActiveSessionRecord> =
        runtimes.flatMap { it.sessionEngine.currentSessions() }

    fun currentLiveTechnical(): Map<ActiveSessionKey, StreamTechnicalInfo> =
        buildMap {
            for (runtime in runtimes) {
                putAll(runtime.sessionEngine.currentLiveTechnical())
            }
        }

    fun activeAdapters(): List<MediaServerAdapter> =
        runtimes.filter { it.isConfigured() }.map { it.adapter }

    override suspend fun activeServerAdapters(): List<Pair<String?, MediaServerAdapter>> =
        runtimes
            .filter { it.isConfigured() }
            .map { runtime ->
                val sid = runtime.cachedServerIdOrNull() ?: runtime.serverIdProvider().getOrNull()
                sid to runtime.adapter
            }

    override fun configuredBaseUrls(): List<String> =
        runtimes.mapNotNull { it.currentBaseUrl()?.trim()?.takeIf(String::isNotEmpty) }

    override suspend fun adapterForServer(serverId: String?): MediaServerAdapter? {
        val normalizedId = serverId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        findRuntimeByCachedId(normalizedId)?.let { return it.adapter }

        val record = mediaServerRepository.findById(normalizedId).getOrNull()
        if (record != null) {
            findRuntimeForRecord(record)?.let { return it.adapter }
        }

        // Fall back to resolving serverIds asynchronously if cache was not warmed yet
        for (runtime in runtimes) {
            if (runtime.isConfigured()) {
                val resolvedId = runtime.serverIdProvider().getOrNull()
                if (resolvedId == normalizedId) {
                    return runtime.adapter
                }
            }
        }
        return null
    }

    suspend fun serverMap(): Map<String, MediaServerRecord> =
        mediaServerRepository
            .findAll()
            .getOrNull()
            .orEmpty()
            .associateBy { it.id }

    suspend fun serverSummaryById(serverId: String?): ServerSummary? {
        val normalizedId = serverId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        runtimeForServerId(normalizedId)?.currentServerSummary()?.let { summary ->
            if (summary.id == normalizedId) return summary
        }
        for (runtime in runtimes) {
            val summary = runtime.currentServerSummary()
            if (summary != null && summary.id == normalizedId) {
                return summary
            }
        }
        val dbRecord = mediaServerRepository.findById(normalizedId).getOrNull() ?: return null
        return ServerSummary(
            id = dbRecord.id,
            name = dbRecord.name,
            externalUrl = dbRecord.externalUrl?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    suspend fun currentDefaultServerName(): String? {
        val names = runtimes.mapNotNull { it.currentServerSummary()?.name?.trim()?.takeIf(String::isNotEmpty) }
        return when {
            names.isEmpty() -> null
            names.size == 1 -> names.first()
            else -> names.joinToString(" · ")
        }
    }

    fun supportedServerTypes(): List<String> {
        val types = linkedSetOf<String>()
        types += providersByType.keys
        runtimes.mapNotNullTo(types) { it.provider?.serverType?.lowercase(Locale.ROOT) }
        return types.toList()
    }

    /**
     * Returns all currently registered [MediaServerProvider] instances in deterministic display order.
     */
    fun registeredProviders(): List<MediaServerProvider> {
        val byType = linkedMapOf<String, MediaServerProvider>()
        byType.putAll(providersByType)
        for (runtime in runtimes) {
            val p = runtime.provider ?: continue
            byType.putIfAbsent(p.serverType.lowercase(Locale.ROOT), p)
        }
        return byType.values.sortedWith(
            compareBy<MediaServerProvider>({ it.sortOrder }, { it.serverType.lowercase(Locale.ROOT) }),
        )
    }

    /**
     * Returns the required [MiruFeature] when [serverType] is a known catalog provider whose feature
     * flag is disabled (and no provider instance is registered for it), or `null` otherwise.
     */
    fun disabledFeatureForType(serverType: String): MiruFeature? {
        val normalized = serverType.trim().lowercase(Locale.ROOT)
        if (providerForType(normalized) != null) return null
        disabledFeatureByProviderType[normalized]?.let { return it }
        val required = MediaServerProviderCatalog.requiredFeatureFor(normalized) ?: return null
        return required.takeUnless { it in enabledFeatures }
    }

    fun runtimeForServerType(serverType: String): ManagedMediaServerRuntime? =
        runtimes.firstOrNull { it.serverType.equals(serverType, ignoreCase = true) }

    fun runtimeForServerId(serverId: String): ManagedMediaServerRuntime? =
        activeRuntimes[serverId]
            ?: runtimes.firstOrNull { it.cachedServerIdOrNull() == serverId }

    fun runtimeForRecord(record: MediaServerRecord): ManagedMediaServerRuntime? =
        activeRuntimes[record.id]
            ?: runtimes.firstOrNull { matchesRuntimeRecord(it, record) }

    override suspend fun capabilitiesForServer(serverId: String?): MediaServerCapabilities {
        val normalizedId =
            serverId?.trim()?.takeIf { it.isNotEmpty() }
                ?: return featurePolicy.effectiveCapabilities(MediaServerCapabilities.FULL)
        runtimeForServerId(normalizedId)?.let { return featurePolicy.effectiveCapabilities(it.capabilities) }
        val record = mediaServerRepository.findById(normalizedId).getOrNull()
        if (record != null) {
            runtimeForRecord(record)?.let { return featurePolicy.effectiveCapabilities(it.capabilities) }
            providerForType(record.serverType)?.let { return featurePolicy.effectiveCapabilities(it.capabilities) }
            if (MediaServerProviderCatalog.isKnownServerType(record.serverType)) {
                return featurePolicy.effectiveCapabilities(MediaServerProviderCatalog.fallbackCapabilitiesFor(record.serverType))
            }
        }
        return featurePolicy.effectiveCapabilities(super.capabilitiesForServer(normalizedId))
    }

    override fun providerForType(serverType: String): MediaServerProvider? =
        providersByType[serverType.lowercase(Locale.ROOT)]
            ?: runtimeForServerType(serverType)?.provider

    fun envKeyForRecord(record: MediaServerRecord): String? {
        val matchedEnvRuntime =
            runtimes.firstOrNull { it.isEnvConfigured() && matchesRuntimeRecord(it, record) }
        if (matchedEnvRuntime != null) {
            return matchedEnvRuntime.envKey() ?: "ENV"
        }
        val recordUrl = record.baseUrl.trimEnd('/')
        val matchedDeclared =
            mediaServersConfig.servers.firstOrNull { declared ->
                if (!declared.serverType.equals(record.serverType, ignoreCase = true)) return@firstOrNull false
                if (!declared.baseUrl.trimEnd('/').equals(recordUrl, ignoreCase = true)) return@firstOrNull false
                val envRuntime = activeRuntimes[envRuntimeKey(declared.key)]
                val resolvedId = envRuntime?.cachedServerIdOrNull()
                val resolvedMid = envRuntime?.currentMachineId()
                // If this env runtime already proved its identity belongs to a DIFFERENT server, don't claim this record.
                (resolvedId == null || resolvedId == record.id) &&
                    (resolvedMid == null || resolvedMid == record.machineId)
            }
        return matchedDeclared?.key
    }

    fun envKeyForMachineId(
        machineId: String,
        serverType: String,
        baseUrl: String,
    ): String? {
        val normalizedUrl = baseUrl.trimEnd('/')
        val runtimeMatch =
            runtimes.firstOrNull { runtime ->
                if (!runtime.isEnvConfigured() || !runtime.serverType.equals(serverType, ignoreCase = true)) {
                    return@firstOrNull false
                }
                val resolvedMid = runtime.currentMachineId()
                if (resolvedMid != null) {
                    resolvedMid == machineId
                } else {
                    runtime.configuredEnvBaseUrl()?.equals(normalizedUrl, ignoreCase = true) == true
                }
            }
        if (runtimeMatch != null) {
            return runtimeMatch.envKey() ?: "ENV"
        }
        val declaredMatch =
            mediaServersConfig.servers.firstOrNull { declared ->
                if (!declared.serverType.equals(serverType, ignoreCase = true)) return@firstOrNull false
                if (!declared.baseUrl.trimEnd('/').equals(normalizedUrl, ignoreCase = true)) return@firstOrNull false
                val resolvedMid = activeRuntimes[envRuntimeKey(declared.key)]?.currentMachineId()
                resolvedMid == null || resolvedMid == machineId
            }
        return declaredMatch?.key
    }

    fun isEnvManaged(record: MediaServerRecord): Boolean = envKeyForRecord(record) != null

    fun isRuntimeActiveForRecord(record: MediaServerRecord): Boolean {
        val runtime = runtimeForRecord(record) ?: return false
        return runtime.isConfigured()
    }

    /**
     * Counts distinct active media servers (declarative env servers plus active stored DB servers
     * not already shadowed by an env server). Optionally excludes [excludingMachineId] when checking
     * whether reconnecting an existing server stays within [maxServers].
     */
    fun activeServerCount(
        dbServers: List<MediaServerRecord>,
        excludingMachineId: String? = null,
    ): Int {
        val envRuntimesCount =
            if (mediaServersConfig.servers.isNotEmpty()) {
                if (isDynamic) {
                    mediaServersConfig.servers.count { declared ->
                        providersByType.containsKey(declared.serverType.lowercase(Locale.ROOT))
                    }
                } else {
                    mediaServersConfig.servers.size
                }
            } else {
                runtimes.count { it.isEnvConfigured() }
            }
        val storedNotEnv =
            dbServers.count { record ->
                !record.encryptedToken.isNullOrBlank() &&
                    record.machineId != excludingMachineId &&
                    !isEnvManaged(record) &&
                    disabledFeatureForType(record.serverType) == null
            }
        return envRuntimesCount + storedNotEnv
    }

    fun matchRecordForRuntime(
        runtime: ManagedMediaServerRuntime,
        dbServers: List<MediaServerRecord>,
    ): MediaServerRecord? {
        val cachedId = runtime.cachedServerIdOrNull()
        val machineId = runtime.currentMachineId()
        val baseUrl = runtime.currentBaseUrl()?.trimEnd('/')
        val type = runtime.serverType
        val directMatch =
            when {
                cachedId != null -> dbServers.firstOrNull { it.id == cachedId }
                machineId != null -> dbServers.firstOrNull { it.machineId == machineId }
                baseUrl != null ->
                    dbServers.firstOrNull {
                        it.serverType.equals(type, ignoreCase = true) && it.baseUrl.trimEnd('/').equals(baseUrl, ignoreCase = true)
                    }
                else -> null
            }
        if (directMatch != null || isDynamic || runtime.isEnvConfigured()) {
            return directMatch
        }
        return dbServers.findActiveStoredServer(type)
            ?: dbServers
                .filter { it.serverType.equals(type, ignoreCase = true) }
                .maxWithOrNull(
                    compareBy<MediaServerRecord> { it.updatedAtMs }
                        .thenBy { it.createdAtMs }
                        .thenBy { it.id },
                )
    }

    private suspend fun handleServerIdResolved(
        runtimeKey: String,
        serverId: String,
        machineId: String?,
    ) {
        val targetScope = synchronized(scopeLock) { if (started) ensureScopeLocked() else null }
        activeRuntimes[runtimeKey]?.let { resolvedRuntime ->
            if (resolvedRuntime.isConfigured() && resolvedRuntime.capabilities.supportsRealtime) {
                _websocketStateChanges.tryEmit(
                    ServerWebsocketStateEvent(
                        runtimeKey = runtimeKey,
                        serverId = serverId,
                        serverName =
                            resolvedRuntime.currentServerName()
                                ?: resolvedRuntime.configuredEnvName()
                                ?: resolvedRuntime.displayName,
                        connected = resolvedRuntime.websocketConnected.value,
                    ),
                )
            }
        }
        if (!isDynamic || !runtimeKey.startsWith(ENV_RUNTIME_KEY_PREFIX) || targetScope == null) return
        // Launch asynchronously so this callback never re-enters lifecycleMutex if triggered during boot.
        targetScope.launch(CoroutineName("registry-dedup-$serverId")) {
            lifecycleMutex.withLock {
                val superseded = activeRuntimes[serverId]
                if (superseded != null && superseded.runtimeKey != runtimeKey && !superseded.isEnvConfigured()) {
                    registryLogger.info(
                        "Declarative runtime '{}' resolved to serverId={} (machineId={}); stopping superseded stored runtime",
                        runtimeKey,
                        serverId,
                        machineId,
                    )
                    detachAndStopRuntimeLocked(superseded.runtimeKey, serverId = serverId)
                    topologyVersionCounter.incrementAndGet()
                    _serverStatusChanges.tryEmit(Unit)
                }
            }
        }
    }

    private fun isClaimedByDeclaredServer(
        record: MediaServerRecord,
        claimedServerIds: Set<String>,
        claimedUrls: Set<Pair<String, String>>,
    ): Boolean {
        if (record.id in claimedServerIds) return true
        val urlKey = record.serverType.lowercase(Locale.ROOT) to record.baseUrl.trimEnd('/').lowercase(Locale.ROOT)
        return urlKey in claimedUrls
    }

    private suspend fun registerAndStartRuntimeLocked(
        runtime: ManagedMediaServerRuntime,
        targetScope: CoroutineScope,
        awaitInitialize: Boolean,
    ) {
        syncWorkerAttacher?.invoke(runtime)
        activeRuntimes[runtime.runtimeKey] = runtime
        attachCollectors(runtime, targetScope)
        if (awaitInitialize) {
            runtime.initialize().onLeft { err ->
                registryLogger.warn("Runtime '{}' initialization failed: {}", runtime.runtimeKey, err.message)
            }
            runtime.libraryStatsCollector?.start()
            runtime.userSyncService?.start()
        } else {
            runtime.start()
        }
    }

    private suspend fun detachAndStopRuntimeLocked(
        runtimeKey: String,
        serverId: String? = null,
    ) {
        val jobs = runtimeCollectorJobs.remove(runtimeKey).orEmpty()
        jobs.forEach { it.cancel() }
        jobs.forEach { it.cancelAndJoin() }
        val removed = activeRuntimes.remove(runtimeKey)
        val resolvedId = serverId ?: removed?.cachedServerIdOrNull()
        removed?.stop()
        _websocketStateChanges.tryEmit(
            ServerWebsocketStateEvent(
                runtimeKey = runtimeKey,
                serverId = resolvedId,
                serverName = null,
                connected = false,
                removed = true,
            ),
        )
    }

    private fun attachCollectors(
        runtime: ManagedMediaServerRuntime,
        targetScope: CoroutineScope,
    ) {
        if (runtimeCollectorJobs.containsKey(runtime.runtimeKey)) return
        val key = runtime.runtimeKey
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
        if (runtime.capabilities.supportsRealtime) {
            jobs +=
                targetScope.launch(CoroutineName("registry-ws-state-$key")) {
                    var emittedLiveState = false
                    runtime.websocketConnected.collect { connected ->
                        if (!runtime.capabilities.supportsRealtime) {
                            if (emittedLiveState) {
                                emittedLiveState = false
                                _websocketStateChanges.emit(
                                    ServerWebsocketStateEvent(
                                        runtimeKey = key,
                                        serverId = runtime.cachedServerIdOrNull(),
                                        serverName = runtime.currentServerName() ?: runtime.configuredEnvName() ?: runtime.displayName,
                                        connected = false,
                                        removed = true,
                                    ),
                                )
                            }
                            return@collect
                        }
                        if (!runtime.isConfigured() && !connected) return@collect
                        emittedLiveState = true
                        _websocketStateChanges.emit(
                            ServerWebsocketStateEvent(
                                runtimeKey = key,
                                serverId = runtime.cachedServerIdOrNull(),
                                serverName = runtime.currentServerName() ?: runtime.configuredEnvName() ?: runtime.displayName,
                                connected = connected,
                            ),
                        )
                    }
                }
            jobs +=
                targetScope.launch(CoroutineName("registry-ws-reconnect-$key")) {
                    runtime.websocketReconnected.collect {
                        if (!runtime.capabilities.supportsRealtime) return@collect
                        _websocketReconnected.emit(
                            ServerWebsocketReconnectEvent(
                                runtimeKey = key,
                                serverId = runtime.cachedServerIdOrNull(),
                                serverName = runtime.currentServerName() ?: runtime.configuredEnvName() ?: runtime.displayName,
                            ),
                        )
                    }
                }
        }
        runtimeCollectorJobs[key] = jobs
    }

    private fun ensureScopeLocked(): CoroutineScope {
        if (!scope.isActive) {
            scope = newRegistryScope()
        }
        return scope
    }

    private fun newRegistryScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("media-server-registry"))

    private fun matchesRuntimeRecord(
        runtime: ManagedMediaServerRuntime,
        record: MediaServerRecord,
    ): Boolean {
        val cachedId = runtime.cachedServerIdOrNull()
        if (cachedId != null) return cachedId == record.id
        val mid = runtime.currentMachineId()
        if (mid != null) return mid == record.machineId
        if (!runtime.serverType.equals(record.serverType, ignoreCase = true)) return false
        val base = runtime.currentBaseUrl()?.trimEnd('/') ?: runtime.configuredEnvBaseUrl()?.trimEnd('/')
        return base != null && base.equals(record.baseUrl.trimEnd('/'), ignoreCase = true)
    }

    private fun findRuntimeByCachedId(serverId: String): ManagedMediaServerRuntime? =
        activeRuntimes[serverId]?.takeIf { it.isConfigured() }
            ?: runtimes.firstOrNull { it.isConfigured() && it.cachedServerIdOrNull() == serverId }

    private fun findRuntimeForRecord(record: MediaServerRecord): ManagedMediaServerRuntime? {
        val direct = runtimeForRecord(record)?.takeIf { it.isConfigured() }
        if (direct != null) return direct
        if (isDynamic) return null
        val sameType = runtimes.filter { it.isConfigured() && it.serverType.equals(record.serverType, ignoreCase = true) }
        return if (sameType.size == 1) sameType.first() else null
    }

    companion object {
        private const val MERGED_EVENT_BUFFER_CAPACITY = 256
        private const val MERGED_HEALTH_BUFFER_CAPACITY = 64
        private const val NO_CONFIGURED_SERVERS_MESSAGE = "No configured media servers"
        private const val NO_LIBRARY_CAPABLE_SERVERS_MESSAGE = "No configured media servers support library syncing"
        private const val NO_LIBRARY_ACCESS_SERVERS_MESSAGE = "No configured media servers support library access syncing"
        private const val NO_USER_ROSTER_SERVERS_MESSAGE = "No configured media servers support user roster syncing"
        private const val ENV_RUNTIME_KEY_PREFIX = "env:"

        fun envRuntimeKey(envKey: String): String = "$ENV_RUNTIME_KEY_PREFIX$envKey"
    }
}
