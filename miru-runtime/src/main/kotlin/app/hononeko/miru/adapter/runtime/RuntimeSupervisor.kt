package app.hononeko.miru.adapter.runtime

import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.ServerRuntimeOptions
import app.hononeko.miru.adapter.ServerSummary
import app.hononeko.miru.adapter.StaticServerConfig
import app.hononeko.miru.config.MediaServersConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private val supervisorLogger = LoggerFactory.getLogger("app.hononeko.miru.adapter.runtime.RuntimeSupervisor")

/**
 * Supervises the lifecycle of all active [ManagedMediaServerRuntime] instances (declarative
 * `MEDIA_SERVER_<KEY>_*` and stored DB servers), coordinating startup boot, hot activation/reload
 * (including dynamic `false <-> true` realtime capability flips), env-vs-stored deduplication,
 * single-server disconnect, and full shutdown.
 */
@Suppress("LongParameterList")
internal class RuntimeSupervisor(
    private val mediaServerRepository: MediaServerRepository,
    private val providersByType: Map<String, MediaServerProvider>,
    private val mediaServersConfig: MediaServersConfig,
    private val runtimeFactory: ServerRuntimeFactory?,
    private val activeRuntimes: ConcurrentHashMap<String, ManagedMediaServerRuntime>,
    private val eventHub: ServerEventHub,
    private val topology: ServerTopologyResolver,
    private val onSkippedDisabledServer: (suspend (serverId: String) -> Unit)? = null,
) {
    val isDynamic: Boolean = runtimeFactory != null

    private var scope = newRegistryScope()
    private val scopeLock = Any()
    private val lifecycleMutex = Mutex()
    private val topologyVersionCounter = AtomicLong(0L)

    @Volatile
    private var started = false

    @Volatile
    private var bootJob: Job? = null

    @Volatile
    private var syncWorkerAttacher: ((ManagedMediaServerRuntime) -> Unit)? = null

    fun isStarted(): Boolean = started

    fun topologyVersion(): Long = topologyVersionCounter.get()

    fun currentScope(): CoroutineScope = synchronized(scopeLock) { ensureScopeLocked() }

    fun setSyncWorkerAttacher(attacher: (ManagedMediaServerRuntime) -> Unit) {
        syncWorkerAttacher = attacher
        for (runtime in activeRuntimes.values) {
            attacher(runtime)
        }
    }

    fun start() {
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
                eventHub.attach(runtime, targetScope)
                runtime.start()
            }
        }
    }

    suspend fun bootConfiguredServers(awaitInitialize: Boolean = true) {
        synchronized(scopeLock) {
            started = true
            ensureScopeLocked()
        }
        bootConfiguredServersInternal(requireStarted = false, awaitInitialize = awaitInitialize)
    }

    suspend fun activateStoredServer(record: MediaServerRecord): Either<MiruError, Boolean> =
        lifecycleMutex.withLock {
            either {
                if (!isDynamic) {
                    val staticRuntime =
                        topology.runtimeForRecord(record) ?: topology.runtimeForServerType(record.serverType)
                    val reloaded = staticRuntime?.reloadFromStoredCredentials()?.bind() ?: false
                    topology.invalidateSummaries()
                    return@either reloaded
                }
                val factory = runtimeFactory ?: return@either false
                val targetScope = synchronized(scopeLock) { ensureScopeLocked() }
                val existing = activeRuntimes[record.id]
                if (existing != null) {
                    if (existing.serverType.equals(record.serverType, ignoreCase = true)) {
                        val hadRealtime = existing.capabilities.supportsRealtime
                        val reloaded = existing.reloadFromStoredCredentials().bind()
                        topology.invalidateSummaries()
                        topology.cacheSummary(record.toServerSummary())
                        eventHub.onRealtimeCapabilityChanged(
                            runtime = existing,
                            fallbackServerId = record.id,
                            hadRealtime = hadRealtime,
                            targetScope = targetScope,
                        )
                        bumpTopologyVersion()
                        eventHub.notifyServerStatusChanged()
                        return@either reloaded
                    }
                    // Provider type changed for the same machineId (e.g. opensubsonic <-> navidrome):
                    // tear down the old runtime so the new provider adapter & pipeline take over live.
                    detachAndStopRuntimeLocked(existing.runtimeKey, serverId = record.id)
                }
                val provider =
                    providersByType[record.serverType.lowercase(Locale.ROOT)]
                        ?: raise(MiruError.InternalError("Media server provider '${record.serverType}' is not registered"))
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
                topology.invalidateTopology()
                eventHub.attach(runtime, targetScope)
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
                topology.invalidateSummaries()
                topology.cacheSummary(record.toServerSummary())
                if (runtime.isConfigured() && runtime.capabilities.supportsRealtime) {
                    eventHub.emitWebsocketState(
                        ServerWebsocketStateEvent(
                            runtimeKey = runtime.runtimeKey,
                            serverId = runtime.cachedServerIdOrNull() ?: record.id,
                            serverName = runtime.currentServerName() ?: record.name,
                            connected = runtime.websocketConnected.value,
                        ),
                    )
                }
                bumpTopologyVersion()
                eventHub.notifyServerStatusChanged()
                initialized
            }
        }

    suspend fun disconnectServer(serverId: String): Either<MiruError, Int> =
        lifecycleMutex.withLock {
            either {
                val runtime = topology.runtimeForServerId(serverId) ?: return@either 0
                val closedSessions = runtime.disconnect(serverId).bind()
                if (isDynamic) {
                    detachAndStopRuntimeLocked(runtime.runtimeKey, serverId = serverId)
                } else {
                    eventHub.emitWebsocketState(
                        ServerWebsocketStateEvent(
                            runtimeKey = runtime.runtimeKey,
                            serverId = serverId,
                            serverName = null,
                            connected = false,
                            removed = true,
                        ),
                    )
                }
                topology.invalidateSummaries()
                bumpTopologyVersion()
                eventHub.notifyServerStatusChanged()
                closedSessions
            }
        }

    suspend fun stop() {
        val pendingBoot =
            synchronized(scopeLock) {
                started = false
                bootJob.also { bootJob = null }
            }
        pendingBoot?.cancelAndJoin()

        lifecycleMutex.withLock {
            eventHub.detachAll()
            val toStop = activeRuntimes.values.toList()
            coroutineScope {
                for (runtime in toStop) {
                    launch { runtime.stop() }
                }
            }
            if (isDynamic) {
                activeRuntimes.clear()
                bumpTopologyVersion()
            }
            topology.invalidateSummaries()
            synchronized(scopeLock) {
                scope.cancel()
            }
        }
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
                    supervisorLogger.warn(
                        "Skipping declared MEDIA_SERVER_{}_*: unsupported serverType '{}'",
                        declared.key,
                        declared.serverType,
                    )
                    continue
                }
                claimedUrls += declared.serverType.lowercase(Locale.ROOT) to declared.baseUrl.trimEnd('/').lowercase(Locale.ROOT)

                val runtimeKey = MediaServerRegistry.envRuntimeKey(declared.key)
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
                                allowSelfLinking = declared.allowSelfLinking,
                            ),
                        reservedSlugs = siblingReservedSlugs,
                    )
                val runtime = factory.create(provider, runtimeKey, options, null, ::handleServerIdResolved)
                registerAndStartRuntimeLocked(runtime, targetScope, awaitInitialize = awaitInitialize)
                if (awaitInitialize) {
                    runtime.ensureServerRegistered().onRight { resolvedId ->
                        claimedServerIds += resolvedId
                    }
                }
            }

            val dbServers =
                mediaServerRepository.findAll().fold(
                    ifLeft = { err ->
                        supervisorLogger.warn("Failed to load stored media servers on startup: {}", err.message)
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

            topology.invalidateSummaries()
            bumpTopologyVersion()
            eventHub.notifyServerStatusChanged()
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
                supervisorLogger.info(
                    "Stored server '{}' ({}) matches declarative MEDIA_SERVER_* configuration; env configuration takes precedence",
                    record.name,
                    record.id,
                )
            }
            return
        }
        val disabledFeature = topology.disabledFeatureForType(record.serverType)
        if (disabledFeature != null) {
            supervisorLogger.info(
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

    private suspend fun handleServerIdResolved(
        runtimeKey: String,
        serverId: String,
        machineId: String?,
    ) {
        val targetScope = synchronized(scopeLock) { if (started) ensureScopeLocked() else null }
        topology.invalidateSummaries()
        activeRuntimes[runtimeKey]?.let { resolvedRuntime ->
            resolvedRuntime.currentServerSummary()?.let(topology::cacheSummary)
            if (resolvedRuntime.isConfigured() && resolvedRuntime.capabilities.supportsRealtime) {
                eventHub.emitWebsocketState(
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
                    supervisorLogger.info(
                        "Declarative runtime '{}' resolved to serverId={} (machineId={}); stopping superseded stored runtime",
                        runtimeKey,
                        serverId,
                        machineId,
                    )
                    detachAndStopRuntimeLocked(superseded.runtimeKey, serverId = serverId)
                    bumpTopologyVersion()
                    eventHub.notifyServerStatusChanged()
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
        topology.invalidateTopology()
        eventHub.attach(runtime, targetScope)
        if (awaitInitialize) {
            runtime.initialize().onLeft { err ->
                supervisorLogger.warn("Runtime '{}' initialization failed: {}", runtime.runtimeKey, err.message)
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
        val removed = activeRuntimes.remove(runtimeKey)
        topology.invalidateTopology()
        val resolvedId = serverId ?: removed?.cachedServerIdOrNull()
        eventHub.detach(runtimeKey = runtimeKey, serverId = resolvedId)
        removed?.stop()
    }

    private fun bumpTopologyVersion() {
        topology.invalidateTopology()
        topologyVersionCounter.incrementAndGet()
    }

    private fun ensureScopeLocked(): CoroutineScope {
        if (!scope.isActive) {
            scope = newRegistryScope()
        }
        return scope
    }

    private fun newRegistryScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("media-server-registry"))

    private fun MediaServerRecord.toServerSummary(): ServerSummary =
        ServerSummary(
            id = id,
            name = name.trim().takeIf { it.isNotEmpty() },
            externalUrl = externalUrl?.trim()?.takeIf { it.isNotEmpty() },
        )

    private companion object {
        const val ENV_RUNTIME_KEY_PREFIX = "env:"
    }
}
