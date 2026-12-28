package app.hononeko.miru.adapter.runtime

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ServerSummary
import app.hononeko.miru.config.MediaServersConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.findActiveStoredServer
import app.hononeko.miru.persistence.repository.ReferenceSnapshotMetadata
import app.hononeko.miru.persistence.repository.MediaServerRepository
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Read-only topology and server-identity resolver backing [MediaServerRegistry].
 *
 * Maintains a cached sorted snapshot of active runtimes (invalidated only on topology mutations)
 * and a bounded in-memory [ServerSummary] cache so hot read paths (SSE, webhooks, artwork proxy,
 * API routing) avoid repeated `mediaServerRepository.findAll()` queries and never trigger lazy
 * `serverIdProvider()` writes.
 */
@Suppress("TooManyFunctions")
internal class ServerTopologyResolver(
    private val mediaServerRepository: MediaServerRepository,
    private val activeRuntimes: ConcurrentHashMap<String, ManagedMediaServerRuntime>,
    private val staticRuntimes: List<ManagedMediaServerRuntime>,
    private val isDynamic: Boolean,
    private val providersByType: Map<String, MediaServerProvider>,
    private val disabledFeatureByProviderType: Map<String, MiruFeature>,
    private val mediaServersConfig: MediaServersConfig,
    private val enabledFeatures: Set<MiruFeature>,
    private val featurePolicy: MediaFeaturePolicy,
) : ServerAdapterResolver {
    private data class VersionedTopology(
        val version: Long,
        val runtimes: List<ManagedMediaServerRuntime>,
    )

    private data class CachedSummary(
        val generation: Long,
        val summary: ServerSummary,
    )

    private val topologyVersion = AtomicLong(0L)
    private val cachedSortedRuntimes = AtomicReference<VersionedTopology?>(null)
    private val summaryCacheById = ConcurrentHashMap<String, CachedSummary>()
    private val summaryCacheGeneration = AtomicLong(Long.MIN_VALUE)

    private fun snapshotMetadataOrNull(): ReferenceSnapshotMetadata? =
        mediaServerRepository as? ReferenceSnapshotMetadata

    private fun syncSummaryCacheGeneration(): Long? {
        val snapshotMeta = snapshotMetadataOrNull()
        if (snapshotMeta == null || !snapshotMeta.isCachingEnabled()) {
            if (summaryCacheGeneration.getAndSet(Long.MIN_VALUE) != Long.MIN_VALUE || summaryCacheById.isNotEmpty()) {
                summaryCacheById.clear()
            }
            return null
        }
        val gen = snapshotMeta.snapshotGeneration()
        val prev = summaryCacheGeneration.get()
        if (prev != gen) {
            summaryCacheById.clear()
            summaryCacheGeneration.set(gen)
        }
        return gen
    }

    private fun storeSummaryIfCurrent(
        id: String,
        summary: ServerSummary,
        startedGen: Long?,
    ) {
        if (startedGen == null) return
        val snapshotMeta = snapshotMetadataOrNull() ?: return
        if (!snapshotMeta.isCachingEnabled() || snapshotMeta.snapshotGeneration() != startedGen) {
            return
        }
        val entry = CachedSummary(generation = startedGen, summary = summary)
        summaryCacheById[id] = entry
        if (!snapshotMeta.isCachingEnabled() || snapshotMeta.snapshotGeneration() != startedGen) {
            summaryCacheById.remove(id, entry)
        }
    }

    fun invalidateTopology() {
        topologyVersion.incrementAndGet()
        cachedSortedRuntimes.set(null)
    }

    fun invalidateSummaries() {
        summaryCacheById.clear()
        summaryCacheGeneration.set(Long.MIN_VALUE)
        for (runtime in activeRuntimes.values) {
            runtime.invalidateCachedSummary()
        }
        if (!isDynamic) {
            for (runtime in staticRuntimes) {
                runtime.invalidateCachedSummary()
            }
        }
    }

    fun cacheSummary(summary: ServerSummary) {
        val startedGen = syncSummaryCacheGeneration()
        storeSummaryIfCurrent(summary.id, summary, startedGen)
    }

    fun runtimes(): List<ManagedMediaServerRuntime> {
        if (!isDynamic) return staticRuntimes
        val startedVersion = topologyVersion.get()
        val current = cachedSortedRuntimes.get()
        if (current != null && current.version == startedVersion) {
            return current.runtimes
        }
        val sorted =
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
        if (topologyVersion.get() == startedVersion) {
            val candidate = VersionedTopology(startedVersion, sorted)
            if (cachedSortedRuntimes.compareAndSet(current, candidate) && topologyVersion.get() != startedVersion) {
                cachedSortedRuntimes.compareAndSet(candidate, null)
            }
        }
        return sorted
    }

    fun activeAdapters(): List<MediaServerAdapter> =
        runtimes().filter { it.isConfigured() }.map { it.adapter }

    override suspend fun activeServerAdapters(): List<Pair<String?, MediaServerAdapter>> =
        runtimes()
            .filter { it.isConfigured() }
            .map { runtime ->
                val sid = runtime.cachedServerIdOrNull() ?: runtime.currentServerSummary()?.id
                sid to runtime.adapter
            }

    override fun configuredBaseUrls(): List<String> =
        runtimes().mapNotNull { it.currentBaseUrl()?.trim()?.takeIf(String::isNotEmpty) }

    override suspend fun adapterForServer(serverId: String?): MediaServerAdapter? {
        val normalizedId = serverId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        findRuntimeByCachedId(normalizedId)?.let { return it.adapter }

        val record = mediaServerRepository.findById(normalizedId).getOrNull()
        if (record != null) {
            findRuntimeForRecord(record)?.let { return it.adapter }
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
        val startedGen = syncSummaryCacheGeneration()
        if (startedGen != null) {
            summaryCacheById[normalizedId]
                ?.takeIf { it.generation == startedGen }
                ?.let { return it.summary }
        }

        runtimeForServerId(normalizedId)?.currentServerSummary()?.let { summary ->
            if (summary.id == normalizedId) {
                storeSummaryIfCurrent(normalizedId, summary, startedGen)
                return summary
            }
        }
        for (runtime in runtimes()) {
            val summary = runtime.currentServerSummary()
            if (summary != null && summary.id == normalizedId) {
                storeSummaryIfCurrent(normalizedId, summary, startedGen)
                return summary
            }
        }
        val dbRecord = mediaServerRepository.findById(normalizedId).getOrNull() ?: return null
        val fromDb =
            ServerSummary(
                id = dbRecord.id,
                name = dbRecord.name,
                externalUrl = dbRecord.externalUrl?.trim()?.takeIf { it.isNotEmpty() },
            )
        storeSummaryIfCurrent(normalizedId, fromDb, startedGen)
        return fromDb
    }

    suspend fun currentDefaultServerName(): String? {
        val names = runtimes().mapNotNull { it.currentServerSummary()?.name?.trim()?.takeIf(String::isNotEmpty) }
        return when {
            names.isEmpty() -> null
            names.size == 1 -> names.first()
            else -> names.joinToString(" · ")
        }
    }

    suspend fun currentWebsocketStates(): List<ServerWebsocketStateEvent> =
        runtimes()
            .filter { it.isConfigured() && it.capabilities.supportsRealtime }
            .map { runtime ->
                ServerWebsocketStateEvent(
                    runtimeKey = runtime.runtimeKey,
                    serverId = runtime.cachedServerIdOrNull(),
                    serverName = runtime.currentServerName() ?: runtime.configuredEnvName() ?: runtime.displayName,
                    connected = runtime.websocketConnected.value,
                )
            }

    fun supportedServerTypes(): List<String> {
        val types = linkedSetOf<String>()
        types += providersByType.keys
        runtimes().mapNotNullTo(types) { it.provider?.serverType?.lowercase(Locale.ROOT) }
        return types.toList()
    }

    fun registeredProviders(): List<MediaServerProvider> {
        val byType = linkedMapOf<String, MediaServerProvider>()
        byType.putAll(providersByType)
        for (runtime in runtimes()) {
            val p = runtime.provider ?: continue
            byType.putIfAbsent(p.serverType.lowercase(Locale.ROOT), p)
        }
        return byType.values.sortedWith(
            compareBy<MediaServerProvider>({ it.sortOrder }, { it.serverType.lowercase(Locale.ROOT) }),
        )
    }

    fun disabledFeatureForType(serverType: String): MiruFeature? {
        val normalized = serverType.trim().lowercase(Locale.ROOT)
        if (providerForType(normalized) != null) return null
        disabledFeatureByProviderType[normalized]?.let { return it }
        val required = MediaServerProviderCatalog.requiredFeatureFor(normalized) ?: return null
        return required.takeUnless { it in enabledFeatures }
    }

    fun runtimeForServerType(serverType: String): ManagedMediaServerRuntime? =
        runtimes().firstOrNull { it.serverType.equals(serverType, ignoreCase = true) }

    fun runtimeForServerId(serverId: String): ManagedMediaServerRuntime? =
        activeRuntimes[serverId]
            ?: runtimes().firstOrNull { it.cachedServerIdOrNull() == serverId }

    fun runtimeForRecord(record: MediaServerRecord): ManagedMediaServerRuntime? =
        activeRuntimes[record.id]
            ?: runtimes().firstOrNull { matchesRuntimeRecord(it, record) }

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
            runtimes().firstOrNull { it.isEnvConfigured() && matchesRuntimeRecord(it, record) }
        if (matchedEnvRuntime != null) {
            return matchedEnvRuntime.envKey() ?: "ENV"
        }
        val recordUrl = record.baseUrl.trimEnd('/')
        val matchedDeclared =
            mediaServersConfig.servers.firstOrNull { declared ->
                if (!declared.serverType.equals(record.serverType, ignoreCase = true)) return@firstOrNull false
                if (!declared.baseUrl.trimEnd('/').equals(recordUrl, ignoreCase = true)) return@firstOrNull false
                val envRuntime = activeRuntimes[MediaServerRegistry.envRuntimeKey(declared.key)]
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
            runtimes().firstOrNull { runtime ->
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
                val resolvedMid = activeRuntimes[MediaServerRegistry.envRuntimeKey(declared.key)]?.currentMachineId()
                resolvedMid == null || resolvedMid == machineId
            }
        return declaredMatch?.key
    }

    fun isEnvManaged(record: MediaServerRecord): Boolean = envKeyForRecord(record) != null

    fun isRuntimeActiveForRecord(record: MediaServerRecord): Boolean {
        val runtime = runtimeForRecord(record) ?: return false
        return runtime.isConfigured()
    }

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
                runtimes().count { it.isEnvConfigured() }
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
            ?: runtimes().firstOrNull { it.isConfigured() && it.cachedServerIdOrNull() == serverId }

    private fun findRuntimeForRecord(record: MediaServerRecord): ManagedMediaServerRuntime? {
        val direct = runtimeForRecord(record)?.takeIf { it.isConfigured() }
        if (direct != null) return direct
        if (isDynamic) return null
        val sameType = runtimes().filter { it.isConfigured() && it.serverType.equals(record.serverType, ignoreCase = true) }
        return if (sameType.size == 1) sameType.first() else null
    }
}
