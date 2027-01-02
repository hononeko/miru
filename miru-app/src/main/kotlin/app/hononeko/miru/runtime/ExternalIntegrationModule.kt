package app.hononeko.miru.runtime

import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.canonical.CanonicalUnconfiguredSource
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.integration.ExternalIntegrationConfigSpec
import app.hononeko.miru.integration.IntegrationType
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
import app.hononeko.miru.service.SeerrInboundWebhookService
import app.hononeko.miru.access.MediaSectionAccessChecker
import io.ktor.server.routing.Route

/**
 * Repository collaborators exposed to [ExternalIntegrationModule] implementations during activation.
 */
data class ExternalIntegrationRepositories(
    val externalIntegrationRepository: ExternalIntegrationRepository,
    val mediaRequestRepository: MediaRequestRepository? = null,
    val reportedIssueRepository: ReportedIssueRepository? = null,
    val inboundWebhookRepository: InboundWebhookRepository? = null,
    val libraryRepository: LibraryRepository? = null,
    val mediaServerRepository: MediaServerRepository? = null,
    val userRepository: UserRepository? = null,
    val authAccountRepository: AuthAccountRepository? = null,
)

/**
 * Shared activation context passed to every enabled [ExternalIntegrationModule].
 */
data class ExternalIntegrationModuleContext(
    val appConfig: AppConfig,
    val externalIntegrationService: ExternalIntegrationService,
    val repositories: ExternalIntegrationRepositories,
    val mediaServerHttpEngine: SharedMediaServerHttpEngine,
    val probeRateLimiter: AdminProbeRateLimiter,
    val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    val statsCache: StatsResultCache? = null,
    val sectionAccessCheckerProvider: () -> MediaSectionAccessChecker? = { null },
    val onCacheInvalidated: () -> Unit = {},
    val onRequestSourceActivated: () -> Unit = {},
    val onIssueSourceActivated: () -> Unit = {},
    val seerrInboundWebhookServiceProvider: () -> SeerrInboundWebhookService? = { null },
)

/**
 * Non-secret contribution returned by an [ActivatedExternalIntegration] to Miru's composite
 * canonical request/issue source registries.
 */
sealed interface CanonicalExternalSourceContribution<out P> {
    data class Configured<P>(
        val provider: P,
        val enabled: Boolean,
    ) : CanonicalExternalSourceContribution<P>

    data class Unconfigured(
        val source: CanonicalUnconfiguredSource,
    ) : CanonicalExternalSourceContribution<Nothing>
}

/**
 * Active runtime handle returned by an enabled [ExternalIntegrationModule].
 */
interface ActivatedExternalIntegration {
    val type: IntegrationType

    val scheduledJobs: List<ScheduledJobDefinition>
        get() = emptyList()

    val leaderLifecycles: List<LeaderManagedLifecycle>
        get() = emptyList()

    val cacheInvalidatables: List<CacheInvalidatable>
        get() = emptyList()

    val closeables: List<AutoCloseable>
        get() = emptyList()

    /**
     * Returns configured canonical request providers (constructed without decrypting secrets) or
     * unconfigured integration hints when this module's feature flag is enabled.
     */
    suspend fun canonicalRequestSources(): List<CanonicalExternalSourceContribution<CanonicalRequestProvider>> = emptyList()

    /**
     * Returns configured canonical issue providers (constructed without decrypting secrets) or
     * unconfigured integration hints when this module's feature flag is enabled.
     */
    suspend fun canonicalIssueSources(): List<CanonicalExternalSourceContribution<CanonicalIssueProvider>> = emptyList()

    fun registerRoutes(
        route: Route,
        leadershipState: LeadershipState,
    )
}

/**
 * Extensible plugin contract for optional non-media-server external API integrations (ADR-003).
 *
 * Adding a new external integration requires implementing this interface and registering it in
 * [builtInExternalIntegrationModules], with zero branching in [IntegrationRuntime].
 */
interface ExternalIntegrationModule {
    val configSpec: ExternalIntegrationConfigSpec

    val type: IntegrationType
        get() = configSpec.type

    val requiredFeature: MiruFeature
        get() = configSpec.requiredFeature

    fun activate(context: ExternalIntegrationModuleContext): ActivatedExternalIntegration

    /**
     * Mounts feature-gated routes when [requiredFeature] is disabled so callers still receive
     * auth/RBAC checks followed by consistent RFC 7807 `409 Conflict` Problem Details.
     */
    fun registerDisabledRoutes(
        route: Route,
        leadershipState: LeadershipState,
        probeRateLimiter: AdminProbeRateLimiter,
    )
}

fun builtInExternalIntegrationModules(): List<ExternalIntegrationModule> =
    listOf(
        SeerrIntegrationModule,
    )
