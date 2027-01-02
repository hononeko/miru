package app.hononeko.miru.runtime

import app.hononeko.miru.adapter.runtime.ManagedMediaServerRuntime
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueDiscovery
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.requests.CanonicalRequestDiscovery
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import arrow.core.Either
import arrow.core.right
import org.slf4j.LoggerFactory

private val compositeRegistryLogger = LoggerFactory.getLogger("app.hononeko.miru.runtime.CompositeCanonicalSourceRegistries")

/**
 * Composite, non-decrypting, fault-isolated [CanonicalRequestSourceRegistry] combining configured
 * media-server runtimes exposing [app.hononeko.miru.adapter.MediaRequestsCapability] with active
 * [IntegrationRuntime] modules contributing canonical request providers.
 */
class CompositeCanonicalRequestSourceRegistry(
    private val mediaServerRegistry: MediaServerRegistry,
    private val mediaServerRepository: MediaServerRepository,
    private val integrationRuntime: IntegrationRuntime? = null,
) : CanonicalRequestSourceRegistry {
    override suspend fun listSources(): Either<MiruError, List<CanonicalRequestProvider>> {
        val serverProviders = resolveMediaServerProviders()
        val externalProviders =
            integrationRuntime
                ?.canonicalRequestContributions()
                .orEmpty()
                .filterIsInstance<CanonicalExternalSourceContribution.Configured<CanonicalRequestProvider>>()
                .map { it.provider }
        return (serverProviders + externalProviders).right()
    }

    override suspend fun findSource(
        providerType: String,
        instanceId: String,
    ): Either<MiruError, CanonicalRequestProvider?> {
        val normalizedType = providerType.trim()
        val normalizedId = instanceId.trim()
        if (normalizedType.isEmpty() || normalizedId.isEmpty()) return null.right()
        return listSources().map { sources ->
            sources.firstOrNull {
                it.source.providerType.equals(normalizedType, ignoreCase = true) &&
                    it.source.instanceId == normalizedId
            }
        }
    }

    override suspend fun availability(): Either<MiruError, CanonicalSourceAvailability> =
        discover().map { it.availability }

    override suspend fun discover(): Either<MiruError, CanonicalRequestDiscovery> {
        val serverProviders = resolveMediaServerProviders()
        val contributions = integrationRuntime?.canonicalRequestContributions().orEmpty()
        val configuredExternal =
            contributions.filterIsInstance<CanonicalExternalSourceContribution.Configured<CanonicalRequestProvider>>()
        val unconfiguredExternal =
            contributions
                .filterIsInstance<CanonicalExternalSourceContribution.Unconfigured>()
                .map { it.source }
        val providers = serverProviders + configuredExternal.map { it.provider }
        val availability =
            CanonicalSourceAvailability(
                configuredSourceCount = serverProviders.size + configuredExternal.size,
                enabledSourceCount = serverProviders.size + configuredExternal.count { it.enabled },
                unconfiguredEnabledIntegrations = unconfiguredExternal,
            )
        return CanonicalRequestDiscovery(providers = providers, availability = availability).right()
    }

    private suspend fun resolveMediaServerProviders(): List<CanonicalRequestProvider> {
        val serversById = loadServersByIdBestEffort(mediaServerRepository)
        return mediaServerRegistry.runtimes.mapNotNull { runtime ->
            if (!runtime.isConfigured()) return@mapNotNull null
            val capability = runtime.adapter.mediaRequests ?: return@mapNotNull null
            val source = buildMediaServerSourceRef(runtime, serversById) ?: return@mapNotNull null
            capability.bindMediaRequests(source)
        }
    }
}

/**
 * Composite, non-decrypting, fault-isolated [CanonicalIssueSourceRegistry] combining configured
 * media-server runtimes exposing [app.hononeko.miru.adapter.MediaIssuesCapability] with active
 * [IntegrationRuntime] modules contributing canonical issue providers.
 */
class CompositeCanonicalIssueSourceRegistry(
    private val mediaServerRegistry: MediaServerRegistry,
    private val mediaServerRepository: MediaServerRepository,
    private val integrationRuntime: IntegrationRuntime? = null,
) : CanonicalIssueSourceRegistry {
    override suspend fun listSources(): Either<MiruError, List<CanonicalIssueProvider>> {
        val serverProviders = resolveMediaServerProviders()
        val externalProviders =
            integrationRuntime
                ?.canonicalIssueContributions()
                .orEmpty()
                .filterIsInstance<CanonicalExternalSourceContribution.Configured<CanonicalIssueProvider>>()
                .map { it.provider }
        return (serverProviders + externalProviders).right()
    }

    override suspend fun findSource(
        providerType: String,
        instanceId: String,
    ): Either<MiruError, CanonicalIssueProvider?> {
        val normalizedType = providerType.trim()
        val normalizedId = instanceId.trim()
        if (normalizedType.isEmpty() || normalizedId.isEmpty()) return null.right()
        return listSources().map { sources ->
            sources.firstOrNull {
                it.source.providerType.equals(normalizedType, ignoreCase = true) &&
                    it.source.instanceId == normalizedId
            }
        }
    }

    override suspend fun availability(): Either<MiruError, CanonicalSourceAvailability> =
        discover().map { it.availability }

    override suspend fun discover(): Either<MiruError, CanonicalIssueDiscovery> {
        val serverProviders = resolveMediaServerProviders()
        val contributions = integrationRuntime?.canonicalIssueContributions().orEmpty()
        val configuredExternal =
            contributions.filterIsInstance<CanonicalExternalSourceContribution.Configured<CanonicalIssueProvider>>()
        val unconfiguredExternal =
            contributions
                .filterIsInstance<CanonicalExternalSourceContribution.Unconfigured>()
                .map { it.source }
        val providers = serverProviders + configuredExternal.map { it.provider }
        val availability =
            CanonicalSourceAvailability(
                configuredSourceCount = serverProviders.size + configuredExternal.size,
                enabledSourceCount = serverProviders.size + configuredExternal.count { it.enabled },
                unconfiguredEnabledIntegrations = unconfiguredExternal,
            )
        return CanonicalIssueDiscovery(providers = providers, availability = availability).right()
    }

    private suspend fun resolveMediaServerProviders(): List<CanonicalIssueProvider> {
        val serversById = loadServersByIdBestEffort(mediaServerRepository)
        return mediaServerRegistry.runtimes.mapNotNull { runtime ->
            if (!runtime.isConfigured()) return@mapNotNull null
            val capability = runtime.adapter.mediaIssues ?: return@mapNotNull null
            val source = buildMediaServerSourceRef(runtime, serversById) ?: return@mapNotNull null
            capability.bindMediaIssues(source)
        }
    }
}

private suspend fun loadServersByIdBestEffort(
    mediaServerRepository: MediaServerRepository,
): Map<String, MediaServerRecord> =
    mediaServerRepository.findAll().fold(
        ifLeft = { err ->
            compositeRegistryLogger.warn("Failed to load media server records for canonical source metadata: {}", err.message)
            emptyMap()
        },
        ifRight = { records -> records.associateBy { it.id } },
    )

private suspend fun buildMediaServerSourceRef(
    runtime: ManagedMediaServerRuntime,
    serversById: Map<String, MediaServerRecord>,
): CanonicalSourceRef? {
    val serverId =
        runtime.cachedServerIdOrNull()
            ?: runtime.serverIdProvider().getOrNull()
            ?: return null
    val record = serversById[serverId]
    val summary = if (record == null) runtime.currentServerSummary() else null
    val displayName =
        record?.name?.trim()?.takeIf(String::isNotEmpty)
            ?: summary?.name?.trim()?.takeIf(String::isNotEmpty)
            ?: runtime.displayName
    return CanonicalSourceRef(
        providerType = runtime.serverType,
        instanceId = serverId,
        displayName = displayName,
        serverId = serverId,
        externalBaseUrl = record?.externalUrl,
    )
}
