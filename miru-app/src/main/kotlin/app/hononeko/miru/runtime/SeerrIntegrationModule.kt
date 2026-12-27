package app.hononeko.miru.runtime

import app.hononeko.miru.analytics.service.RequestFunnelService
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.canonical.CanonicalUnconfiguredSource
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.externalIntegrationRoutes
import app.hononeko.miru.integration.ExternalIntegrationConfigSpec
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.MediaRequestClientPort
import app.hononeko.miru.integration.SeerrConfigJson
import app.hononeko.miru.integration.SeerrConfigSpec
import app.hononeko.miru.integration.seerr.KtorSeerrClient
import app.hononeko.miru.integration.seerr.SeerrCanonicalIssueProvider
import app.hononeko.miru.integration.seerr.SeerrCanonicalRequestProvider
import app.hononeko.miru.integration.seerr.SeerrResolvedCredentials
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.scheduler.builtin.BuiltInScheduledJobs
import app.hononeko.miru.service.ExternalIntegrationService
import app.hononeko.miru.service.MediaSeerrContextResolver
import app.hononeko.miru.service.SeerrIntegrationService
import app.hononeko.miru.service.SeerrRequestSyncService
import app.hononeko.miru.service.ZombieRequestService
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.server.routing.Route
import org.slf4j.LoggerFactory

private val seerrModuleLogger = LoggerFactory.getLogger("app.hononeko.miru.runtime.SeerrIntegrationModule")

@Suppress("LongParameterList")
class SeerrActivatedIntegration(
    val seerrClient: MediaRequestClientPort,
    val seerrIntegrationService: SeerrIntegrationService?,
    val seerrRequestSyncService: SeerrRequestSyncService?,
    val zombieRequestService: ZombieRequestService?,
    val requestFunnelService: RequestFunnelService?,
    val mediaSeerrContextResolver: MediaSeerrContextResolver?,
    private val probeRateLimiter: AdminProbeRateLimiter,
    private val externalIntegrationService: ExternalIntegrationService? = null,
    private val concreteSeerrClient: KtorSeerrClient? = seerrClient as? KtorSeerrClient,
) : ActivatedExternalIntegration {
    override val type: IntegrationType = IntegrationType.SEERR

    override val scheduledJobs: List<ScheduledJobDefinition> =
        listOfNotNull(seerrRequestSyncService?.let(::createSeerrSyncJobDefinition))

    override suspend fun canonicalRequestSources(): List<CanonicalExternalSourceContribution<CanonicalRequestProvider>> {
        val service = externalIntegrationService ?: return emptyList()
        val client = concreteSeerrClient ?: return emptyList()
        return resolveCanonicalContribution(service) { source, enabled ->
            SeerrCanonicalRequestProvider(
                source = source,
                enabled = enabled,
                credentialsResolver = { resolveSeerrCredentials(service) },
                client = client,
            )
        }
    }

    override suspend fun canonicalIssueSources(): List<CanonicalExternalSourceContribution<CanonicalIssueProvider>> {
        val service = externalIntegrationService ?: return emptyList()
        val client = concreteSeerrClient ?: return emptyList()
        return resolveCanonicalContribution(service) { source, enabled ->
            SeerrCanonicalIssueProvider(
                source = source,
                enabled = enabled,
                credentialsResolver = { resolveSeerrCredentials(service) },
                client = client,
            )
        }
    }

    private suspend fun <P> resolveCanonicalContribution(
        service: ExternalIntegrationService,
        buildProvider: (source: CanonicalSourceRef, enabled: Boolean) -> P,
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

        val settings = SeerrConfigJson.parse(summary.configJson)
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
                provider = buildProvider(source, summary.enabled),
                enabled = summary.enabled,
            ),
        )
    }

    private suspend fun resolveSeerrCredentials(
        service: ExternalIntegrationService,
    ): Either<MiruError, SeerrResolvedCredentials> =
        either {
            val summary =
                service.get(IntegrationType.SEERR).bind()
                    ?: raise(MiruError.NotFound("External integration", IntegrationType.SEERR.wireValue))
            if (!summary.enabled) {
                raise(MiruError.Conflict("Seerr integration is disabled"))
            }
            val resolved =
                service.resolve(IntegrationType.SEERR).bind()
                    ?: raise(MiruError.NotFound("External integration", IntegrationType.SEERR.wireValue))
            if (!resolved.enabled) {
                raise(MiruError.Conflict("Seerr integration is disabled"))
            }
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
        route.externalIntegrationRoutes(
            seerrIntegrationService = seerrIntegrationService,
            zombieRequestService = zombieRequestService,
            requestFunnelService = requestFunnelService,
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
        val repos = context.repositories
        val seerrClient = KtorSeerrClient(engineProvider = { context.mediaServerHttpEngine.engine })
        val seerrRepo = repos.seerrRequestRepository

        val seerrIntegrationService =
            seerrRepo?.let { repo ->
                SeerrIntegrationService(
                    externalIntegrationService = context.externalIntegrationService,
                    seerrRequestRepository = repo,
                    mediaRequestClient = seerrClient,
                    encryptionKey = context.appConfig.security.encryptionKey,
                    transactionRunner = context.transactionRunner,
                    onConfigChanged = context.onCacheInvalidated,
                )
            }

        val seerrRequestSyncService = createSeerrRequestSyncService(context, seerrClient)
        val (zombieRequestService, requestFunnelService) = createSeerrAnalyticsServices(context)

        val mediaSeerrContextResolver =
            seerrRepo?.let { repo ->
                MediaSeerrContextResolver(
                    externalIntegrationRepository = repos.externalIntegrationRepository,
                    seerrRequestRepository = repo,
                    userRepository = repos.userRepository,
                    authAccountRepository = repos.authAccountRepository,
                    seerrIntegrationEnabled = true,
                )
            }

        return SeerrActivatedIntegration(
            seerrClient = seerrClient,
            seerrIntegrationService = seerrIntegrationService,
            seerrRequestSyncService = seerrRequestSyncService,
            zombieRequestService = zombieRequestService,
            requestFunnelService = requestFunnelService,
            mediaSeerrContextResolver = mediaSeerrContextResolver,
            probeRateLimiter = context.probeRateLimiter,
            externalIntegrationService = context.externalIntegrationService,
            concreteSeerrClient = seerrClient,
        )
    }

    override fun registerDisabledRoutes(
        route: Route,
        leadershipState: LeadershipState,
        probeRateLimiter: AdminProbeRateLimiter,
    ) {
        route.externalIntegrationRoutes(
            probeRateLimiter = probeRateLimiter,
            leadershipState = leadershipState,
        )
    }
}

private fun createSeerrRequestSyncService(
    context: ExternalIntegrationModuleContext,
    seerrClient: MediaRequestClientPort,
): SeerrRequestSyncService? {
    val repos = context.repositories
    val seerrRepo = repos.seerrRequestRepository ?: return null
    val libraryRepo = repos.libraryRepository ?: return null
    val userRepo = repos.userRepository ?: return null
    val authAccountRepo = repos.authAccountRepository ?: return null
    return SeerrRequestSyncService(
        externalIntegrationService = context.externalIntegrationService,
        mediaRequestClient = seerrClient,
        seerrRequestRepository = seerrRepo,
        libraryRepository = libraryRepo,
        userRepository = userRepo,
        authAccountRepository = authAccountRepo,
        transactionRunner = context.transactionRunner,
        onSyncCompleted = context.onCacheInvalidated,
    )
}

private fun createSeerrAnalyticsServices(
    context: ExternalIntegrationModuleContext,
): Pair<ZombieRequestService?, RequestFunnelService?> {
    val repos = context.repositories
    val seerrRepo = repos.seerrRequestRepository ?: return null to null
    val mediaServerRepo = repos.mediaServerRepository ?: return null to null
    val userRepo = repos.userRepository ?: return null to null
    val authAccountRepo = repos.authAccountRepository ?: return null to null
    val zombieRequestService =
        ZombieRequestService(
            externalIntegrationRepository = repos.externalIntegrationRepository,
            seerrRequestRepository = seerrRepo,
            mediaServerRepository = mediaServerRepo,
            userRepository = userRepo,
            authAccountRepository = authAccountRepo,
        )
    val requestFunnelService =
        RequestFunnelService(
            externalIntegrationRepository = repos.externalIntegrationRepository,
            seerrRequestRepository = seerrRepo,
            mediaServerRepository = mediaServerRepo,
            userRepository = userRepo,
            authAccountRepository = authAccountRepo,
            statsCache = context.statsCache,
            sectionAccessCheckerProvider = context.sectionAccessCheckerProvider,
        )
    return zombieRequestService to requestFunnelService
}

internal fun createSeerrSyncJobDefinition(syncService: SeerrRequestSyncService): ScheduledJobDefinition =
    ScheduledJobDefinition(
        id = BuiltInScheduledJobs.SEERR_REQUESTS_SYNC,
        name = "Seerr Request Sync",
        description =
            "Synchronizes media requests from Seerr, resolves titles against the Canonical Media Graph " +
                "and Miru users, and refreshes the local request cache.",
        category = "sync",
        defaultCron = "30 * * * *",
        defaultEnabled = true,
        defaultRunOnStartup = false,
        supportsManualRun = true,
        action = { syncService.runScheduledSync() },
    )
