package app.hononeko.miru.service

import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.ReconcileHealthSignal
import app.hononeko.miru.adapter.ServerAuthMethod
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerCredentialsCodec
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.runtime.ManagedMediaServerRuntime
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.ServerDataCounts
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Projects public and admin media server status DTOs from [MediaServerRegistry] runtimes and
 * persisted [MediaServerRecord]s, keeping HTTP/auth DTO projection out of the `adapter/` layer.
 */
class MediaServerStatusService(
    private val mediaServerRegistry: MediaServerRegistry,
    private val mediaServerRepository: MediaServerRepository,
    private val userRepository: UserRepository? = null,
    private val encryptionKey: String? = null,
    private val tautulliCompatEnabled: Boolean = false,
    private val initialProbeWaitMs: Long = DEFAULT_INITIAL_PROBE_WAIT_MS,
    private val liveProbeTimeoutMs: Long = DEFAULT_LIVE_PROBE_TIMEOUT_MS,
    private val probeScope: CoroutineScope? = null,
    private val libraryExclusionRepository: LibraryExclusionRepository? = null,
) : AutoCloseable {
    private data class ProbeHandle(
        val deferred: Deferred<Either<MiruError, ServerIdentity>>,
        val startedNow: Boolean,
    )

    private val effectiveProbeScope: CoroutineScope =
        probeScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("admin-server-health-probe"))
    private val inFlightProbes = ConcurrentHashMap<String, Deferred<Either<MiruError, ServerIdentity>>>()

    override fun close() {
        if (probeScope == null) {
            effectiveProbeScope.cancel()
        }
    }
    suspend fun resolveAllowedServerIdsFor(principal: MiruPrincipal): Either<MiruError, Set<String>?> {
        if (principal.isAdmin()) {
            return Either.Right(null)
        }
        if (principal.linkedMediaUserIds.isEmpty()) {
            return Either.Right(emptySet())
        }
        val repo = userRepository ?: return Either.Right(emptySet())
        return repo.findByIds(principal.linkedMediaUserIds).map { linkedUsers ->
            linkedUsers.map { it.serverId }.toSet()
        }
    }

    suspend fun listPublicServersFor(principal: MiruPrincipal): Either<MiruError, MediaServersListResult> =
        either {
            val allowedServerIds = resolveAllowedServerIdsFor(principal).bind()
            if (allowedServerIds != null && allowedServerIds.isEmpty()) {
                MediaServersListResult(servers = emptyList())
            } else {
                listPublicServers(allowedServerIds = allowedServerIds)
            }
        }

    suspend fun listPublicServers(allowedServerIds: Set<String>? = null): MediaServersListResult {
        val dbServers = mediaServerRepository.findAll().getOrNull().orEmpty()
        val matchedIds = linkedSetOf<String>()
        val summaries = mutableListOf<MediaServerSummary>()

        for (runtime in mediaServerRegistry.runtimes) {
            val matchedRecord =
                mediaServerRegistry.matchRecordForRuntime(runtime, dbServers)
                    ?: runtime.cachedServerIdOrNull()?.let { id -> dbServers.firstOrNull { it.id == id } }
            val resolvedId = runtime.cachedServerIdOrNull() ?: matchedRecord?.id
            if (!runtime.isConfigured() && resolvedId == null) {
                continue
            }
            if (allowedServerIds != null && (resolvedId == null || resolvedId !in allowedServerIds)) {
                continue
            }
            if (resolvedId != null) {
                matchedIds += resolvedId
            }
            val configured = runtime.isConfigured()
            val reachable =
                if (configured) {
                    runtime.lastReconcileHealth()?.reachable
                        ?: (runtime.connectionState() == ConnectionState.Connected)
                } else {
                    false
                }
            val capabilities = mediaServerRegistry.featurePolicy.effectiveCapabilities(runtime.capabilities)
            val effectiveWebsocketEnabled = configured && capabilities.supportsRealtime && runtime.websocketEnabled()
            val effectiveWebsocketState =
                if (configured && capabilities.supportsRealtime) {
                    runtime.connectionState().toStatusLabel()
                } else {
                    "DISCONNECTED"
                }
            summaries +=
                MediaServerSummary(
                    id = resolvedId ?: runtime.runtimeKey,
                    slug = matchedRecord?.slug?.takeIf { it.isNotBlank() } ?: runtime.configuredEnvSlug(),
                    name = matchedRecord?.name ?: runtime.configuredEnvName() ?: runtime.displayName,
                    serverType = runtime.serverType,
                    configured = configured,
                    reachable = reachable,
                    websocketEnabled = effectiveWebsocketEnabled,
                    websocketState = effectiveWebsocketState,
                    externalUrl = matchedRecord?.externalUrl,
                    capabilities = capabilities,
                )
        }

        for (record in dbServers) {
            if (record.id !in matchedIds && (allowedServerIds == null || record.id in allowedServerIds)) {
                summaries +=
                    MediaServerSummary(
                        id = record.id,
                        slug = record.slug.takeIf { it.isNotBlank() },
                        name = record.name,
                        serverType = record.serverType.lowercase(),
                        configured = false,
                        reachable = false,
                        websocketEnabled = false,
                        websocketState = "DISCONNECTED",
                        externalUrl = record.externalUrl,
                        capabilities = resolveCapabilitiesForType(record.serverType),
                    )
            }
        }

        return MediaServersListResult(servers = summaries)
    }

    suspend fun listAdminServers(): AdminServersListResult {
        val dbServers = mediaServerRepository.findAll().getOrNull().orEmpty()
        val dataCounts = mediaServerRepository.countAllServerData().getOrNull().orEmpty()
        val excludedCounts = libraryExclusionRepository?.countByServer()?.getOrNull().orEmpty()
        val runtimes = mediaServerRegistry.runtimes
        val completedProbes = triggerAndAwaitInitialProbes(runtimes)
        val matchedIds = linkedSetOf<String>()
        val items = mutableListOf<AdminServerStatus>()

        for (runtime in runtimes) {
            val matchedRecord =
                mediaServerRegistry.matchRecordForRuntime(runtime, dbServers)
                    ?: runtime.cachedServerIdOrNull()?.let { id -> dbServers.firstOrNull { it.id == id } }
            val resolvedId = runtime.cachedServerIdOrNull() ?: matchedRecord?.id
            if (resolvedId != null) {
                matchedIds += resolvedId
            }
            items +=
                buildRuntimeAdminStatus(
                    runtime = runtime,
                    matchedRecord = matchedRecord,
                    resolvedId = resolvedId,
                    dataCounts = dataCounts,
                    excludedCounts = excludedCounts,
                    healthResult = completedProbes[runtime.runtimeKey],
                )
        }

        for (record in dbServers) {
            if (record.id !in matchedIds) {
                items += buildUnmatchedAdminStatus(record, dataCounts, excludedCounts)
            }
        }

        val activeCount = mediaServerRegistry.activeServerCount(dbServers)
        val availableProviders =
            mediaServerRegistry.registeredProviders().map { provider ->
                MediaServerProviderDescriptor(
                    serverType = provider.serverType,
                    displayName = provider.displayName,
                    category = provider.category,
                    sortOrder = provider.sortOrder,
                    authMethods = provider.supportedAuthMethods.toList(),
                    capabilities = mediaServerRegistry.featurePolicy.effectiveCapabilities(provider.capabilities),
                    supportsSelfLinking = provider.supportsSelfLinking,
                )
            }
        return AdminServersListResult(
            servers = items,
            maxServers = mediaServerRegistry.maxServers,
            activeCount = activeCount,
            encryptionKeyConfigured = CredentialCrypto.isValidKey(encryptionKey),
            availableProviders = availableProviders,
        )
    }

    suspend fun adminServerStatus(serverId: String): AdminServerStatus? {
        val dbServers = mediaServerRepository.findAll().getOrNull().orEmpty()
        val record = dbServers.firstOrNull { it.id == serverId } ?: return null
        val counts = mediaServerRepository.countServerData(serverId).getOrNull() ?: ServerDataCounts()
        val dataCounts = mapOf(serverId to counts)
        val excludedCount = libraryExclusionRepository?.findByServer(serverId)?.getOrNull()?.size ?: 0
        val excludedCounts = mapOf(serverId to excludedCount)
        val matchedRuntime =
            mediaServerRegistry.runtimes.firstOrNull { runtime ->
                val matchedRecord = mediaServerRegistry.matchRecordForRuntime(runtime, dbServers)
                val resolvedId = runtime.cachedServerIdOrNull() ?: matchedRecord?.id
                resolvedId == serverId
            }
        return if (matchedRuntime != null) {
            val completed = triggerAndAwaitInitialProbes(listOf(matchedRuntime))
            buildRuntimeAdminStatus(
                runtime = matchedRuntime,
                matchedRecord = record,
                resolvedId = serverId,
                dataCounts = dataCounts,
                excludedCounts = excludedCounts,
                healthResult = completed[matchedRuntime.runtimeKey],
            )
        } else {
            buildUnmatchedAdminStatus(record, dataCounts, excludedCounts)
        }
    }

    /**
     * Triggers coalesced background live health probes for every configured runtime without blocking
     * the admin endpoint on unreachable servers. Only runtimes with no cached health yet are awaited
     * in parallel for up to [initialProbeWaitMs]; already-probed runtimes return immediately using
     * cached reachability while their background probe refreshes asynchronously and pushes SSE updates.
     */
    private suspend fun triggerAndAwaitInitialProbes(
        runtimes: List<ManagedMediaServerRuntime>,
    ): Map<String, Either<MiruError, ServerIdentity>> {
        val pendingInitial = mutableListOf<Pair<String, Deferred<Either<MiruError, ServerIdentity>>>>()
        for (runtime in runtimes) {
            if (!runtime.isConfigured()) continue
            val hadCachedHealth = runtime.lastReconcileHealth() != null
            val handle = triggerLiveProbe(runtime)
            if (!hadCachedHealth && handle.startedNow) {
                pendingInitial += runtime.runtimeKey to handle.deferred
            }
        }
        if (pendingInitial.isEmpty() || initialProbeWaitMs <= 0L) {
            return emptyMap()
        }
        val completed = ConcurrentHashMap<String, Either<MiruError, ServerIdentity>>()
        withTimeoutOrNull(initialProbeWaitMs) {
            coroutineScope {
                pendingInitial
                    .map { (key, deferred) ->
                        async {
                            Either.catch { deferred.await() }.onRight { outcome ->
                                completed[key] = outcome
                            }
                        }
                    }.awaitAll()
            }
        }
        return completed
    }

    private fun triggerLiveProbe(runtime: ManagedMediaServerRuntime): ProbeHandle {
        val key = runtime.runtimeKey
        val existing = inFlightProbes[key]
        if (existing != null && existing.isActive) {
            return ProbeHandle(deferred = existing, startedNow = false)
        }
        val fresh = CompletableDeferred<Either<MiruError, ServerIdentity>>()
        val raced = inFlightProbes.putIfAbsent(key, fresh)
        if (raced != null && raced.isActive) {
            return ProbeHandle(deferred = raced, startedNow = false)
        }
        if (raced != null) {
            inFlightProbes[key] = fresh
        }
        effectiveProbeScope.launch {
            try {
                val outcome =
                    Either
                        .catch {
                            withTimeoutOrNull(liveProbeTimeoutMs) {
                                runtime.adapter.checkHealth()
                            } ?: Either.Left(
                                MiruError.UpstreamUnavailable(
                                    provider = runtime.serverType,
                                    message = "${runtime.displayName} health check timed out",
                                ),
                            )
                        }.fold(
                            ifLeft = { ex ->
                                Either.Left(
                                    MiruError.UpstreamUnavailable(
                                        provider = runtime.serverType,
                                        message =
                                            "${runtime.displayName} health check failed: ${ex.message ?: ex::class.simpleName}",
                                    ),
                                )
                            },
                            ifRight = { it },
                        )
                if (runtime.isConfigured()) {
                    runtime.recordHealthCheck(outcome)
                }
                inFlightProbes.remove(key, fresh)
                fresh.complete(outcome)
            } finally {
                inFlightProbes.remove(key, fresh)
                if (!fresh.isCompleted) {
                    fresh.cancel()
                }
            }
        }
        return ProbeHandle(deferred = fresh, startedNow = true)
    }

    private fun buildRuntimeAdminStatus(
        runtime: ManagedMediaServerRuntime,
        matchedRecord: MediaServerRecord?,
        resolvedId: String?,
        dataCounts: Map<String, ServerDataCounts>,
        excludedCounts: Map<String, Int>,
        healthResult: Either<MiruError, ServerIdentity>?,
    ): AdminServerStatus {
        val capabilities = runtime.capabilities
        val configured = runtime.isConfigured()
        val credentialSource = resolveCredentialSource(runtime, matchedRecord)
        val baseUrl = runtime.currentBaseUrl() ?: matchedRecord?.baseUrl
        val machineId = runtime.currentMachineId() ?: matchedRecord?.machineId
        val lastHealth = runtime.lastReconcileHealth()
        val wsState =
            if (configured && capabilities.supportsRealtime) {
                runtime.connectionState()
            } else {
                ConnectionState.Disconnected
            }

        val reachable =
            when {
                !configured -> false
                healthResult != null -> healthResult.isRight()
                lastHealth != null -> lastHealth.reachable
                else -> wsState == ConnectionState.Connected
            }
        val statusMessage =
            resolveRuntimeStatusMessage(
                configured = configured,
                displayName = runtime.displayName,
                matchedRecord = matchedRecord,
                healthResult = healthResult,
                lastHealth = lastHealth,
                wsState = wsState,
            )
        val serverName = resolveRuntimeServerName(runtime, matchedRecord, healthResult)
        val envKey = resolveRuntimeEnvKey(runtime, matchedRecord)
        val envManaged = isRuntimeEnvManaged(runtime, matchedRecord, credentialSource)
        val hasStoredToken = matchedRecord != null && !matchedRecord.encryptedToken.isNullOrBlank()
        val canDisconnect = matchedRecord != null && !envManaged && (configured || hasStoredToken)
        val canRemove = matchedRecord != null && !envManaged && !configured && !hasStoredToken

        val resolvedSlug = matchedRecord?.slug?.takeIf { it.isNotBlank() } ?: runtime.configuredEnvSlug()
        val (resolvedVersion, resolvedPlatform) =
            resolveIdentityVersionAndPlatform(healthResult?.getOrNull() ?: runtime.lastServerIdentity())
        val (authMethod, authUsername) = resolveRuntimeAuthFields(runtime, matchedRecord, configured, hasStoredToken)
        val (supportsSelfLinking, effectiveAllowSelfLinking) = resolveRuntimeSelfLinking(runtime, matchedRecord)
        return AdminServerStatus(
            id = resolvedId,
            slug = resolvedSlug,
            name = serverName,
            serverType = runtime.serverType,
            configured = configured,
            credentialSource = credentialSource,
            authMethod = authMethod,
            authUsername = authUsername,
            envManaged = envManaged,
            envKey = envKey,
            machineId = machineId,
            baseUrl = baseUrl,
            externalUrl = matchedRecord?.externalUrl,
            pollIntervalSeconds = if (configured) runtime.pollIntervalSeconds() else matchedRecord?.pollIntervalSeconds,
            reachable = reachable,
            websocketEnabled = configured && capabilities.supportsRealtime && runtime.websocketEnabled(),
            websocketState = wsState.toStatusLabel(),
            statusMessage = statusMessage,
            lastCheckedAtMs = lastHealth?.timestampMs,
            canDisconnect = canDisconnect,
            canRemove = canRemove,
            dataSummary = resolvedId?.let { (dataCounts[it] ?: ServerDataCounts()).toSummaryDto() },
            tautulliBasePath = resolveTautulliBasePath(runtime.serverType, resolvedSlug, resolvedId),
            capabilities = capabilities,
            excludedLibraryCount = resolvedId?.let { excludedCounts[it] } ?: 0,
            version = resolvedVersion,
            platform = resolvedPlatform,
            allowSelfLinking = effectiveAllowSelfLinking,
            supportsSelfLinking = supportsSelfLinking,
        )
    }

    private fun resolveRuntimeEnvKey(
        runtime: ManagedMediaServerRuntime,
        matchedRecord: MediaServerRecord?,
    ): String? =
        runtime.envKey()
            ?: matchedRecord?.let { mediaServerRegistry.envKeyForRecord(it) }?.takeUnless { it == "ENV" }

    private fun isRuntimeEnvManaged(
        runtime: ManagedMediaServerRuntime,
        matchedRecord: MediaServerRecord?,
        credentialSource: CredentialSource,
    ): Boolean =
        runtime.isEnvConfigured() ||
            (matchedRecord != null && mediaServerRegistry.isEnvManaged(matchedRecord)) ||
            credentialSource == CredentialSource.ENV_OVERRIDE

    private fun resolveRuntimeSelfLinking(
        runtime: ManagedMediaServerRuntime,
        matchedRecord: MediaServerRecord?,
    ): Pair<Boolean, Boolean> {
        val supports =
            runtime.provider?.supportsSelfLinking ?: MediaServerProviderCatalog.supportsSelfLinking(runtime.serverType)
        val allow = runtime.configuredEnvAllowSelfLinking() ?: matchedRecord?.allowSelfLinking ?: false
        return supports to allow
    }

    private fun resolveRuntimeStatusMessage(
        configured: Boolean,
        displayName: String,
        matchedRecord: MediaServerRecord?,
        healthResult: Either<MiruError, ServerIdentity>?,
        lastHealth: ReconcileHealthSignal?,
        wsState: ConnectionState,
    ): String? =
        when {
            !configured -> unconfiguredStatusMessage(displayName, matchedRecord)
            healthResult is Either.Left -> healthResult.value.message
            lastHealth != null && !lastHealth.reachable -> lastHealth.errorMessage
            lastHealth == null && healthResult == null && wsState != ConnectionState.Connected ->
                CHECKING_CONNECTIVITY_MESSAGE
            else -> null
        }

    private fun resolveRuntimeServerName(
        runtime: ManagedMediaServerRuntime,
        matchedRecord: MediaServerRecord?,
        healthResult: Either<MiruError, app.hononeko.miru.adapter.ServerIdentity>?,
    ): String =
        matchedRecord?.name?.takeIf { it.isNotBlank() }
            ?: runtime.configuredEnvName()?.takeIf { it.isNotBlank() }
            ?: healthResult?.getOrNull()?.friendlyName?.takeIf { it.isNotBlank() }
            ?: runtime.displayName

    private fun buildUnmatchedAdminStatus(
        record: MediaServerRecord,
        dataCounts: Map<String, ServerDataCounts>,
        excludedCounts: Map<String, Int>,
    ): AdminServerStatus {
        val rawEnvKey = mediaServerRegistry.envKeyForRecord(record)
        val envManaged = rawEnvKey != null
        val envKey = rawEnvKey?.takeUnless { it == "ENV" }
        val hasStoredToken = !record.encryptedToken.isNullOrBlank()
        val resolvedSlug = record.slug.takeIf { it.isNotBlank() }
        val disabledFeature = mediaServerRegistry.disabledFeatureForType(record.serverType)
        val statusMessage =
            if (disabledFeature != null) {
                val envFlag = disabledFeature.envVar ?: disabledFeature.name
                "${disabledFeature.displayName} is disabled ($envFlag=false). Server record and history are preserved."
            } else {
                "Historical or unconfigured server record"
            }
        val storedCredentials = decodeStoredCredentials(record)
        val authMethod = storedCredentials?.authMethod?.name ?: if (hasStoredToken) ServerAuthMethod.TOKEN.name else null
        val supportsSelfLinking =
            mediaServerRegistry.providerForType(record.serverType)?.supportsSelfLinking
                ?: MediaServerProviderCatalog.supportsSelfLinking(record.serverType)
        val declaredEnvAllowSelfLinking =
            if (envManaged && envKey != null) {
                mediaServerRegistry.declaredServers.firstOrNull { it.key.equals(envKey, ignoreCase = true) }?.allowSelfLinking
            } else {
                null
            }
        return AdminServerStatus(
            id = record.id,
            slug = resolvedSlug,
            name = record.name,
            serverType = record.serverType.lowercase(),
            configured = false,
            credentialSource =
                when {
                    envManaged -> CredentialSource.ENV_OVERRIDE
                    hasStoredToken -> CredentialSource.STORED_ENCRYPTED
                    else -> CredentialSource.NOT_CONFIGURED
                },
            authMethod = authMethod,
            authUsername = storedCredentials?.usernameOrNull(),
            envManaged = envManaged,
            envKey = envKey,
            machineId = record.machineId,
            baseUrl = record.baseUrl,
            externalUrl = record.externalUrl,
            pollIntervalSeconds = record.pollIntervalSeconds,
            reachable = false,
            websocketEnabled = false,
            websocketState = "DISCONNECTED",
            statusMessage = statusMessage,
            canDisconnect = !envManaged && hasStoredToken,
            canRemove = !envManaged && !hasStoredToken,
            dataSummary = (dataCounts[record.id] ?: ServerDataCounts()).toSummaryDto(),
            tautulliBasePath = resolveTautulliBasePath(record.serverType, resolvedSlug, record.id),
            capabilities = resolveCapabilitiesForType(record.serverType),
            excludedLibraryCount = excludedCounts[record.id] ?: 0,
            allowSelfLinking = declaredEnvAllowSelfLinking ?: record.allowSelfLinking,
            supportsSelfLinking = supportsSelfLinking,
        )
    }

    private fun resolveCapabilitiesForType(serverType: String): MediaServerCapabilities {
        val raw =
            mediaServerRegistry.providerForType(serverType)?.capabilities
                ?: if (MediaServerProviderCatalog.isKnownServerType(serverType)) {
                    MediaServerProviderCatalog.fallbackCapabilitiesFor(serverType)
                } else {
                    MediaServerCapabilities.FULL
                }
        return mediaServerRegistry.featurePolicy.effectiveCapabilities(raw)
    }

    private fun resolveTautulliBasePath(
        serverType: String,
        slug: String?,
        resolvedId: String?,
    ): String? {
        if (!tautulliCompatEnabled) return null
        val supportsTautulli =
            mediaServerRegistry.providerForType(serverType)?.supportsTautulliCompat
                ?: MediaServerProviderCatalog.supportsTautulliCompat(serverType)
        if (!supportsTautulli) return null
        val ref = slug?.takeIf { it.isNotBlank() } ?: resolvedId?.takeIf { it.isNotBlank() } ?: return null
        return "/tautulli/$ref"
    }

    private fun ServerDataCounts.toSummaryDto(): ServerDataSummary =
        ServerDataSummary(plays = plays, users = users, libraries = libraries)

    private fun resolveCredentialSource(
        runtime: ManagedMediaServerRuntime,
        matchedRecord: MediaServerRecord?,
    ): CredentialSource =
        when {
            runtime.isEnvConfigured() -> CredentialSource.ENV_OVERRIDE
            runtime.isConfigured() -> runtime.currentCredentialSource()
            matchedRecord != null && !matchedRecord.encryptedToken.isNullOrBlank() -> CredentialSource.STORED_ENCRYPTED
            else -> runtime.currentCredentialSource()
        }

    private fun unconfiguredStatusMessage(
        displayName: String,
        matchedRecord: MediaServerRecord?,
    ): String =
        when {
            matchedRecord != null && !matchedRecord.encryptedToken.isNullOrBlank() -> "$displayName adapter is not active"
            matchedRecord != null -> "Disconnected — playback history, users, and libraries are kept"
            else -> "No $displayName server configured"
        }

    private fun resolveRuntimeAuthFields(
        runtime: ManagedMediaServerRuntime,
        matchedRecord: MediaServerRecord?,
        configured: Boolean,
        hasStoredToken: Boolean,
    ): Pair<String?, String?> {
        val runtimeMethod = runtime.currentAuthMethod()
        if (runtimeMethod != null) {
            return runtimeMethod.name to runtime.currentAuthUsername()
        }
        val storedCredentials = decodeStoredCredentials(matchedRecord)
        if (storedCredentials != null) {
            return storedCredentials.authMethod.name to storedCredentials.usernameOrNull()
        }
        val authMethod = if (configured || hasStoredToken) ServerAuthMethod.TOKEN.name else null
        return authMethod to null
    }

    private fun decodeStoredCredentials(record: MediaServerRecord?): ServerCredentials? {
        val encrypted = record?.encryptedToken?.takeIf { it.isNotBlank() } ?: return null
        if (!CredentialCrypto.isValidKey(encryptionKey)) {
            return null
        }
        val decrypted =
            CredentialCrypto
                .decrypt(
                    encrypted = encrypted,
                    encryptionKey = encryptionKey,
                    purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                    recordId = record.machineId,
                ).getOrNull()
                ?: return null
        return ServerCredentialsCodec.decode(decrypted).getOrNull()
    }

    private fun resolveIdentityVersionAndPlatform(identity: ServerIdentity?): Pair<String?, String?> {
        val version =
            identity?.version
                ?.trim()
                ?.takeIf { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
        val platform = identity?.platform?.trim()?.takeIf { it.isNotEmpty() }
        return version to platform
    }

    private fun ConnectionState.toStatusLabel(): String =
        when (this) {
            ConnectionState.Connected -> "CONNECTED"
            is ConnectionState.Connecting -> "CONNECTING"
            is ConnectionState.Backoff -> "BACKOFF"
            ConnectionState.Disconnected -> "DISCONNECTED"
            ConnectionState.Stopped -> "STOPPED"
        }

    companion object {
        const val DEFAULT_INITIAL_PROBE_WAIT_MS = 250L
        const val DEFAULT_LIVE_PROBE_TIMEOUT_MS = 5_000L
        private const val CHECKING_CONNECTIVITY_MESSAGE = "Checking connectivity…"
    }
}
