package app.hononeko.miru.runtime

import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.canonical.CanonicalUnconfiguredSource
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.seerrAdminIntegrationRoutes
import app.hononeko.miru.integration.ExternalIntegrationConfigSpec
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.MediaRequestClientPort
import app.hononeko.miru.integration.SeerrConfigJson
import app.hononeko.miru.integration.SeerrConfigSpec
import app.hononeko.miru.integration.SeerrWebhookSettingsPort
import app.hononeko.miru.integration.seerr.KtorSeerrClient
import app.hononeko.miru.integration.seerr.SeerrCanonicalIssueProvider
import app.hononeko.miru.integration.seerr.SeerrCanonicalRequestProvider
import app.hononeko.miru.integration.seerr.SeerrResolvedCredentials
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.service.ExternalIntegrationService
import app.hononeko.miru.service.SeerrInboundWebhookService
import app.hononeko.miru.service.SeerrIntegrationService
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.server.routing.Route
import org.slf4j.LoggerFactory

private val seerrModuleLogger = LoggerFactory.getLogger("app.hononeko.miru.runtime.SeerrIntegrationModule")

class SeerrActivatedIntegration(
    val seerrClient: MediaRequestClientPort,
    val seerrIntegrationService: SeerrIntegrationService?,
    private val probeRateLimiter: AdminProbeRateLimiter,
    private val externalIntegrationService: ExternalIntegrationService? = null,
    private val concreteSeerrClient: KtorSeerrClient? = seerrClient as? KtorSeerrClient,
    private val allowTriageByConfig: Boolean = true,
    private val mediaRequestsEnabledByConfig: Boolean = true,
    private val reportedIssuesEnabledByConfig: Boolean = true,
    val seerrWebhookSettingsPort: SeerrWebhookSettingsPort? = concreteSeerrClient,
    private val seerrInboundWebhookServiceProvider: () -> SeerrInboundWebhookService? = { null },
) : ActivatedExternalIntegration {
    override val type: IntegrationType = IntegrationType.SEERR

    override val scheduledJobs: List<ScheduledJobDefinition> = emptyList()

    override suspend fun canonicalRequestSources(): List<CanonicalExternalSourceContribution<CanonicalRequestProvider>> {
        if (!mediaRequestsEnabledByConfig) return emptyList()
        val service = externalIntegrationService ?: return emptyList()
        val client = concreteSeerrClient ?: return emptyList()
        return resolveCanonicalContribution(
            service = service,
            isFeatureEnabled = { settings -> settings.requestsEnabled },
        ) { source, requestsEnabled ->
            SeerrCanonicalRequestProvider(
                source = source,
                enabled = requestsEnabled,
                credentialsResolver = { resolveSeerrCredentials(service) },
                client = client,
                allowTriage = allowTriageByConfig,
            )
        }
    }

    override suspend fun canonicalIssueSources(): List<CanonicalExternalSourceContribution<CanonicalIssueProvider>> {
        if (!reportedIssuesEnabledByConfig) return emptyList()
        val service = externalIntegrationService ?: return emptyList()
        val client = concreteSeerrClient ?: return emptyList()
        return resolveCanonicalContribution(
            service = service,
            isFeatureEnabled = { settings -> settings.issuesEnabled },
        ) { source, issuesEnabled ->
            SeerrCanonicalIssueProvider(
                source = source,
                enabled = issuesEnabled,
                credentialsResolver = { resolveSeerrCredentials(service) },
                client = client,
            )
        }
    }

    private suspend fun <P> resolveCanonicalContribution(
        service: ExternalIntegrationService,
        isFeatureEnabled: (app.hononeko.miru.integration.SeerrConfigSettings) -> Boolean,
        buildProvider: (source: CanonicalSourceRef, featureEnabled: Boolean) -> P,
    ): List<CanonicalExternalSourceContribution<P>> {
        val summary =
            service.get(IntegrationType.SEERR).fold(
                ifLeft = { err ->
                    seerrModuleLogger.warn("Failed to inspect Seerr integration config for canonical discovery: {}", err.message)
                    return emptyList()
                },
                ifRight = { it },
            )
                ?: return listOf(
                    CanonicalExternalSourceContribution.Unconfigured(
                        CanonicalUnconfiguredSource(
                            providerType = IntegrationType.SEERR.wireValue,
                            displayName = IntegrationType.SEERR.displayName,
                        ),
                    ),
                )

        val settings = SeerrConfigJson.parse(summary.configJson, recordEnabled = summary.enabled)
        val featureEnabled = summary.enabled && isFeatureEnabled(settings)
        val source =
            CanonicalSourceRef(
                providerType = IntegrationType.SEERR.wireValue,
                instanceId = summary.id,
                displayName = IntegrationType.SEERR.displayName,
                serverId = null,
                externalBaseUrl = settings.externalUrl,
            )
        return listOf(
            CanonicalExternalSourceContribution.Configured(
                provider = buildProvider(source, featureEnabled),
                enabled = featureEnabled,
            ),
        )
    }

    private suspend fun resolveSeerrCredentials(
        service: ExternalIntegrationService,
    ): Either<MiruError, SeerrResolvedCredentials> =
        either {
            val resolved =
                service.resolve(IntegrationType.SEERR, requireEnabled = true).bind()
                    ?: raise(MiruError.NotFound("External integration", IntegrationType.SEERR.wireValue))
            val apiKey =
                resolved.secret?.takeIf { it.isNotBlank() }
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Seerr API key is missing",
                            fieldErrors = mapOf("apiKey" to "is required"),
                        ),
                    )
            SeerrResolvedCredentials(baseUrl = resolved.baseUrl, apiKey = apiKey)
        }

    override fun registerRoutes(
        route: Route,
        leadershipState: LeadershipState,
    ) {
        route.seerrAdminIntegrationRoutes(
            seerrIntegrationService = seerrIntegrationService,
            seerrInboundWebhookServiceProvider = seerrInboundWebhookServiceProvider,
            probeRateLimiter = probeRateLimiter,
            leadershipState = leadershipState,
        )
    }
}

/**
 * Built-in [ExternalIntegrationModule] for Seerr / Overseerr / Jellyseerr (ADR-003).
 */
object SeerrIntegrationModule : ExternalIntegrationModule {
    override val configSpec: ExternalIntegrationConfigSpec = SeerrConfigSpec

    override fun activate(context: ExternalIntegrationModuleContext): ActivatedExternalIntegration {
        val seerrClient = KtorSeerrClient(engineProvider = { context.mediaServerHttpEngine.engine })
        val seerrIntegrationService =
            context.repositories.mediaRequestRepository?.let { mediaRequestRepo ->
                SeerrIntegrationService(
                    externalIntegrationService = context.externalIntegrationService,
                    mediaRequestRepository = mediaRequestRepo,
                    mediaRequestClient = seerrClient,
                    encryptionKey = context.appConfig.security.encryptionKey,
                    transactionRunner = context.transactionRunner,
                    onConfigChanged = { context.statsCache?.invalidateRequests() ?: context.onCacheInvalidated() },
                    onConfigEnabled = context.onRequestSourceActivated,
                    onIssuesEnabled = context.onIssueSourceActivated,
                    reportedIssueRepository = context.repositories.reportedIssueRepository,
                    inboundWebhookRepository = context.repositories.inboundWebhookRepository,
                    allowTriageByConfig = context.appConfig.requests.allowTriage,
                    mediaRequestsEnabledByConfig = context.appConfig.requests.enabled,
                    reportedIssuesEnabledByConfig = context.appConfig.issues.enabled,
                    onBeforeDelete = { context.seerrInboundWebhookServiceProvider()?.cleanupForSeerrRemovalLocked() },
                    withDeleteLock = { block ->
                        val webhookService = context.seerrInboundWebhookServiceProvider()
                        if (webhookService != null) {
                            webhookService.withExclusiveLock { block() }
                        } else {
                            block()
                        }
                    },
                    onAfterFirstSave = { newInstanceId ->
                        context.seerrInboundWebhookServiceProvider()?.migrateEnvManagedWebhooks(newInstanceId)
                    },
                )
            }

        return SeerrActivatedIntegration(
            seerrClient = seerrClient,
            seerrIntegrationService = seerrIntegrationService,
            probeRateLimiter = context.probeRateLimiter,
            externalIntegrationService = context.externalIntegrationService,
            concreteSeerrClient = seerrClient,
            allowTriageByConfig = context.appConfig.requests.allowTriage,
            mediaRequestsEnabledByConfig = context.appConfig.requests.enabled,
            reportedIssuesEnabledByConfig = context.appConfig.issues.enabled,
            seerrWebhookSettingsPort = seerrClient,
            seerrInboundWebhookServiceProvider = context.seerrInboundWebhookServiceProvider,
        )
    }

    override fun registerDisabledRoutes(
        route: Route,
        leadershipState: LeadershipState,
        probeRateLimiter: AdminProbeRateLimiter,
    ) {
        route.seerrAdminIntegrationRoutes(
            probeRateLimiter = probeRateLimiter,
            leadershipState = leadershipState,
        )
    }
}
