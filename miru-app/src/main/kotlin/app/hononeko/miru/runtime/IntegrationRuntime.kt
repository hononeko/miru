package app.hononeko.miru.runtime

import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.service.ExternalIntegrationService

/**
 * External integrations runtime bundle owning [ExternalIntegrationService], outbound probe rate
 * limiting, and lifecycle/invalidation/close hooks for enabled external API integrations (ADR-003).
 *
 * When all external integration feature flags are disabled (the default), zero outbound clients,
 * leader-gated workers, or closeables are instantiated.
 */
internal class IntegrationRuntime(
    val enabledFeatures: Set<MiruFeature>,
    val externalIntegrationService: ExternalIntegrationService,
    val httpEngine: SharedMediaServerHttpEngine,
    val probeRateLimiter: AdminProbeRateLimiter,
    override val leaderLifecycles: List<LeaderManagedLifecycle> = emptyList(),
    override val cacheInvalidatables: List<CacheInvalidatable> = emptyList(),
    override val closeables: List<AutoCloseable> = emptyList(),
) : RuntimeBundle {
    override val name: String = "integration"

    val seerrEnabled: Boolean
        get() = MiruFeature.SEERR_INTEGRATION in enabledFeatures
}

internal fun createIntegrationRuntime(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
    mediaServerHttpEngine: SharedMediaServerHttpEngine,
): IntegrationRuntime =
    createIntegrationRuntime(
        appConfig = appConfig,
        externalIntegrationRepository = persistenceRuntime.externalIntegrationRepository,
        mediaServerHttpEngine = mediaServerHttpEngine,
    )

internal fun createIntegrationRuntime(
    appConfig: AppConfig,
    externalIntegrationRepository: ExternalIntegrationRepository,
    mediaServerHttpEngine: SharedMediaServerHttpEngine,
): IntegrationRuntime {
    val externalIntegrationService =
        ExternalIntegrationService(
            repository = externalIntegrationRepository,
            encryptionKey = appConfig.security.encryptionKey,
        )
    return IntegrationRuntime(
        enabledFeatures = appConfig.enabledFeatures(),
        externalIntegrationService = externalIntegrationService,
        httpEngine = mediaServerHttpEngine,
        probeRateLimiter = AdminProbeRateLimiter(),
    )
}
