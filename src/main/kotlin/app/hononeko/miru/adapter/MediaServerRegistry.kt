package app.hononeko.miru.adapter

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
import app.hononeko.miru.service.MediaUserSyncService
import app.hononeko.miru.session.SessionEvent
import app.hononeko.miru.session.SessionStateEngine
import arrow.core.Either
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
import org.slf4j.LoggerFactory

private val registryLogger = LoggerFactory.getLogger("app.hononeko.miru.adapter.MediaServerRegistry")
private val DEFAULT_DISCONNECTED_STATE: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

/**
 * Runtime contract shared by managed media server instances so [MediaServerRegistry] can manage
 * lifecycles, event streams, sync workers, and server-scoped routing uniformly.
 */
interface ManagedMediaServerRuntime : RealtimeLifecycle {
    val serverType: String
    val provider: MediaServerProvider?
        get() = null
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

    fun isEnvConfigured(): Boolean = false

    fun configuredEnvBaseUrl(): String? = null

    fun defaultClientIdentifier(): String? = null

    fun currentCredentialSource(): CredentialSource = CredentialSource.NOT_CONFIGURED

    fun connectionState(): ConnectionState

    fun lastReconcileHealth(): ReconcileHealthSignal?

    suspend fun currentServerName(): String? = currentServerSummary()?.name

    suspend fun currentServerSummary(): ServerSummary?

    fun attachSyncWorkers(
        libraryStatsCollector: LibraryStatsCollector?,
        userSyncService: MediaUserSyncService?,
    ) = Unit

    fun setOnReloadLibrarySync(callback: (suspend () -> Unit)?)

    suspend fun reloadFromStoredCredentials(): Either<MiruError, Boolean> = Either.Right(false)

    suspend fun disconnect(serverId: String? = null): Either<MiruError, Int> = Either.Right(0)

    /**
     * Records a live health probe result into the runtime's latest reachability snapshot without
     * emitting onto [reconcileHealth] (which feeds consecutive-failure webhooks).
     */
    suspend fun recordHealthCheck(outcome: Either<MiruError, ServerIdentity>) = Unit
}

/**
 * Coordinates all configured media server runtimes, merges their session and health event streams,
 * resolves server-scoped [MediaServerAdapter] instances, and dispatches cross-server sync operations.
 */
class MediaServerRegistry(
    val runtimes: List<ManagedMediaServerRuntime>,
    private val mediaServerRepository: MediaServerRepository,
) : RealtimeLifecycle,
    ServerAdapterResolver,
    LibrarySyncTrigger {
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("media-server-registry"))
    private val lock = Any()
    private val collectorJobs = mutableListOf<Job>()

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

    fun librarySyncEvents(): Flow<LibrarySyncSummary> =
        runtimes.mapNotNull { it.libraryStatsCollector?.syncEvents }.merge()

    suspend fun runDeepLibraryScanAll(): Either<MiruError, String> {
        val collectors = runtimes.mapNotNull { runtime -> runtime.libraryStatsCollector?.let { runtime to it } }
        return if (collectors.isEmpty()) {
            Either.Right(NO_CONFIGURED_SERVERS_MESSAGE)
        } else {
            runDeepLibraryScanAcrossServers(collectors)
        }
    }

    suspend fun runLibraryAccessSyncAll(): Either<MiruError, String> {
        val collectors = runtimes.mapNotNull { runtime -> runtime.libraryStatsCollector?.let { runtime to it } }
        return if (collectors.isEmpty()) {
            Either.Right(NO_CONFIGURED_SERVERS_MESSAGE)
        } else {
            runLibraryAccessSyncAcrossServers(collectors)
        }
    }

    suspend fun runUserSyncAll(): Either<MiruError, String> {
        val userSyncs = runtimes.mapNotNull { runtime -> runtime.userSyncService?.let { runtime to it } }
        return if (userSyncs.isEmpty()) {
            Either.Right(NO_CONFIGURED_SERVERS_MESSAGE)
        } else {
            runUserSyncAcrossServers(userSyncs)
        }
    }

    suspend fun runLibraryMetadataEnrichAll(): Either<MiruError, String> {
        val collectors = runtimes.mapNotNull { runtime -> runtime.libraryStatsCollector?.let { runtime to it } }
        return if (collectors.isEmpty()) {
            Either.Right(NO_CONFIGURED_SERVERS_MESSAGE)
        } else {
            runLibraryMetadataEnrichAcrossServers(collectors)
        }
    }

    /** Re-syncs the users of the media server [serverId] now, logging (not failing on) upstream errors. */
    suspend fun syncUsersOf(serverId: String) {
        for (runtime in runtimes) {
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
        val collectors = runtimes.mapNotNull { runtime -> runtime.libraryStatsCollector?.let { runtime to it } }
        if (collectors.isEmpty()) {
            return Either.Left(MiruError.UpstreamUnavailable("media_server", NO_CONFIGURED_SERVERS_MESSAGE))
        }
        val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedServerId != null) {
            val match =
                collectors.firstOrNull { (runtime, _) ->
                    runtime.isConfigured() &&
                        (
                            runtime.cachedServerIdOrNull() == normalizedServerId ||
                                runtime.serverIdProvider().getOrNull() == normalizedServerId
                            )
                }
                    ?: return Either.Left(MiruError.NotFound(resource = "Media server", id = normalizedServerId))
            return match.second.triggerSync(deep = deep, sectionKey = sectionKey)
        }

        val active = collectors.filter { (runtime, _) -> runtime.isConfigured() }
        if (active.isEmpty()) {
            return collectors.first().second.triggerSync(deep = deep, sectionKey = sectionKey)
        }
        val results = active.map { (_, collector) -> collector.triggerSync(deep = deep, sectionKey = sectionKey) }
        if (results.size == 1) return results.first()

        val successes = results.mapNotNull { it.getOrNull() }
        if (successes.isEmpty()) return results.first()
        return Either.Right(
            LibrarySyncSummary(
                mode = if (deep) LibrarySyncMode.DEEP else LibrarySyncMode.FAST,
                syncedSections = successes.sumOf { it.syncedSections },
                failedSections = successes.sumOf { it.failedSections },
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

    override fun start() {
        synchronized(lock) {
            if (!scope.isActive) {
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("media-server-registry"))
            }
            if (collectorJobs.isEmpty()) {
                for (runtime in runtimes) {
                    collectorJobs +=
                        scope.launch(CoroutineName("registry-sessions-${runtime.serverType}")) {
                            runtime.sessionEngine.sessionEvents.collect { event ->
                                _sessionEvents.emit(event)
                            }
                        }
                    collectorJobs +=
                        scope.launch(CoroutineName("registry-health-${runtime.serverType}")) {
                            runtime.reconcileHealth.collect { signal ->
                                _reconcileHealth.emit(signal)
                            }
                        }
                    runtime.realtimeConnection?.let { rtFlow ->
                        collectorJobs +=
                            scope.launch(CoroutineName("registry-realtime-${runtime.serverType}")) {
                                rtFlow.collect { signal ->
                                    _realtimeConnection.emit(signal)
                                }
                            }
                    }
                    collectorJobs +=
                        scope.launch(CoroutineName("registry-status-${runtime.serverType}")) {
                            runtime.statusChanges.collect {
                                _serverStatusChanges.emit(Unit)
                            }
                        }
                }
            }
        }
        runtimes.forEach { it.start() }
    }

    override suspend fun stop() {
        val jobs =
            synchronized(lock) {
                collectorJobs.toList().also { collectorJobs.clear() }
            }
        jobs.forEach { it.cancel() }
        jobs.forEach { it.cancelAndJoin() }
        coroutineScope {
            for (runtime in runtimes) {
                launch { runtime.stop() }
            }
        }
        synchronized(lock) {
            scope.cancel()
        }
    }

    suspend fun currentSessions(): List<ActiveSessionRecord> =
        runtimes.flatMap { it.sessionEngine.currentSessions() }

    suspend fun currentLiveTechnical(): Map<ActiveSessionKey, StreamTechnicalInfo> =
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

    fun runtimeForServerType(serverType: String): ManagedMediaServerRuntime? =
        runtimes.firstOrNull { it.serverType.equals(serverType, ignoreCase = true) }

    fun providerForType(serverType: String): MediaServerProvider? =
        runtimeForServerType(serverType)?.provider

    fun isEnvManaged(record: MediaServerRecord): Boolean {
        val matchedRuntime = runtimeForServerType(record.serverType) ?: return false
        if (!matchedRuntime.isEnvConfigured()) return false
        if (matchesRuntimeRecord(matchedRuntime, record)) return true
        val envBaseUrl = matchedRuntime.configuredEnvBaseUrl()?.trimEnd('/')
        return envBaseUrl != null && record.baseUrl.trimEnd('/') == envBaseUrl
    }

    fun isRuntimeActiveForRecord(record: MediaServerRecord): Boolean {
        val runtime = runtimeForServerType(record.serverType) ?: return false
        if (!runtime.isConfigured()) return false
        val cachedId = runtime.cachedServerIdOrNull()
        if (cachedId != null) return cachedId == record.id
        val mid = runtime.currentMachineId()
        if (mid != null) return mid == record.machineId
        val base = runtime.currentBaseUrl()?.trimEnd('/')
        return base != null && base == record.baseUrl.trimEnd('/')
    }

    fun matchRecordForRuntime(
        runtime: ManagedMediaServerRuntime,
        dbServers: List<MediaServerRecord>,
    ): MediaServerRecord? {
        val cachedId = runtime.cachedServerIdOrNull()
        val machineId = runtime.currentMachineId()
        val baseUrl = runtime.currentBaseUrl()?.trimEnd('/')
        val type = runtime.serverType
        return cachedId?.let { id -> dbServers.firstOrNull { it.id == id } }
            ?: machineId?.let { mid -> dbServers.firstOrNull { it.machineId == mid } }
            ?: baseUrl?.let { url ->
                dbServers.firstOrNull {
                    it.serverType.equals(type, ignoreCase = true) && it.baseUrl.trimEnd('/') == url
                }
            }
            ?: dbServers.findActiveStoredServer(type)
            ?: dbServers
                .filter { it.serverType.equals(type, ignoreCase = true) }
                .maxWithOrNull(
                    compareBy<MediaServerRecord> { it.updatedAtMs }
                        .thenBy { it.createdAtMs }
                        .thenBy { it.id },
                )
    }

    private fun matchesRuntimeRecord(
        runtime: ManagedMediaServerRuntime,
        record: MediaServerRecord,
    ): Boolean {
        val cachedId = runtime.cachedServerIdOrNull()
        if (cachedId != null && cachedId == record.id) return true
        val mid = runtime.currentMachineId()
        if (mid != null && mid == record.machineId) return true
        val base = runtime.currentBaseUrl()?.trimEnd('/')
        return base != null && base == record.baseUrl.trimEnd('/')
    }

    private fun findRuntimeByCachedId(serverId: String): ManagedMediaServerRuntime? =
        runtimes.firstOrNull { it.isConfigured() && it.cachedServerIdOrNull() == serverId }

    private fun findRuntimeForRecord(record: MediaServerRecord): ManagedMediaServerRuntime? {
        val normalizedType = record.serverType.lowercase()
        val normalizedUrl = record.baseUrl.trimEnd('/')
        return runtimes.firstOrNull { runtime ->
            runtime.isConfigured() &&
                runtime.serverType.equals(normalizedType, ignoreCase = true) &&
                (
                    (runtime.currentMachineId() != null && runtime.currentMachineId() == record.machineId) ||
                        runtime.currentBaseUrl()?.trimEnd('/') == normalizedUrl
                    )
        } ?: runtimes.firstOrNull { it.isConfigured() && it.serverType.equals(normalizedType, ignoreCase = true) }
    }

    private companion object {
        const val MERGED_EVENT_BUFFER_CAPACITY = 256
        const val MERGED_HEALTH_BUFFER_CAPACITY = 64
        const val NO_CONFIGURED_SERVERS_MESSAGE = "No configured media servers"
    }
}
