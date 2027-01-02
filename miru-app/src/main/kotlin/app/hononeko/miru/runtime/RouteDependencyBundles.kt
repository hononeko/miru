package app.hononeko.miru.runtime

import app.hononeko.miru.DEFAULT_JSON_BODY_LIMIT_BYTES
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.analytics.service.AnalyticsServices
import app.hononeko.miru.analytics.service.LibraryQueryService
import app.hononeko.miru.analytics.service.RequestFunnelService
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.artwork.runtime.ArtworkProxyService
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.oidc.OidcAuthService
import app.hononeko.miru.auth.service.AuthRateLimiter
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.health.NamedReadinessCheck
import app.hononeko.miru.http.MAX_TAUTULLI_UPLOAD_BYTES
import app.hononeko.miru.http.SseShutdownController
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.jellystat.JellystatImportJobManager
import app.hononeko.miru.importer.jellystat.JellystatImporterService
import app.hononeko.miru.importer.playbackreporting.PlaybackReportingImportJobManager
import app.hononeko.miru.importer.playbackreporting.PlaybackReportingImporterService
import app.hononeko.miru.importer.reconcile.DuplicateReconciliationJobManager
import app.hononeko.miru.importer.server.MediaServerHistoryImportJobManager
import app.hononeko.miru.importer.streamystats.StreamystatsImportJobManager
import app.hononeko.miru.importer.streamystats.StreamystatsImporterService
import app.hononeko.miru.importer.tracearr.TracearrImportJobManager
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.metrics.MiruMetricsService
import app.hononeko.miru.notification.UserNotificationBus
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.engine.WebPushDispatcher
import app.hononeko.miru.resolveAppVersion
import app.hononeko.miru.scheduler.engine.ScheduledJobService
import app.hononeko.miru.service.AccountNotificationPreferencesService
import app.hononeko.miru.service.DatabaseBackupService
import app.hononeko.miru.service.InboundWebhookRateLimiter
import app.hononeko.miru.service.InboundWebhookService
import app.hononeko.miru.service.IssueTrackerReceiverService
import app.hononeko.miru.service.JellyfinQuickConnectService
import app.hononeko.miru.service.LibraryBundleService
import app.hononeko.miru.service.LibraryExclusionService
import app.hononeko.miru.library.LibrarySyncTrigger
import app.hononeko.miru.service.MediaDetailsService
import app.hononeko.miru.service.MediaRequestConfigService
import app.hononeko.miru.service.MediaRequestQueryService
import app.hononeko.miru.service.MediaRequestSyncService
import app.hononeko.miru.service.ReportedIssueQueryService
import app.hononeko.miru.service.ReportedIssueSyncService
import app.hononeko.miru.service.ReportedIssueTriageService
import app.hononeko.miru.service.MediaRequestTriageService
import app.hononeko.miru.service.MediaServerManagementService
import app.hononeko.miru.service.MediaServerOnboardingService
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.service.NotificationPolicyService
import app.hononeko.miru.service.PlexOAuthService
import app.hononeko.miru.service.ReleaseCheckService
import app.hononeko.miru.service.SeerrInboundWebhookService
import app.hononeko.miru.service.SeerrIntegrationService
import app.hononeko.miru.service.SelfServiceMediaLinkService
import app.hononeko.miru.service.ServerCompanionPluginService
import app.hononeko.miru.service.ServerInboundWebhookService
import app.hononeko.miru.service.ServerIntegrationConfigService
import app.hononeko.miru.http.externalIntegrationRoutes
import app.hononeko.miru.http.mediaRequestAnalyticsRoutes
import app.hononeko.miru.http.mediaRequestRoutes
import app.hononeko.miru.http.reportedIssueRoutes
import app.hononeko.miru.http.selfServiceMediaLinkRoutes
import app.hononeko.miru.http.serverIntegrationRoutes
import io.ktor.server.routing.Route
import app.hononeko.miru.service.StreamControlService
import app.hononeko.miru.service.TautulliCompatService
import app.hononeko.miru.service.WebPushService
import app.hononeko.miru.service.WebhookService
import app.hononeko.miru.service.ZombieRequestService
import app.hononeko.miru.session.event.SessionEvent
import app.hononeko.miru.webhook.WebhookEmitter
import kotlinx.coroutines.flow.SharedFlow
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val DEFAULT_HTTP_SSE_KEEPALIVE_INTERVAL = 15.seconds

/** Core HTTP server, readiness, SSE, and HA leadership options for [miruModule]. */
data class HttpServerOptions(
    val readinessChecks: List<NamedReadinessCheck> = emptyList(),
    val appVersion: String = resolveAppVersion(),
    val realtime: RealtimeLifecycle? = null,
    val manageRealtimeLifecycle: Boolean = true,
    val sseKeepaliveInterval: Duration = DEFAULT_HTTP_SSE_KEEPALIVE_INTERVAL,
    val jsonMaxBodyBytes: Long = DEFAULT_JSON_BODY_LIMIT_BYTES,
    val leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    val sseShutdownController: SseShutdownController? = null,
)

/** Authentication and probe rate-limiting route dependencies for [miruModule]. */
data class AuthRouteDeps(
    val authRuntime: AuthRuntime? = null,
    val authService: AuthService? = authRuntime?.authService,
    val oidcAuthService: OidcAuthService? = authRuntime?.oidcAuthService,
    val authRateLimiter: AuthRateLimiter? = authRuntime?.authRateLimiter,
    val adminProbeRateLimiter: AdminProbeRateLimiter = authRuntime?.adminProbeRateLimiter ?: AdminProbeRateLimiter(),
) {
    init {
        if (authRuntime != null) {
            require(authService === authRuntime.authService) {
                "AuthRouteDeps.authService must match authRuntime.authService (use AuthRouteDeps.from(authRuntime))"
            }
            require(oidcAuthService === authRuntime.oidcAuthService) {
                "AuthRouteDeps.oidcAuthService must match authRuntime.oidcAuthService (use AuthRouteDeps.from(authRuntime))"
            }
            require(authRateLimiter === authRuntime.authRateLimiter) {
                "AuthRouteDeps.authRateLimiter must match authRuntime.authRateLimiter (use AuthRouteDeps.from(authRuntime))"
            }
            require(adminProbeRateLimiter === authRuntime.adminProbeRateLimiter) {
                "AuthRouteDeps.adminProbeRateLimiter must match authRuntime.adminProbeRateLimiter (use AuthRouteDeps.from(authRuntime))"
            }
        }
    }

    companion object {
        /** Builds [AuthRouteDeps] from a single [AuthRuntime] source of truth to prevent split-brain wiring. */
        fun from(authRuntime: AuthRuntime): AuthRouteDeps =
            AuthRouteDeps(
                authRuntime = authRuntime,
                authService = authRuntime.authService,
                oidcAuthService = authRuntime.oidcAuthService,
                authRateLimiter = authRuntime.authRateLimiter,
                adminProbeRateLimiter = authRuntime.adminProbeRateLimiter,
            )
    }
}

/** Media server, library, onboarding, and artwork route dependencies for [miruModule]. */
data class MediaRouteDeps(
    val artworkProxyService: ArtworkProxyService? = null,
    val mediaDetailsService: MediaDetailsService? = null,
    val libraryQueryService: LibraryQueryService? = null,
    val librarySyncTrigger: LibrarySyncTrigger? = null,
    val libraryExclusionService: LibraryExclusionService? = null,
    val libraryBundleService: LibraryBundleService? = null,
    val mediaServerRegistry: MediaServerRegistry? = null,
    val mediaServerStatusService: MediaServerStatusService? = null,
    val mediaServerManagementService: MediaServerManagementService? = null,
    val mediaServerOnboardingService: MediaServerOnboardingService? = null,
    val plexOAuthService: PlexOAuthService? = null,
    val jellyfinQuickConnectService: JellyfinQuickConnectService? = null,
    val selfServiceMediaLinkService: SelfServiceMediaLinkService? = null,
    val syncServerUsers: (suspend (serverId: String) -> Unit)? = null,
) {
    fun mountSelfServiceMediaLinkRoutes(
        route: Route,
        authRateLimiter: AuthRateLimiter,
        trustProxyHeaders: Boolean,
        webhookEmitter: WebhookEmitter,
        leadershipState: LeadershipState,
    ) {
        selfServiceMediaLinkService?.let {
            route.selfServiceMediaLinkRoutes(
                selfServiceMediaLinkService = it,
                authRateLimiter = authRateLimiter,
                trustProxyHeaders = trustProxyHeaders,
                webhookEmitter = webhookEmitter,
                leadershipState = leadershipState,
            )
        }
    }
}

/** Active streaming, analytics, and Tautulli compatibility route dependencies for [miruModule]. */
data class StreamingRouteDeps(
    val streamsAndUsersService: StreamsAndUsersService? = null,
    val streamControlService: StreamControlService? = null,
    val sessionEvents: SharedFlow<SessionEvent>? = null,
    val userNotificationBus: UserNotificationBus? = null,
    val userNotificationEmitter: UserNotificationEmitter = userNotificationBus ?: UserNotificationEmitter.Noop,
    val webPushService: WebPushService? = null,
    val webPushDispatcher: WebPushDispatcher? = null,
    val notificationPolicyService: NotificationPolicyService? = null,
    val accountNotificationPreferencesService: AccountNotificationPreferencesService? = null,
    val analyticsServices: AnalyticsServices? = null,
    val tautulliCompatService: TautulliCompatService? = null,
)

/** Operations, importer, webhook, backup, scheduler, update, and metrics route dependencies for [miruModule]. */
data class OperationsRouteDeps(
    val importRuntime: AdminImportRuntime? = null,
    val tautulliImporterService: TautulliImporterService? = null,
    val tautulliImportJobManager: TautulliImportJobManager? = null,
    val jellystatImporterService: JellystatImporterService? = null,
    val jellystatImportJobManager: JellystatImportJobManager? = null,
    val tracearrImportJobManager: TracearrImportJobManager? = null,
    val streamystatsImporterService: StreamystatsImporterService? = null,
    val streamystatsImportJobManager: StreamystatsImportJobManager? = null,
    val serverHistoryImportJobManager: MediaServerHistoryImportJobManager? = null,
    val duplicateReconciliationJobManager: DuplicateReconciliationJobManager? = null,
    val playbackReportingImporterService: PlaybackReportingImporterService? = null,
    val playbackReportingImportJobManager: PlaybackReportingImportJobManager? = null,
    val tautulliMaxUploadBytes: Long = MAX_TAUTULLI_UPLOAD_BYTES,
    val tautulliTempDir: Path? = null,
    val webhookService: WebhookService? = null,
    val webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    val inboundWebhookService: InboundWebhookService? = null,
    val inboundWebhookRateLimiter: InboundWebhookRateLimiter? = null,
    val metricsService: MiruMetricsService? = null,
    val releaseCheckService: ReleaseCheckService? = null,
    val scheduledJobService: ScheduledJobService? = null,
    val databaseBackupService: DatabaseBackupService? = null,
)

/** External integration (e.g. Seerr) route dependencies for [miruModule]. */
data class IntegrationRouteDeps(
    val integrationRuntime: IntegrationRuntime? = null,
    val seerrIntegrationService: SeerrIntegrationService? = null,
    val seerrInboundWebhookService: SeerrInboundWebhookService? = null,
    val zombieRequestService: ZombieRequestService? = null,
    val requestFunnelService: RequestFunnelService? = null,
    val mediaRequestQueryService: MediaRequestQueryService? = null,
    val mediaRequestTriageService: MediaRequestTriageService? = null,
    val mediaRequestSyncService: MediaRequestSyncService? = null,
    val mediaRequestConfigService: MediaRequestConfigService? = null,
    val serverIntegrationConfigService: ServerIntegrationConfigService? = null,
    val serverInboundWebhookService: ServerInboundWebhookService? = null,
    val serverCompanionPluginService: ServerCompanionPluginService? = null,
    val reportedIssueQueryService: ReportedIssueQueryService? = null,
    val reportedIssueSyncService: ReportedIssueSyncService? = null,
    val reportedIssueTriageService: ReportedIssueTriageService? = null,
    val issueTrackerReceiverService: IssueTrackerReceiverService? = null,
    val integrationProbeRateLimiter: AdminProbeRateLimiter? = null,
) {
    fun mountAllRoutes(
        route: Route,
        fallbackProbeRateLimiter: AdminProbeRateLimiter,
        leadershipState: LeadershipState,
        requestPosterProxy: ArtworkProxyService? = null,
    ) {
        val probeLimiter = integrationProbeRateLimiter ?: fallbackProbeRateLimiter
        if (integrationRuntime != null) {
            integrationRuntime.registerRoutes(route, leadershipState)
            route.mediaRequestAnalyticsRoutes(
                zombieRequestService = zombieRequestService,
                requestFunnelService = requestFunnelService,
            )
        } else {
            route.externalIntegrationRoutes(
                seerrIntegrationService = seerrIntegrationService,
                seerrInboundWebhookService = seerrInboundWebhookService,
                zombieRequestService = zombieRequestService,
                requestFunnelService = requestFunnelService,
                probeRateLimiter = probeLimiter,
                leadershipState = leadershipState,
            )
        }
        mountServerIntegrationRoutes(route, fallbackProbeRateLimiter, leadershipState)
        val reqQuery = mediaRequestQueryService
        val reqTriage = mediaRequestTriageService
        val reqSync = mediaRequestSyncService
        if (reqQuery != null && reqTriage != null && reqSync != null) {
            route.mediaRequestRoutes(
                queryService = reqQuery,
                triageService = reqTriage,
                syncService = reqSync,
                configService = mediaRequestConfigService,
                leadershipState = leadershipState,
                requestPosterProxy = requestPosterProxy,
            )
        }
        val issueQuery = reportedIssueQueryService
        val issueSync = reportedIssueSyncService
        if (issueQuery != null && issueSync != null) {
            route.reportedIssueRoutes(
                queryService = issueQuery,
                syncService = issueSync,
                triageService = reportedIssueTriageService,
                probeRateLimiter = probeLimiter,
                leadershipState = leadershipState,
            )
        }
    }

    fun mountServerIntegrationRoutes(
        route: Route,
        fallbackProbeRateLimiter: AdminProbeRateLimiter,
        leadershipState: LeadershipState,
    ) {
        serverIntegrationConfigService?.let {
            route.serverIntegrationRoutes(
                serverIntegrationConfigService = it,
                serverInboundWebhookService = serverInboundWebhookService,
                serverCompanionPluginService = serverCompanionPluginService,
                probeRateLimiter = integrationProbeRateLimiter ?: fallbackProbeRateLimiter,
                leadershipState = leadershipState,
            )
        }
    }
}
