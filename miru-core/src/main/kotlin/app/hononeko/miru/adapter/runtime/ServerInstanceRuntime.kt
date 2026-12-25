package app.hononeko.miru.adapter.runtime

import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.DelegatingMediaServerAdapter
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaServerNotificationSource
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.OpenedServerConnection
import app.hononeko.miru.adapter.RealtimeConnectionSignal
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.adapter.ReconcileHealthSignal
import app.hononeko.miru.adapter.SecretDecryptor
import app.hononeko.miru.adapter.ServerAuthMethod
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerCredentialsCodec
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.ServerRuntimeOptions
import app.hononeko.miru.adapter.ServerSummary
import app.hononeko.miru.adapter.StaticServerConfig
import app.hononeko.miru.adapter.toRealtimeConnectionSignal

import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.library.LibraryStatsCollector
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.port.isUniqueConstraintError
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.MediaServerSlug
import app.hononeko.miru.persistence.model.findActiveStoredServer
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.MediaUserSyncService
import app.hononeko.miru.session.ActiveSessionsSink
import app.hononeko.miru.session.ExcludedLibrarySessionFilter
import app.hononeko.miru.session.FeatureGatedSessionFilter
import app.hononeko.miru.session.ReconcileTrigger
import app.hononeko.miru.session.SessionReconciler
import app.hononeko.miru.session.SessionStateEngine
import arrow.core.Either
import arrow.core.flatMap
import arrow.core.left
import arrow.core.raise.either
import arrow.core.right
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
import kotlin.time.Duration.Companion.seconds

private val runtimeLogger = LoggerFactory.getLogger("app.hononeko.miru.adapter.ServerInstanceRuntime")

data class ReachabilityTransition(
    val previousReachable: Boolean?,
    val effectiveSignal: ReconcileHealthSignal,
    val recoveredFromFailure: Boolean,
)

/**
 * Hysteresis state machine for UI/API server reachability.
 *
 * Background reconcile failures on a previously-healthy server keep `reachable = true` until
 * [failureThreshold] consecutive failures or [failureWindowMs] of sustained failures elapse,
 * preventing transient timeouts from flapping servers offline. Auth failures, initial failures
 * before a server has ever succeeded, and explicit live admin health checks update reachability
 * immediately.
 */
class ServerReachabilityTracker(
    private val failureThreshold: Int = DEFAULT_UNHEALTHY_FAILURE_THRESHOLD,
    private val failureWindowMs: Long = DEFAULT_UNHEALTHY_WINDOW_MS,
) {
    init {
        require(failureThreshold >= 1) { "failureThreshold must be >= 1" }
        require(failureWindowMs >= 0L) { "failureWindowMs must be >= 0" }
    }

    private val lock = Any()
    private var hasEverSucceeded = false
    private var consecutiveFailures = 0
    private var firstFailureAtMs: Long? = null
    private var current: ReconcileHealthSignal? = null

    fun currentHealth(): ReconcileHealthSignal? = synchronized(lock) { current }

    fun hasPendingFailuresOrOffline(): Boolean =
        synchronized(lock) {
            current?.reachable == false || consecutiveFailures > 0
        }

    fun reset() {
        synchronized(lock) {
            hasEverSucceeded = false
            consecutiveFailures = 0
            firstFailureAtMs = null
            current = null
        }
    }

    fun recordReconcileOutcome(
        outcome: Either<MiruError, Unit>,
        nowMs: Long,
        serverId: String?,
    ): ReachabilityTransition =
        synchronized(lock) {
            val previousReachable = current?.reachable
            val hadPriorFailure = previousReachable == false || consecutiveFailures > 0
            val next =
                outcome.fold(
                    ifRight = {
                        hasEverSucceeded = true
                        consecutiveFailures = 0
                        firstFailureAtMs = null
                        ReconcileHealthSignal(
                            reachable = true,
                            errorMessage = null,
                            timestampMs = nowMs,
                            serverId = serverId,
                        )
                    },
                    ifLeft = { err ->
                        consecutiveFailures++
                        val firstFail = firstFailureAtMs ?: nowMs.also { firstFailureAtMs = it }
                        val isAuthError = err is MiruError.UpstreamAuthError
                        val thresholdReached =
                            consecutiveFailures >= failureThreshold ||
                                (nowMs - firstFail) >= failureWindowMs
                        if (isAuthError || !hasEverSucceeded || thresholdReached) {
                            ReconcileHealthSignal(
                                reachable = false,
                                errorMessage = err.message,
                                timestampMs = nowMs,
                                serverId = serverId,
                            )
                        } else {
                            ReconcileHealthSignal(
                                reachable = true,
                                errorMessage = null,
                                timestampMs = current?.timestampMs ?: nowMs,
                                serverId = serverId ?: current?.serverId,
                            )
                        }
                    },
                )
            current = next
            ReachabilityTransition(
                previousReachable = previousReachable,
                effectiveSignal = next,
                recoveredFromFailure = outcome.isRight() && hadPriorFailure,
            )
        }

    fun recordLiveHealthCheck(
        outcome: Either<MiruError, ServerIdentity>,
        nowMs: Long,
        serverId: String?,
    ): ReachabilityTransition =
        synchronized(lock) {
            val previousReachable = current?.reachable
            val hadPriorFailure = previousReachable == false || consecutiveFailures > 0
            val next =
                outcome.fold(
                    ifRight = {
                        hasEverSucceeded = true
                        consecutiveFailures = 0
                        firstFailureAtMs = null
                        ReconcileHealthSignal(
                            reachable = true,
                            errorMessage = null,
                            timestampMs = nowMs,
                            serverId = serverId,
                        )
                    },
                    ifLeft = { err ->
                        consecutiveFailures = maxOf(consecutiveFailures + 1, failureThreshold)
                        if (firstFailureAtMs == null) {
                            firstFailureAtMs = nowMs
                        }
                        ReconcileHealthSignal(
                            reachable = false,
                            errorMessage = err.message,
                            timestampMs = nowMs,
                            serverId = serverId,
                        )
                    },
                )
            current = next
            ReachabilityTransition(
                previousReachable = previousReachable,
                effectiveSignal = next,
                recoveredFromFailure = outcome.isRight() && hadPriorFailure,
            )
        }

    companion object {
        const val DEFAULT_UNHEALTHY_FAILURE_THRESHOLD = 3
        const val DEFAULT_UNHEALTHY_WINDOW_MS = 60_000L
    }
}

/**
 * Provider-agnostic runtime managing a single media server instance's adapter, notification source,
 * [SessionReconciler], [SessionStateEngine], and attached sync workers ([LibraryStatsCollector] and
 * [MediaUserSyncService]), supporting zero-config startup, stored encrypted credentials, and live hot-reload.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class ServerInstanceRuntime(
    override val provider: MediaServerProvider,
    private val options: ServerRuntimeOptions = ServerRuntimeOptions(),
    sessionConfig: SessionConfig = SessionConfig(),
    private val mediaServerRepository: MediaServerRepository,
    private val secretDecryptor: SecretDecryptor =
        SecretDecryptor { _, _ ->
            Either.Left(MiruError.ValidationError("MIRU_ENCRYPTION_KEY is not configured"))
        },
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    // Injected so the caller can wrap them, for example to invalidate cached stats when a play is recorded
    userRepository: UserRepository,
    activeSessionRepository: ActiveSessionRepository,
    playbackHistoryRepository: PlaybackWriteRepository,
    transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val targetServerId: String? = null,
    override val runtimeKey: String =
        options.staticConfig?.envKey?.let { "env:$it" } ?: targetServerId ?: provider.serverType,
    private val onServerIdResolved: (suspend (runtimeKey: String, serverId: String, machineId: String?) -> Unit)? = null,
    onReconcileCompleted: ((trigger: ReconcileTrigger, durationNanos: Long) -> Unit)? = null,
    private val excludedSectionsProvider: suspend (String) -> Set<String> = { emptySet() },
    private val libraryRepository: LibraryAccessRepository? = null,
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
) : RealtimeLifecycle,
    ManagedMediaServerRuntime {
    private data class ActivePipeline(
        val scope: CoroutineScope,
        val connection: OpenedServerConnection,
        val reconciler: SessionReconciler,
        val eventForwarderJob: Job?,
    ) {
        suspend fun stopAndClose() {
            try {
                coroutineScope {
                    launch { reconciler.stop() }
                    connection.notificationSource?.let { active -> launch { active.stop() } }
                }
                eventForwarderJob?.cancelAndJoin()
            } finally {
                scope.cancel()
                Either.catch { connection.onClose() }.onLeft { err ->
                    runtimeLogger.debug("Failed to close media server connection resources: {}", err.message)
                }
            }
        }
    }

    override val serverType: String = provider.serverType
    override val displayName: String = provider.displayName
    override val adapter: DelegatingMediaServerAdapter =
        DelegatingMediaServerAdapter(
            serverType = provider.serverType,
            defaultCapabilities = provider.capabilities,
        )
    override val capabilities: MediaServerCapabilities
        get() = featurePolicy.effectiveCapabilities(adapter.currentDelegate()?.capabilities ?: provider.capabilities)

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
    override val websocketConnected: StateFlow<Boolean> = _websocketConnected.asStateFlow()

    private val _websocketReconnected =
        MutableSharedFlow<Unit>(
            extraBufferCapacity = WS_RECONNECT_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    override val websocketReconnected: SharedFlow<Unit> = _websocketReconnected.asSharedFlow()

    private val lifecycleLock = Any()
    private val reloadMutex = Mutex()
    private val serverIdMutex = Mutex()
    private var managerScope = newManagerScope()
    private var started = false

    @Volatile
    private var activeBaseUrl: String? = null

    @Volatile
    private var activeMachineId: String? = null

    @Volatile
    private var lastIdentity: ServerIdentity? = null

    private data class CachedSummarySnapshot(
        val generation: Long,
        val summary: ServerSummary,
    )

    @Volatile
    private var cachedServerId: String? = targetServerId

    @Volatile
    private var cachedServerSummary: CachedSummarySnapshot? = null

    private fun currentCacheGenerationOrNull(): Long? {
        val cachingRepo = mediaServerRepository as? CachingMediaServerRepository
        if (cachingRepo == null || !cachingRepo.isCachingEnabled()) {
            cachedServerSummary = null
            return null
        }
        return cachingRepo.snapshotGeneration()
    }

    private fun storeCachedSummary(
        summary: ServerSummary?,
        startedGeneration: Long? = null,
    ) {
        if (summary == null) {
            cachedServerSummary = null
            return
        }
        val cachingRepo = mediaServerRepository as? CachingMediaServerRepository
        if (cachingRepo == null || !cachingRepo.isCachingEnabled()) {
            cachedServerSummary = null
            return
        }
        val expectedGen = startedGeneration ?: cachingRepo.snapshotGeneration()
        if (cachingRepo.snapshotGeneration() != expectedGen) {
            return
        }
        val snapshot = CachedSummarySnapshot(generation = expectedGen, summary = summary)
        cachedServerSummary = snapshot
        if (!cachingRepo.isCachingEnabled() || cachingRepo.snapshotGeneration() != expectedGen) {
            if (cachedServerSummary === snapshot) {
                cachedServerSummary = null
            }
        }
    }

    private fun readCachedSummary(currentGen: Long? = currentCacheGenerationOrNull()): ServerSummary? {
        if (currentGen == null) return null
        val snapshot = cachedServerSummary ?: return null
        if (snapshot.generation != currentGen) {
            cachedServerSummary = null
            return null
        }
        return snapshot.summary
    }

    @Volatile
    private var lastRegistrationError: MiruError? = null

    @Volatile
    private var activePollIntervalSeconds: Int = options.pollIntervalSeconds

    @Volatile
    private var activeWebsocketEnabled: Boolean = options.websocketEnabled && provider.capabilities.supportsRealtime

    private val reachabilityTracker = ServerReachabilityTracker()

    @Volatile
    private var activeCredentialSource: CredentialSource = CredentialSource.NOT_CONFIGURED

    @Volatile
    private var activeCredentials: ServerCredentials? = null

    @Volatile
    private var onReloadLibrarySync: (suspend () -> Unit)? = null

    @Volatile
    private var _libraryStatsCollector: LibraryStatsCollector? = null

    @Volatile
    private var _userSyncService: MediaUserSyncService? = null

    @Volatile
    private var activePipeline: ActivePipeline? = null

    @Volatile
    private var activeSessionFilter: ExcludedLibrarySessionFilter? = null
    private var startupJob: Job? = null
    private var postReloadSyncJob: Job? = null

    override val libraryStatsCollector: LibraryStatsCollector?
        get() = _libraryStatsCollector

    override val userSyncService: MediaUserSyncService?
        get() = _userSyncService

    /**
     * Pure read-only server ID resolver (never issues upstream health checks or DB writes on read
     * paths). Server identity registration happens exclusively during lifecycle activation
     * ([initialize], [reload], [ensureServerRegistered], and reconcile/health recovery).
     */
    override val serverIdProvider: suspend () -> Either<MiruError, String> = {
        cachedServerId?.right()
            ?: serverIdMutex.withLock {
                cachedServerId?.right()
                    ?: lookupCurrentServerIdReadOnly()
            }
    }

    /**
     * Explicit lifecycle write path probing the active media server's health/identity and upserting
     * its canonical [MediaServerRecord] into [mediaServerRepository] when not yet registered.
     */
    override suspend fun ensureServerRegistered(): Either<MiruError, String> =
        cachedServerId?.right()
            ?: serverIdMutex.withLock {
                cachedServerId?.right()
                    ?: registerCurrentServerIdLocked()
            }

    override fun invalidateCachedSummary() {
        cachedServerSummary = null
    }

    override val sessionEngine: SessionStateEngine =
        SessionStateEngine(
            serverIdProvider = serverIdProvider,
            userRepository = userRepository,
            activeSessionRepository = activeSessionRepository,
            playbackHistoryRepository = playbackHistoryRepository,
            config = sessionConfig,
            clock = clock,
            idGenerator = idGenerator,
            transactionRunner = transactionRunner,
            onReconcileCompleted = onReconcileCompleted,
            featurePolicy = featurePolicy,
            localOwnerPolicy = provider.localOwnerPolicy,
        )

    /**
     * Attaches per-server sync workers so [ServerInstanceRuntime] owns their start/stop lifecycle
     * and triggers an initial library + user sync after every runtime reload.
     */
    override fun attachSyncWorkers(
        libraryStatsCollector: LibraryStatsCollector?,
        userSyncService: MediaUserSyncService?,
    ) {
        val effectiveCollector = if (capabilities.supportsLibraries) libraryStatsCollector else null
        val effectiveUserSync =
            if (capabilities.supportsUserRoster && capabilities.supportsUserIdentity) userSyncService else null
        val shouldStart =
            synchronized(lifecycleLock) {
                _libraryStatsCollector = effectiveCollector
                _userSyncService = effectiveUserSync
                started
            }
        if (shouldStart) {
            effectiveCollector?.start()
            effectiveUserSync?.start()
        }
    }

    override fun setOnReloadLibrarySync(callback: (suspend () -> Unit)?) {
        onReloadLibrarySync = callback
    }

    override fun currentBaseUrl(): String? = activeBaseUrl

    override fun currentMachineId(): String? = activeMachineId

    override fun cachedServerIdOrNull(): String? = cachedServerId

    override fun currentCredentialSource(): CredentialSource = activeCredentialSource

    override fun currentAuthMethod(): ServerAuthMethod? = activeCredentials?.authMethod

    override fun currentAuthUsername(): String? = activeCredentials?.usernameOrNull()

    override fun isConfigured(): Boolean = adapter.currentDelegate() != null

    override fun websocketEnabled(): Boolean = activeWebsocketEnabled

    override fun pollIntervalSeconds(): Int = activePollIntervalSeconds

    override fun isEnvConfigured(): Boolean = options.staticConfig != null

    override fun envKey(): String? = options.staticConfig?.envKey

    override fun configuredEnvBaseUrl(): String? = options.staticConfig?.baseUrl?.trim()?.trimEnd('/')

    override fun configuredEnvName(): String? = options.staticConfig?.name

    override fun configuredEnvSlug(): String? = options.staticConfig?.slug

    override fun defaultClientIdentifier(): String? = options.defaultClientIdentifier

    override fun connectionState(): ConnectionState =
        activePipeline?.connection?.notificationSource?.connectionState?.value ?: ConnectionState.Disconnected

    override fun lastReconcileHealth(): ReconcileHealthSignal? = reachabilityTracker.currentHealth()

    override fun lastServerIdentity(): ServerIdentity? = lastIdentity

    override suspend fun currentServerName(): String? = currentServerSummary()?.name ?: options.staticConfig?.name

    override suspend fun currentServerSummary(): ServerSummary? {
        if (!isConfigured()) return null
        val startedGen = currentCacheGenerationOrNull()
        readCachedSummary(startedGen)?.let { return it }
        val serverId = cachedServerId ?: targetServerId
        val machineId = activeMachineId
        val baseUrl = activeBaseUrl?.trimEnd('/')
        val matched =
            when {
                serverId != null -> mediaServerRepository.findById(serverId).getOrNull()
                machineId != null -> mediaServerRepository.findByMachineId(machineId).getOrNull()
                else -> {
                    val servers = mediaServerRepository.findAll().getOrNull().orEmpty()
                    when {
                        baseUrl != null ->
                            servers.firstOrNull {
                                it.serverType.equals(serverType, ignoreCase = true) &&
                                    it.baseUrl.trimEnd('/').equals(baseUrl, ignoreCase = true)
                            }
                        targetServerId == null && options.staticConfig == null ->
                            servers.firstOrNull { it.serverType.equals(serverType, ignoreCase = true) }
                        else -> null
                    }
                }
            }
        val id = serverId ?: matched?.id ?: return null
        val name = matched?.name?.trim()?.takeIf { it.isNotEmpty() } ?: options.staticConfig?.name
        val externalUrl = matched?.externalUrl?.trim()?.takeIf { it.isNotEmpty() } ?: options.staticConfig?.externalUrl
        val summary = ServerSummary(id = id, name = name, externalUrl = externalUrl)
        if ((cachedServerId != null || matched != null) && startedGen != null) {
            storeCachedSummary(summary, startedGeneration = startedGen)
        }
        return summary
    }

    override fun start() {
        val (collector, userSync) =
            synchronized(lifecycleLock) {
                started = true
                if (activePipeline == null && startupJob?.isActive != true) {
                    val scope = ensureManagerScopeLocked()
                    startupJob =
                        scope.launch {
                            initialize()
                        }
                }
                _libraryStatsCollector to _userSyncService
            }
        collector?.start()
        userSync?.start()
    }

    override suspend fun initialize(): Either<MiruError, Boolean> =
        reloadMutex.withLock {
            val staticConfig = options.staticConfig
            if (staticConfig != null) {
                val startedGen = currentCacheGenerationOrNull()
                val existingTarget =
                    targetServerId
                        ?.let { sid -> mediaServerRepository.findById(sid).getOrNull() }
                        ?.takeIf { it.serverType.equals(serverType, ignoreCase = true) }
                val persistedMachineId = existingTarget?.machineId ?: findPersistedEnvMachineId(staticConfig)
                activateLocked(
                    baseUrl = staticConfig.baseUrl,
                    credentials = staticConfig.credentials,
                    machineId = existingTarget?.machineId,
                    persistedMachineId = persistedMachineId,
                    clientIdentifier = staticConfig.clientIdentifier ?: options.defaultClientIdentifier,
                    source = CredentialSource.ENV_OVERRIDE,
                    triggerSync = true,
                    serverId = existingTarget?.id,
                    serverSummary =
                        existingTarget?.let { existing ->
                            ServerSummary(
                                id = existing.id,
                                name = existing.name.trim().takeIf { it.isNotEmpty() } ?: staticConfig.name,
                                externalUrl =
                                    staticConfig.externalUrl?.trim()?.takeIf { it.isNotEmpty() }
                                        ?: existing.externalUrl?.trim()?.takeIf { it.isNotEmpty() },
                            )
                        },
                    summaryGeneration = startedGen,
                    pollIntervalSeconds = options.pollIntervalSeconds,
                    websocketEnabled = options.websocketEnabled,
                )
                true.right()
            } else {
                loadAndActivateStoredLocked(triggerSync = true)
            }
        }

    private suspend fun findPersistedEnvMachineId(staticConfig: StaticServerConfig): String? {
        val normalizedUrl = staticConfig.baseUrl.trim().trimEnd('/')
        val normalizedSlug = staticConfig.slug?.trim()?.lowercase()?.takeIf(String::isNotEmpty)
        val sameType =
            mediaServerRepository
                .findAll()
                .getOrNull()
                .orEmpty()
                .filter { it.serverType.equals(serverType, ignoreCase = true) }
        val matched =
            sameType.firstOrNull { it.baseUrl.trimEnd('/').equals(normalizedUrl, ignoreCase = true) }
                ?: normalizedSlug?.let { slug -> sameType.firstOrNull { it.slug.equals(slug, ignoreCase = true) } }
        return matched?.machineId?.trim()?.takeIf { it.isNotEmpty() }
    }

    override suspend fun reloadFromStoredCredentials(): Either<MiruError, Boolean> =
        reloadMutex.withLock {
            if (options.staticConfig != null) {
                false.right()
            } else {
                loadAndActivateStoredLocked(triggerSync = true)
            }
        }

    suspend fun reload(
        baseUrl: String,
        secret: String,
        machineId: String? = null,
        clientIdentifier: String? = options.defaultClientIdentifier,
        source: CredentialSource = CredentialSource.STORED_ENCRYPTED,
        credentials: ServerCredentials = ServerCredentials.Token(secret),
    ) {
        reloadMutex.withLock {
            activateLocked(
                baseUrl = baseUrl,
                credentials = credentials,
                machineId = machineId,
                clientIdentifier = clientIdentifier,
                source = source,
                triggerSync = true,
            )
        }
    }

    override suspend fun discardExcludedSessions(
        serverId: String,
        excludedSectionKeys: Set<String>,
    ): Either<MiruError, Int> {
        val filter = activeSessionFilter
        filter?.clearCache()
        return sessionEngine
            .discardSessionsForSections(
                serverId = serverId,
                excludedSectionKeys = excludedSectionKeys,
                resolveSectionKey = { ratingKey ->
                    filter?.resolveSectionKeyForRatingKey(serverId, ratingKey)
                        ?: libraryRepository?.findSectionKeyForRatingKey(serverId, ratingKey)?.getOrNull()
                        ?: adapter.mediaDetails?.fetchMediaSectionKey(ratingKey)?.getOrNull()
                },
            ).map { it.size }
    }

    override suspend fun disconnect(serverId: String?): Either<MiruError, Int> {
        val pendingStartup = synchronized(lifecycleLock) { startupJob.also { startupJob = null } }
        pendingStartup?.cancelAndJoin()

        return reloadMutex.withLock {
            val pendingSync = synchronized(lifecycleLock) { postReloadSyncJob.also { postReloadSyncJob = null } }
            pendingSync?.cancelAndJoin()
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
                runtimeLogger.info(
                    "Disconnected {} runtime {} closedSessions={}",
                    displayName,
                    targetServerId ?: "none",
                    closedSessions,
                )
                closedSessions
            }
        }
    }

    override suspend fun stop() {
        val pendingStartup =
            synchronized(lifecycleLock) {
                started = false
                startupJob.also { startupJob = null }
            }
        pendingStartup?.cancelAndJoin()

        reloadMutex.withLock {
            val snapshot =
                synchronized(lifecycleLock) {
                    StopSnapshot(
                        pendingStartup = startupJob.also { startupJob = null },
                        pendingSync = postReloadSyncJob.also { postReloadSyncJob = null },
                        collector = _libraryStatsCollector,
                        userSync = _userSyncService,
                    )
                }
            // Drain all sync workers BEFORE closing the active pipeline and HTTP client while holding
            // reloadMutex so no concurrent reload can spawn another sync job against a closing client.
            coroutineScope {
                snapshot.pendingStartup?.let { launch { it.cancelAndJoin() } }
                snapshot.pendingSync?.let { launch { it.cancelAndJoin() } }
                snapshot.collector?.let { launch { it.stop() } }
                snapshot.userSync?.let { launch { it.stop() } }
            }
            stopActivePipelineLocked()
            clearActiveStateLocked()
            sessionEngine.resetInMemoryState()
        }
        synchronized(lifecycleLock) {
            managerScope.cancel()
        }
    }

    override suspend fun recordHealthCheck(outcome: Either<MiruError, ServerIdentity>) {
        if (!isConfigured()) return
        if (outcome is Either.Right) {
            lastIdentity = outcome.value
            if (cachedServerId == null) {
                ensureServerRegistered()
            }
        }
        val nowMs = clock()
        val resolvedServerId = cachedServerId ?: currentServerSummary()?.id
        val transition = reachabilityTracker.recordLiveHealthCheck(outcome = outcome, nowMs = nowMs, serverId = resolvedServerId)
        if (transition.previousReachable != transition.effectiveSignal.reachable) {
            _statusChanges.tryEmit(Unit)
        }
        if (transition.recoveredFromFailure) {
            activePipeline?.connection?.notificationSource?.wakeUp()
        }
    }

    private fun newManagerScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("$serverType-runtime-manager"))

    private fun ensureManagerScopeLocked(): CoroutineScope {
        if (!managerScope.isActive) {
            managerScope = newManagerScope()
        }
        return managerScope
    }

    private fun clearActiveStateLocked() {
        adapter.setDelegate(null)
        activeSessionFilter = null
        activeBaseUrl = null
        activeMachineId = null
        lastIdentity = null
        cachedServerId = targetServerId
        cachedServerSummary = null
        lastRegistrationError = null
        reachabilityTracker.reset()
        activeCredentialSource = CredentialSource.NOT_CONFIGURED
        activeCredentials = null
        activePollIntervalSeconds = options.pollIntervalSeconds
        activeWebsocketEnabled = options.websocketEnabled && capabilities.supportsRealtime
        _websocketConnected.value = false
    }

    private suspend fun loadAndActivateStoredLocked(triggerSync: Boolean): Either<MiruError, Boolean> =
        either {
            val startedGen = currentCacheGenerationOrNull()
            val stored =
                if (targetServerId != null) {
                    mediaServerRepository
                        .findById(targetServerId)
                        .bind()
                        ?.takeIf { !it.encryptedToken.isNullOrBlank() }
                } else {
                    mediaServerRepository.findAll().bind().findActiveStoredServer(serverType)
                }
            if (stored == null) {
                runtimeLogger.debug("No {} server configured yet; runtime remains dormant", displayName)
                return@either false
            }

            val encrypted = stored.encryptedToken ?: return@either false
            val decrypted =
                secretDecryptor.decrypt(encrypted = encrypted, recordId = stored.machineId).fold(
                    ifLeft = { error ->
                        runtimeLogger.warn(
                            "Found stored {} credentials for '{}' but failed to decrypt ({}); " +
                                "waiting for valid MIRU_ENCRYPTION_KEY or re-auth",
                            displayName,
                            stored.name,
                            error.message,
                        )
                        raise(error)
                    },
                    ifRight = { it },
                )

            val credentials =
                ServerCredentialsCodec.decode(decrypted).fold(
                    ifLeft = { error ->
                        runtimeLogger.warn(
                            "Stored {} credentials for '{}' failed validation: {}",
                            displayName,
                            stored.name,
                            error.message,
                        )
                        raise(error)
                    },
                    ifRight = { it },
                )

            activateLocked(
                baseUrl = stored.baseUrl,
                credentials = credentials,
                machineId = stored.machineId,
                clientIdentifier = stored.clientIdentifier ?: options.defaultClientIdentifier,
                source = CredentialSource.STORED_ENCRYPTED,
                triggerSync = triggerSync,
                serverId = stored.id,
                serverSummary =
                    ServerSummary(
                        id = stored.id,
                        name = stored.name.trim().takeIf { it.isNotEmpty() },
                        externalUrl = stored.externalUrl?.trim()?.takeIf { it.isNotEmpty() },
                    ),
                summaryGeneration = startedGen,
                pollIntervalSeconds = stored.pollIntervalSeconds ?: options.pollIntervalSeconds,
                websocketEnabled = stored.websocketEnabled ?: options.websocketEnabled,
            )
            true
        }

    @Suppress("LongParameterList")
    private suspend fun activateLocked(
        baseUrl: String,
        credentials: ServerCredentials,
        machineId: String?,
        clientIdentifier: String?,
        source: CredentialSource,
        triggerSync: Boolean,
        serverId: String? = null,
        serverSummary: ServerSummary? = null,
        summaryGeneration: Long? = null,
        persistedMachineId: String? = machineId,
        pollIntervalSeconds: Int = options.pollIntervalSeconds,
        websocketEnabled: Boolean = options.websocketEnabled,
    ) {
        stopActivePipelineLocked()

        val normalizedBaseUrl = baseUrl.trim().trimEnd('/')
        val requestedWebsocketEnabled = websocketEnabled && provider.capabilities.supportsRealtime
        val connectionConfig =
            ServerInstanceConnectionConfig(
                baseUrl = normalizedBaseUrl,
                credentials = credentials,
                pollIntervalSeconds = pollIntervalSeconds,
                websocketEnabled = requestedWebsocketEnabled,
                clientIdentifier = clientIdentifier ?: options.defaultClientIdentifier,
                requestTimeoutSeconds = options.staticConfig?.requestTimeoutOverrideSeconds ?: options.requestTimeoutSeconds,
                persistedMachineId = persistedMachineId,
            )
        val pipelineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("$serverType-realtime-$runtimeKey"))
        val connection = provider.openConnection(connectionConfig, pipelineScope)
        val connectionSupportsRealtime = connection.adapter.capabilities.supportsRealtime
        val notificationSource = if (connectionSupportsRealtime) connection.notificationSource else null
        val effectiveWebsocketEnabled = requestedWebsocketEnabled && connectionSupportsRealtime && notificationSource != null
        val wsDisconnectSignals =
            MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val wsConnectSignals =
            MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val forwarderJob =
            notificationSource?.let {
                startEventForwarder(
                    activeListener = it,
                    concreteAdapter = connection.adapter,
                    pipelineScope = pipelineScope,
                    wsDisconnectSignals = wsDisconnectSignals,
                    wsConnectSignals = wsConnectSignals,
                )
            }
        if (notificationSource == null) {
            _websocketConnected.value = false
        }
        val sessionFilter =
            ExcludedLibrarySessionFilter(
                delegate = sessionEngine,
                serverIdProvider = serverIdProvider,
                excludedSectionsProvider = excludedSectionsProvider,
                adapter = connection.adapter,
                libraryRepository = libraryRepository,
                clock = clock,
            )
        activeSessionFilter = sessionFilter
        val featureGatedSink: ActiveSessionsSink =
            FeatureGatedSessionFilter(
                delegate = sessionFilter,
                policy = featurePolicy,
            )
        val registrationAwareSink =
            object : ActiveSessionsSink {
                override suspend fun onSnapshots(
                    snapshots: List<app.hononeko.miru.adapter.ActiveStreamSnapshot>,
                    trigger: app.hononeko.miru.session.ReconcileTrigger,
                    stopped: Set<app.hononeko.miru.session.StoppedPlayback>,
                ) {
                    if (cachedServerId == null && isConfigured()) {
                        ensureServerRegistered()
                    }
                    featureGatedSink.onSnapshots(snapshots, trigger, stopped)
                }

                override suspend fun tryApplyPlayingEvent(event: MediaServerEvent.PlayingEvent): Boolean =
                    featureGatedSink.tryApplyPlayingEvent(event)
            }
        val reconciler =
            createReconciler(
                concreteAdapter = connection.adapter,
                sink = registrationAwareSink,
                pipelineScope = pipelineScope,
                notificationSource = notificationSource,
                wsDisconnectSignals = wsDisconnectSignals,
                wsConnectSignals = wsConnectSignals,
                pollIntervalSeconds = pollIntervalSeconds,
            )

        activePipeline =
            ActivePipeline(
                scope = pipelineScope,
                connection = connection,
                reconciler = reconciler,
                eventForwarderJob = forwarderJob,
            )

        activeBaseUrl = normalizedBaseUrl
        activeMachineId = machineId
        activeCredentialSource = source
        activeCredentials = credentials
        activePollIntervalSeconds = pollIntervalSeconds
        activeWebsocketEnabled = effectiveWebsocketEnabled
        cachedServerId = serverId
        if (serverSummary != null && summaryGeneration != null) {
            storeCachedSummary(serverSummary, startedGeneration = summaryGeneration)
        } else {
            cachedServerSummary = null
        }
        lastRegistrationError = null
        reachabilityTracker.reset()
        adapter.setDelegate(connection.adapter)

        if (cachedServerId == null) {
            // Register env-configured or newly-reloaded servers during activation rather than
            // performing lazy writes inside read-only serverIdProvider() lookups.
            ensureServerRegistered()
        }

        notificationSource?.start()
        reconciler.start()
        _statusChanges.tryEmit(Unit)

        runtimeLogger.info(
            "Activated {} runtime for {} (source={})",
            displayName,
            normalizedBaseUrl,
            source,
        )

        if (triggerSync) {
            launchPostReloadSync()
        }
    }

    private fun launchPostReloadSync() {
        val customCallback = onReloadLibrarySync
        val collector = if (capabilities.supportsLibraries) _libraryStatsCollector else null
        val userSync = if (capabilities.supportsUserRoster) _userSyncService else null
        val syncAction: (suspend () -> Unit) =
            customCallback ?: if (collector != null || userSync != null) {
                {
                    collector?.syncInitial()?.onLeft { error ->
                        runtimeLogger.warn("Post-reload library sync ({}) failed: {}", serverType, error.message)
                    }
                    userSync?.syncOnce()?.onLeft { error ->
                        runtimeLogger.warn("Post-reload user sync ({}) failed: {}", serverType, error.message)
                    }
                }
            } else {
                return
            }

        synchronized(lifecycleLock) {
            postReloadSyncJob?.cancel()
            postReloadSyncJob =
                ensureManagerScopeLocked().launch(CoroutineName("$serverType-post-reload-sync")) {
                    Either.catch { syncAction() }.onLeft { err ->
                        runtimeLogger.warn("Post-reload {} library sync failed: {}", displayName, err.message)
                    }
                }
        }
    }

    private fun startEventForwarder(
        activeListener: MediaServerNotificationSource,
        concreteAdapter: MediaServerAdapter,
        pipelineScope: CoroutineScope,
        wsDisconnectSignals: MutableSharedFlow<Unit>,
        wsConnectSignals: MutableSharedFlow<Unit>,
    ): Job =
        pipelineScope.launch(CoroutineName("$serverType-event-forwarder")) {
            launch(CoroutineName("$serverType-ws-state-forwarder")) {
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
                        reachabilityTracker.hasPendingFailuresOrOffline()
                    ) {
                        wsConnectSignals.tryEmit(Unit)
                    }
                    if (prev != null && state != prev) {
                        _statusChanges.tryEmit(Unit)
                    }
                }
            }
            launch(CoroutineName("$serverType-ws-reconnect-forwarder")) {
                activeListener.reconnected.collect {
                    _websocketReconnected.tryEmit(Unit)
                }
            }
            // Single unified event fan-out: notify catalog timeline hooks once and forward into
            // DelegatingMediaServerAdapter so SessionReconciler & LibraryStatsCollector share one bus.
            activeListener.events.collect { event ->
                if (event is MediaServerEvent.TimelineEvent) {
                    concreteAdapter.libraryCatalog?.onTimelineEvent(event)
                }
                adapter.emitEvent(event)
            }
        }

    private fun createReconciler(
        concreteAdapter: MediaServerAdapter,
        sink: ActiveSessionsSink,
        pipelineScope: CoroutineScope,
        notificationSource: MediaServerNotificationSource?,
        wsDisconnectSignals: MutableSharedFlow<Unit>,
        wsConnectSignals: MutableSharedFlow<Unit>,
        pollIntervalSeconds: Int = options.pollIntervalSeconds,
    ): SessionReconciler =
        SessionReconciler(
            adapter = concreteAdapter,
            sink = sink,
            scope = pipelineScope,
            interval = pollIntervalSeconds.seconds,
            reconnectSignals = notificationSource?.let { merge(it.reconnected, wsConnectSignals) } ?: emptyFlow(),
            disconnectSignals = if (notificationSource != null) wsDisconnectSignals else emptyFlow(),
            eventStream = if (notificationSource != null) adapter.stableEvents() else emptyFlow(),
            onReconcileOutcome = { outcome ->
                if (outcome.isRight() && cachedServerId == null && isConfigured()) {
                    ensureServerRegistered()
                }
                val nowMs = clock()
                val resolvedServerId = cachedServerId ?: currentServerSummary()?.id
                val rawSignal =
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
                val transition =
                    reachabilityTracker.recordReconcileOutcome(
                        outcome = outcome,
                        nowMs = nowMs,
                        serverId = resolvedServerId,
                    )
                _reconcileHealth.tryEmit(rawSignal)
                if (transition.previousReachable != transition.effectiveSignal.reachable) {
                    _statusChanges.tryEmit(Unit)
                }
                if (transition.recoveredFromFailure) {
                    notificationSource?.wakeUp()
                }
            },
        )

    private suspend fun stopActivePipelineLocked() {
        val pendingSync = synchronized(lifecycleLock) { postReloadSyncJob.also { postReloadSyncJob = null } }
        pendingSync?.cancelAndJoin()
        val current = activePipeline
        activePipeline = null
        try {
            current?.stopAndClose()
        } finally {
            _websocketConnected.value = false
        }
    }

    private suspend fun lookupCurrentServerIdReadOnly(): Either<MiruError, String> {
        val normalizedBaseUrl =
            activeBaseUrl?.trimEnd('/')
                ?: return MiruError
                    .UpstreamUnavailable(
                        provider = serverType,
                        message = "$displayName server is not configured",
                        reason = UpstreamFailureReason.NOT_CONFIGURED,
                    ).left()

        val startedGen = currentCacheGenerationOrNull()
        return mediaServerRepository.findAll().flatMap { servers ->
            val verifiedMatch =
                targetServerId?.let { sid -> servers.firstOrNull { it.id == sid } }
                    ?: activeMachineId?.let { mid -> servers.firstOrNull { it.machineId == mid } }
            if (verifiedMatch != null) {
                cachedServerId = verifiedMatch.id
                if (startedGen != null) {
                    storeCachedSummary(
                        ServerSummary(
                            id = verifiedMatch.id,
                            name = verifiedMatch.name.trim().takeIf { it.isNotEmpty() } ?: options.staticConfig?.name,
                            externalUrl =
                                verifiedMatch.externalUrl?.trim()?.takeIf { it.isNotEmpty() }
                                    ?: options.staticConfig?.externalUrl,
                        ),
                        startedGeneration = startedGen,
                    )
                }
                return@flatMap verifiedMatch.id.right()
            }
            // Unverified baseUrl fallback is NOT cached into cachedServerId so once the server comes
            // online its real machineIdentifier is verified (preventing attribution to an old server on IP reuse).
            val baseUrlMatch =
                servers.firstOrNull { server ->
                    server.serverType.equals(adapter.serverType, ignoreCase = true) &&
                        server.baseUrl.trimEnd('/').equals(normalizedBaseUrl, ignoreCase = true) &&
                        (options.staticConfig != null || !server.encryptedToken.isNullOrBlank())
                }
            baseUrlMatch?.id?.right()
                ?: (
                    lastRegistrationError
                        ?: MiruError.UpstreamUnavailable(
                            provider = serverType,
                            message = "$displayName server identity is not yet registered",
                        )
                ).left()
        }
    }

    private suspend fun registerCurrentServerIdLocked(): Either<MiruError, String> {
        val normalizedBaseUrl =
            activeBaseUrl?.trimEnd('/')
                ?: return MiruError
                    .UpstreamUnavailable(
                        provider = serverType,
                        message = "$displayName server is not configured",
                        reason = UpstreamFailureReason.NOT_CONFIGURED,
                    ).left()

        return adapter.checkHealth().fold(
            ifRight = { identity ->
                val resolvedMachineId = identity.machineIdentifier.trim()
                if (resolvedMachineId.isEmpty() || resolvedMachineId.equals(UNKNOWN_MACHINE_ID, ignoreCase = true)) {
                    val invalidError =
                        MiruError.UpstreamUnavailable(
                            provider = serverType,
                            message = "$displayName server did not report a valid machineIdentifier",
                        )
                    lastRegistrationError = invalidError
                    return@fold invalidError.left()
                }
                activeMachineId = resolvedMachineId
                lastIdentity = identity
                val nowMs = clock()
                val existing =
                    mediaServerRepository
                        .findByMachineId(resolvedMachineId)
                        .getOrNull()
                        ?.takeIf { it.serverType.equals(adapter.serverType, ignoreCase = true) }
                val staticConfig = options.staticConfig
                val effectiveName =
                    when {
                        activeCredentialSource == CredentialSource.ENV_OVERRIDE && !staticConfig?.name.isNullOrBlank() ->
                            staticConfig.name
                        activeCredentialSource == CredentialSource.STORED_ENCRYPTED && existing != null && existing.name.isNotBlank() ->
                            existing.name
                        else -> identity.friendlyName
                    }
                val explicitEnvSlug = staticConfig?.slug?.trim()?.lowercase()?.takeIf(String::isNotEmpty)
                val initialSlug = resolveInitialSlug(explicitEnvSlug, existing, effectiveName)
                val record =
                    MediaServerRecord(
                        id = existing?.id ?: targetServerId ?: idGenerator(),
                        slug = initialSlug,
                        name = effectiveName,
                        serverType = adapter.serverType,
                        machineId = resolvedMachineId,
                        baseUrl = normalizedBaseUrl,
                        externalUrl = staticConfig?.externalUrl ?: existing?.externalUrl,
                        pollIntervalSeconds = staticConfig?.pollIntervalOverrideSeconds ?: existing?.pollIntervalSeconds,
                        websocketEnabled = staticConfig?.websocketEnabledOverride ?: existing?.websocketEnabled,
                        createdAtMs = existing?.createdAtMs ?: nowMs,
                        updatedAtMs = nowMs,
                    )
                upsertWithSlugFallback(
                    record = record,
                    existing = existing,
                    explicitEnvSlug = explicitEnvSlug,
                ).map { saved ->
                    syncEnvConfiguredFields(
                        saved = saved,
                        existing = existing,
                        explicitEnvSlug = explicitEnvSlug,
                        staticConfig = staticConfig,
                        nowMs = nowMs,
                    )
                    lastRegistrationError = null
                    cachedServerId = saved.id
                    storeCachedSummary(
                        ServerSummary(
                            id = saved.id,
                            name = saved.name.trim().takeIf { it.isNotEmpty() } ?: staticConfig?.name,
                            externalUrl =
                                if (activeCredentialSource == CredentialSource.ENV_OVERRIDE && staticConfig != null) {
                                    staticConfig.externalUrl?.trim()?.takeIf { it.isNotEmpty() }
                                } else {
                                    saved.externalUrl?.trim()?.takeIf { it.isNotEmpty() }
                                },
                        ),
                    )
                    onServerIdResolved?.invoke(runtimeKey, saved.id, resolvedMachineId)
                    saved.id
                }
            },
            ifLeft = { healthError ->
                lastRegistrationError = healthError
                healthError.left()
            },
        )
    }

    private suspend fun resolveInitialSlug(
        explicitEnvSlug: String?,
        existing: MediaServerRecord?,
        effectiveName: String,
    ): String {
        if (explicitEnvSlug != null) return explicitEnvSlug
        if (existing != null) return existing.slug
        if (options.reservedSlugs.isEmpty()) return ""
        val existingSlugs =
            mediaServerRepository
                .findAll()
                .getOrNull()
                .orEmpty()
                .mapTo(HashSet()) { it.slug }
        return MediaServerSlug.generateUnique(
            effectiveName,
            adapter.serverType,
            existingSlugs + options.reservedSlugs,
        )
    }

    private suspend fun syncEnvConfiguredFields(
        saved: MediaServerRecord,
        existing: MediaServerRecord?,
        explicitEnvSlug: String?,
        staticConfig: StaticServerConfig?,
        nowMs: Long,
    ) {
        if (existing != null && explicitEnvSlug != null && saved.slug != explicitEnvSlug) {
            mediaServerRepository.updateSlug(saved.id, explicitEnvSlug, nowMs).onLeft { err ->
                runtimeLogger.warn(
                    "Failed to apply configured slug '{}' for {} server '{}': {}",
                    explicitEnvSlug,
                    displayName,
                    saved.name,
                    err.message,
                )
            }
        }
        if (activeCredentialSource == CredentialSource.ENV_OVERRIDE &&
            staticConfig != null &&
            saved.externalUrl != staticConfig.externalUrl
        ) {
            mediaServerRepository.updateExternalUrl(saved.id, staticConfig.externalUrl, nowMs).onLeft { err ->
                runtimeLogger.warn(
                    "Failed to sync configured externalUrl for {} server '{}': {}",
                    displayName,
                    saved.name,
                    err.message,
                )
            }
        }
    }

    private suspend fun upsertWithSlugFallback(
        record: MediaServerRecord,
        existing: MediaServerRecord?,
        explicitEnvSlug: String?,
    ): Either<MiruError.PersistenceError, MediaServerRecord> {
        val primary = mediaServerRepository.upsert(record)
        if (primary is Either.Right || existing != null || record.slug.isBlank()) {
            return primary
        }
        val err = (primary as Either.Left).value
        if (!isUniqueConstraintError(err)) {
            return primary
        }
        if (explicitEnvSlug != null) {
            runtimeLogger.warn(
                "Configured slug '{}' for {} server '{}' is already in use; falling back to an auto-generated slug",
                explicitEnvSlug,
                displayName,
                record.name,
            )
        }
        return mediaServerRepository.upsert(record.copy(slug = ""))
    }

    private data class StopSnapshot(
        val pendingStartup: Job?,
        val pendingSync: Job?,
        val collector: LibraryStatsCollector?,
        val userSync: MediaUserSyncService?,
    )

    private companion object {
        const val RECONCILE_HEALTH_BUFFER_CAPACITY = 64
        const val WS_RECONNECT_BUFFER_CAPACITY = 16
        const val UNKNOWN_MACHINE_ID = "unknown"
    }
}
