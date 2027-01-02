package app.hononeko.miru.runtime

import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.MediaRequestClientPort
import app.hononeko.miru.integration.SeerrWebhookSettingsPort
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.InboundWebhookRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.ReportedIssueRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.service.ExternalIntegrationService
import app.hononeko.miru.access.MediaSectionAccessChecker
import app.hononeko.miru.service.SeerrInboundWebhookService
import app.hononeko.miru.service.SeerrIntegrationService
import io.ktor.server.routing.Route

/**
 * External integrations runtime bundle owning [ExternalIntegrationService], the shared outbound
 * probe rate limiter, and feature-gated [ExternalIntegrationModule] activations (ADR-003).
 *
 * When all external integration feature flags are disabled (the default), zero outbound clients,
 * scheduled jobs, leader-gated workers, or closeables are instantiated.
 */
class IntegrationRuntime(
    val enabledFeatures: Set<MiruFeature>,
    val externalIntegrationService: ExternalIntegrationService,
    val httpEngine: SharedMediaServerHttpEngine,
    val probeRateLimiter: AdminProbeRateLimiter,
    val modules: List<ExternalIntegrationModule> = builtInExternalIntegrationModules(),
    val activeIntegrations: Map<IntegrationType, ActivatedExternalIntegration> = emptyMap(),
) : RuntimeBundle {
    override val name: String = "integration"

    val scheduledJobs: List<ScheduledJobDefinition>
        get() = activeIntegrations.values.flatMap { it.scheduledJobs }

    override val leaderLifecycles: List<LeaderManagedLifecycle>
        get() = activeIntegrations.values.flatMap { it.leaderLifecycles }

    override val cacheInvalidatables: List<CacheInvalidatable>
        get() = activeIntegrations.values.flatMap { it.cacheInvalidatables }

    override val closeables: List<AutoCloseable>
        get() = activeIntegrations.values.flatMap { it.closeables }

    fun isEnabled(type: IntegrationType): Boolean = type in activeIntegrations

    inline fun <reified T : ActivatedExternalIntegration> activeOf(type: IntegrationType): T? =
        activeIntegrations[type] as? T

    private val seerr: SeerrActivatedIntegration?
        get() = activeOf<SeerrActivatedIntegration>(IntegrationType.SEERR)

    val seerrEnabled: Boolean
        get() = isEnabled(IntegrationType.SEERR)

    val seerrClient: MediaRequestClientPort?
        get() = seerr?.seerrClient

    val seerrWebhookSettingsPort: SeerrWebhookSettingsPort?
        get() = seerr?.seerrWebhookSettingsPort

    val seerrIntegrationService: SeerrIntegrationService?
        get() = seerr?.seerrIntegrationService

    suspend fun canonicalRequestContributions(): List<CanonicalExternalSourceContribution<CanonicalRequestProvider>> =
        activeIntegrations.values.flatMap { it.canonicalRequestSources() }

    suspend fun canonicalIssueContributions(): List<CanonicalExternalSourceContribution<CanonicalIssueProvider>> =
        activeIntegrations.values.flatMap { it.canonicalIssueSources() }

    fun registerRoutes(
        route: Route,
        leadershipState: LeadershipState,
    ) {
        for (module in modules) {
            val active = activeIntegrations[module.type]
            if (active != null) {
                active.registerRoutes(route, leadershipState)
            } else {
                module.registerDisabledRoutes(route, leadershipState, probeRateLimiter)
            }
        }
    }
}

@Suppress("LongParameterList")
internal fun createIntegrationRuntime(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
    mediaServerHttpEngine: SharedMediaServerHttpEngine,
    probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    statsCache: StatsResultCache? = null,
    sectionAccessChecker: MediaSectionAccessChecker? = null,
    sectionAccessCheckerProvider: () -> MediaSectionAccessChecker? = { sectionAccessChecker },
    onCacheInvalidated: () -> Unit = {},
    onRequestSourceActivated: () -> Unit = {},
    onIssueSourceActivated: () -> Unit = {},
    seerrInboundWebhookServiceProvider: () -> SeerrInboundWebhookService? = { null },
    modules: List<ExternalIntegrationModule> = builtInExternalIntegrationModules(),
): IntegrationRuntime =
    createIntegrationRuntime(
        appConfig = appConfig,
        externalIntegrationRepository = persistenceRuntime.externalIntegrationRepository,
        mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
        reportedIssueRepository = persistenceRuntime.reportedIssueRepository,
        inboundWebhookRepository = persistenceRuntime.inboundWebhookRepository,
        libraryRepository = persistenceRuntime.libraryRepository,
        mediaServerRepository = persistenceRuntime.mediaServerRepository,
        userRepository = persistenceRuntime.userRepository,
        authAccountRepository = persistenceRuntime.accountRepository,
        transactionRunner = persistenceRuntime.transactionRunner,
        mediaServerHttpEngine = mediaServerHttpEngine,
        probeRateLimiter = probeRateLimiter,
        statsCache = statsCache,
        sectionAccessCheckerProvider = sectionAccessCheckerProvider,
        onCacheInvalidated = onCacheInvalidated,
        onRequestSourceActivated = onRequestSourceActivated,
        onIssueSourceActivated = onIssueSourceActivated,
        seerrInboundWebhookServiceProvider = seerrInboundWebhookServiceProvider,
        modules = modules,
    )

@Suppress("LongParameterList")
internal fun createIntegrationRuntime(
    appConfig: AppConfig,
    externalIntegrationRepository: ExternalIntegrationRepository,
    mediaServerHttpEngine: SharedMediaServerHttpEngine,
    mediaRequestRepository: MediaRequestRepository? = null,
    reportedIssueRepository: ReportedIssueRepository? = null,
    inboundWebhookRepository: InboundWebhookRepository? = null,
    libraryRepository: LibraryRepository? = null,
    mediaServerRepository: MediaServerRepository? = null,
    userRepository: UserRepository? = null,
    authAccountRepository: AuthAccountRepository? = null,
    transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    statsCache: StatsResultCache? = null,
    sectionAccessCheckerProvider: () -> MediaSectionAccessChecker? = { null },
    onCacheInvalidated: () -> Unit = {},
    onRequestSourceActivated: () -> Unit = {},
    onIssueSourceActivated: () -> Unit = {},
    seerrInboundWebhookServiceProvider: () -> SeerrInboundWebhookService? = { null },
    modules: List<ExternalIntegrationModule> = builtInExternalIntegrationModules(),
): IntegrationRuntime {
    val enabledFeatures = appConfig.enabledFeatures()
    val configSpecs = modules.associate { it.type to it.configSpec }
    val externalIntegrationService =
        ExternalIntegrationService(
            repository = externalIntegrationRepository,
            encryptionKey = appConfig.security.encryptionKey,
            configSpecs = configSpecs,
            declaredIntegrations = appConfig.integrations.declaredIntegrations(),
        )
    val context =
        ExternalIntegrationModuleContext(
            appConfig = appConfig,
            externalIntegrationService = externalIntegrationService,
            repositories =
                ExternalIntegrationRepositories(
                    externalIntegrationRepository = externalIntegrationRepository,
                    mediaRequestRepository = mediaRequestRepository,
                    reportedIssueRepository = reportedIssueRepository,
                    inboundWebhookRepository = inboundWebhookRepository,
                    libraryRepository = libraryRepository,
                    mediaServerRepository = mediaServerRepository,
                    userRepository = userRepository,
                    authAccountRepository = authAccountRepository,
                ),
            mediaServerHttpEngine = mediaServerHttpEngine,
            probeRateLimiter = probeRateLimiter,
            transactionRunner = transactionRunner,
            statsCache = statsCache,
            sectionAccessCheckerProvider = sectionAccessCheckerProvider,
            onCacheInvalidated = onCacheInvalidated,
            onRequestSourceActivated = onRequestSourceActivated,
            onIssueSourceActivated = onIssueSourceActivated,
            seerrInboundWebhookServiceProvider = seerrInboundWebhookServiceProvider,
        )

    val activeIntegrations = linkedMapOf<IntegrationType, ActivatedExternalIntegration>()
    for (module in modules) {
        if (module.requiredFeature in enabledFeatures) {
            activeIntegrations[module.type] = module.activate(context)
        }
    }

    return IntegrationRuntime(
        enabledFeatures = enabledFeatures,
        externalIntegrationService = externalIntegrationService,
        httpEngine = mediaServerHttpEngine,
        probeRateLimiter = probeRateLimiter,
        modules = modules,
        activeIntegrations = activeIntegrations.toMap(),
    )
}
