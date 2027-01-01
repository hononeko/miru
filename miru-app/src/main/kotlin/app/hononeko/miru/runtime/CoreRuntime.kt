package app.hononeko.miru.runtime

import app.hononeko.miru.LazyCloseableHttpClient
import app.hononeko.miru.MetricsRuntime
import app.hononeko.miru.NamedShutdownTask
import app.hononeko.miru.StartupCleanupStack
import app.hononeko.miru.SyncServices
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.analytics.service.LibraryQueryService
import app.hononeko.miru.analytics.service.RequestFunnelService
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.artwork.runtime.ArtworkProxyService
import app.hononeko.miru.artwork.runtime.TieredArtworkCache
import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.createDatabaseBackupService
import app.hononeko.miru.createMetricsRuntime
import app.hononeko.miru.createPlexOAuthService
import app.hononeko.miru.createS3BackupClient
import app.hononeko.miru.createStreamsAndUsersService
import app.hononeko.miru.createSyncServices
import app.hononeko.miru.createTautulliCompatService
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.metrics.MiruMetricsTelemetry
import app.hononeko.miru.notification.UserNotificationBus
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.engine.PolicyEnforcingNotificationEmitter
import app.hononeko.miru.notification.engine.WebPushDispatcher
import app.hononeko.miru.persistence.exposed.ExposedReleaseCheckStateRepository
import app.hononeko.miru.persistence.exposed.ExposedTelemetryStateRepository
import app.hononeko.miru.persistence.model.ScheduledJobRunRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.scheduler.builtin.BuiltInScheduledJobs
import app.hononeko.miru.scheduler.builtin.runStatsRollupMaintenance
import app.hononeko.miru.service.AccountNotificationPreferencesService
import app.hononeko.miru.service.DatabaseBackupService
import app.hononeko.miru.service.InboundWebhookRateLimiter
import app.hononeko.miru.service.InboundWebhookService
import app.hononeko.miru.service.IssueTrackerReceiverService
import app.hononeko.miru.service.JellyfinQuickConnectService
import app.hononeko.miru.service.LibraryBundleService
import app.hononeko.miru.service.LibraryExclusionService
import app.hononeko.miru.service.MediaDetailsService
import app.hononeko.miru.service.MediaRequestConfigService
import app.hononeko.miru.service.MediaRequestQueryService
import app.hononeko.miru.service.MediaRequestSyncService
import app.hononeko.miru.service.ReportedIssueQueryService
import app.hononeko.miru.service.ReportedIssueSyncService
import app.hononeko.miru.service.ReportedIssueTriageService
import app.hononeko.miru.service.MediaRequestTriageService
import app.hononeko.miru.service.MediaSeerrContextResolver
import app.hononeko.miru.service.MediaServerManagementService
import app.hononeko.miru.service.MediaServerOnboardingService
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.service.NotificationPolicyService
import app.hononeko.miru.service.PlexOAuthService
import app.hononeko.miru.service.ReleaseCheckService
import app.hononeko.miru.service.ServerInboundWebhookService
import app.hononeko.miru.service.ServerIntegrationConfigService
import app.hononeko.miru.service.StreamControlService
import app.hononeko.miru.service.TautulliCompatService
import app.hononeko.miru.service.VersionTelemetryService
import app.hononeko.miru.service.WebPushService
import app.hononeko.miru.service.ZombieRequestService
import app.hononeko.miru.service.http.ReleaseCheckService
import app.hononeko.miru.service.http.VersionTelemetryService
import app.hononeko.miru.service.http.createReleaseCheckHttpClient
import app.hononeko.miru.service.http.createTelemetryHttpClient
import app.hononeko.miru.webhook.inbound.TriggerRelayBus
import app.hononeko.miru.webhook.inbound.engine.InboundTriggerCoordinator
import arrow.core.Either
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.seconds

private val coreRuntimeLogger = LoggerFactory.getLogger("app.hononeko.miru.runtime.CoreRuntime")
private const val CORE_METRICS_SERVER_STOP_GRACE_MS = 500L
private const val CORE_METRICS_SERVER_STOP_TIMEOUT_MS = 2_000L
private const val QUICK_CONNECT_CLEANUP_TIMEOUT_MS = 3_000L
private val USER_SYNC_SCOPE_DRAIN_BUDGET = 2.seconds

/**
 * Core domain runtime bundle owning media server onboarding/management services, guardrails,
 * library/media/compat services, backups, scheduled jobs, web push notifications, and metrics.
 * Media-server transport/realtime lifecycle lives in [MediaServerInfrastructure]; shared artwork
 * and outbound webhook lifecycles live in [PlatformRuntime].
 */
@Suppress("LongParameterList")
internal class CoreRuntime(
    val mediaInfrastructure: MediaServerInfrastructure,
    val platformRuntime: PlatformRuntime,
    val mediaServerStatusService: MediaServerStatusService,
    val mediaServerOnboardingService: MediaServerOnboardingService,
    val mediaServerManagementService: MediaServerManagementService,
    val plexOAuthHttpClient: LazyCloseableHttpClient,
    val plexOAuthService: PlexOAuthService,
    val jellyfinQuickConnectService: JellyfinQuickConnectService,
    val streamsAndUsersService: StreamsAndUsersService,
    val streamControlService: StreamControlService,
    val libraryQueryService: LibraryQueryService,
    val libraryExclusionService: LibraryExclusionService,
    val libraryBundleService: LibraryBundleService,
    val mediaDetailsService: MediaDetailsService,
    val tautulliCompatService: TautulliCompatService,
    val releaseCheckHttpClient: LazyCloseableHttpClient,
    val releaseCheckService: ReleaseCheckService,
    val telemetryHttpClient: LazyCloseableHttpClient,
    val versionTelemetryService: VersionTelemetryService,
    val s3BackupClient: AutoCloseable? = null,
    val databaseBackupService: DatabaseBackupService,
    val syncServices: SyncServices,
    val metricsRuntime: MetricsRuntime?,
    val userNotificationBus: UserNotificationBus? = UserNotificationBus(),
    val userNotificationEmitter: UserNotificationEmitter = userNotificationBus ?: UserNotificationEmitter.Noop,
    private val notificationRouterLifecycle: PolicyEnforcingNotificationEmitter? = null,
    private val notificationRouterScope: CoroutineScope? = null,
    val webPushService: WebPushService? = null,
    val webPushDispatcher: WebPushDispatcher? = null,
    val notificationPolicyService: NotificationPolicyService? = null,
    val accountNotificationPreferencesService: AccountNotificationPreferencesService? = null,
    private val webPushPosterCloseable: AutoCloseable? = null,
    private val webPushScope: CoroutineScope? = null,
    private val mediaRequestSyncTriggerScope: CoroutineScope? = null,
    private val mediaRequestsEnabled: Boolean = true,
    private val reportedIssuesEnabled: Boolean = true,
    val canonicalRequestSourceRegistry: CanonicalRequestSourceRegistry? = null,
    val canonicalIssueSourceRegistry: CanonicalIssueSourceRegistry? = null,
    val mediaRequestSyncService: MediaRequestSyncService? = null,
    val mediaRequestQueryService: MediaRequestQueryService? = null,
    val mediaRequestTriageService: MediaRequestTriageService? = null,
    val mediaRequestConfigService: MediaRequestConfigService? = null,
    val serverIntegrationConfigService: ServerIntegrationConfigService? = null,
    val zombieRequestService: ZombieRequestService? = null,
    val requestFunnelService: RequestFunnelService? = null,
    val reportedIssueSyncService: ReportedIssueSyncService? = null,
    val reportedIssueQueryService: ReportedIssueQueryService? = null,
    val reportedIssueTriageService: ReportedIssueTriageService? = null,
    val issueTrackerReceiverService: IssueTrackerReceiverService? = null,
    private val inboundWebhookComponents: InboundWebhookRuntimeComponents? = null,
) : RuntimeBundle {
    override val name: String = "core"

    val inboundTriggerCoordinator: InboundTriggerCoordinator?
        get() = inboundWebhookComponents?.coordinator

    val inboundWebhookRateLimiter: InboundWebhookRateLimiter?
        get() = inboundWebhookComponents?.rateLimiter

    val inboundWebhookService: InboundWebhookService?
        get() = inboundWebhookComponents?.service

    val serverInboundWebhookService: ServerInboundWebhookService?
        get() = inboundWebhookComponents?.serverInboundWebhookService

    val artworkCache: TieredArtworkCache
        get() = platformRuntime.artworkCache

    val artworkProxyService: ArtworkProxyService
        get() = platformRuntime.artworkProxyService

    val webhookBundle: WebhookServicesBundle
        get() = platformRuntime.webhookBundle

    override val cacheInvalidatables: List<CacheInvalidatable> =
        listOf(
            CacheInvalidatable { userNotificationBus?.clear() },
            CacheInvalidatable { webPushService?.invalidateCache() },
        )

    override val leaderLifecycles: List<LeaderManagedLifecycle> =
        buildList {
            // Register notification-policy-router and web-push-dispatcher BEFORE producers so startup
            // jobs and guardrails cannot race Web Push subscription delivery.
            notificationRouterLifecycle?.let { router ->
                add(leaderManagedLifecycle("notification-policy-router", start = router::start, stop = router::stop))
            }
            webPushDispatcher?.let { dispatcher ->
                add(leaderManagedLifecycle("web-push-dispatcher", start = dispatcher::start, stop = dispatcher::stop))
            }
            syncServices.streamGuardrailRunner?.let { runner ->
                add(leaderManagedLifecycle("stream-guardrail-runner", start = runner::start, stop = runner::stop))
            }
            syncServices.scheduledJobService?.let { scheduler ->
                add(leaderManagedLifecycle("scheduled-jobs", start = scheduler::start, stop = scheduler::stop))
            }
            inboundWebhookComponents?.let { add(it.toLeaderManagedLifecycle()) }
        }

    override val alwaysOnStartHooks: List<() -> Unit> =
        listOfNotNull(metricsRuntime?.service?.let { service -> { service.start() } })

    override val alwaysOnShutdownTasks: List<NamedShutdownTask> =
        listOfNotNull(
            metricsRuntime?.service?.let { service ->
                NamedShutdownTask("metrics-service") { service.stop() }
            },
        )

    override val scopeShutdownHooks: List<() -> Unit> =
        buildList {
            add { syncServices.libraryCollectorScope.cancel() }
            add {
                drainCoroutineScope(
                    scope = syncServices.userSyncScope,
                    budget = USER_SYNC_SCOPE_DRAIN_BUDGET,
                    label = "media user sync",
                )
            }
            syncServices.guardrailScope?.let { scope -> add { scope.cancel() } }
            syncServices.scheduledJobScope?.let { scope -> add { scope.cancel() } }
            notificationRouterScope?.let { scope -> add { scope.cancel() } }
            webPushScope?.let { scope -> add { scope.cancel() } }
            mediaRequestSyncTriggerScope?.let { scope -> add { scope.cancel() } }
            metricsRuntime?.scope?.let { scope -> add { scope.cancel() } }
            metricsRuntime?.dedicatedServer?.let { server ->
                add {
                    Either
                        .catch { server.stop(CORE_METRICS_SERVER_STOP_GRACE_MS, CORE_METRICS_SERVER_STOP_TIMEOUT_MS) }
                        .fold(
                            ifLeft = { err ->
                                coreRuntimeLogger.warn(
                                    "Failed to stop Prometheus metrics listener on shutdown: {}",
                                    err.message,
                                )
                            },
                            ifRight = {},
                        )
                }
            }
        }

    override val closeables: List<AutoCloseable> =
        buildList {
            add(mediaServerStatusService)
            add(plexOAuthHttpClient)
            add(
                AutoCloseable {
                    runBlocking<Unit> {
                        val completed =
                            withTimeoutOrNull(QUICK_CONNECT_CLEANUP_TIMEOUT_MS) {
                                jellyfinQuickConnectService.cleanupPendingAttempts()
                                true
                            } ?: false
                        if (!completed) {
                            coreRuntimeLogger.warn("Timed out cleaning up pending Jellyfin Quick Connect attempts on shutdown")
                        }
                    }
                },
            )
            add(releaseCheckHttpClient)
            add(telemetryHttpClient)
            s3BackupClient?.let(::add)
            webPushPosterCloseable?.let(::add)
            inboundWebhookComponents?.let { add(it.toCloseable()) }
            metricsRuntime?.service?.let { service ->
                add(AutoCloseable { service.close() })
            }
        }

    fun triggerMediaRequestSyncAsync(): Job? {
        if (!mediaRequestsEnabled) return null
        return launchMediaRequestSyncAsync(mediaRequestSyncTriggerScope, mediaRequestSyncService)
    }

    fun triggerReportedIssueSyncAsync(): Job? {
        if (!reportedIssuesEnabled) return null
        return launchReportedIssueSyncAsync(mediaRequestSyncTriggerScope, reportedIssueSyncService)
    }
}

private fun launchMediaRequestSyncAsync(
    scope: CoroutineScope?,
    syncService: MediaRequestSyncService?,
): Job? {
    if (scope == null || syncService == null) return null
    return scope.launch {
        syncService.syncAll().onLeft { err ->
            if (err !is MiruError.Conflict) {
                coreRuntimeLogger.warn("Background media request sync trigger failed: {}", err.message)
            }
        }
    }
}

private fun launchReportedIssueSyncAsync(
    scope: CoroutineScope?,
    syncService: ReportedIssueSyncService?,
): Job? {
    if (scope == null || syncService == null) return null
    return scope.launch {
        syncService.syncAll().onLeft { err ->
            if (err !is MiruError.Conflict) {
                coreRuntimeLogger.warn("Background reported issue sync trigger failed: {}", err.message)
            }
        }
    }
}

private data class CoreOnboardingBundle(
    val mediaServerStatusService: MediaServerStatusService,
    val mediaServerOnboardingService: MediaServerOnboardingService,
    val plexOAuthHttpClient: LazyCloseableHttpClient,
    val plexOAuthService: PlexOAuthService,
    val jellyfinQuickConnectService: JellyfinQuickConnectService,
)

private data class CoreCatalogBundle(
    val libraryQueryService: LibraryQueryService,
    val libraryExclusionService: LibraryExclusionService,
    val libraryBundleService: LibraryBundleService,
    val mediaDetailsService: MediaDetailsService,
    val tautulliCompatService: TautulliCompatService,
)

private data class CoreOperationsBundle(
    val releaseCheckHttpClient: LazyCloseableHttpClient,
    val releaseCheckService: ReleaseCheckService,
    val telemetryHttpClient: LazyCloseableHttpClient,
    val versionTelemetryService: VersionTelemetryService,
    val s3BackupClient: AutoCloseable?,
    val databaseBackupService: DatabaseBackupService,
    val syncServices: SyncServices,
    val metricsRuntime: MetricsRuntime?,
)

@Suppress("LongParameterList")
internal fun createCoreRuntime(
    appConfig: AppConfig,
    appVersion: String,
    persistenceRuntime: PersistenceRuntime,
    authRuntime: AuthRuntime,
    analyticsRuntime: AnalyticsRuntime,
    mediaInfrastructure: MediaServerInfrastructure,
    platformRuntime: PlatformRuntime,
    integrationRuntime: IntegrationRuntime? = null,
    metricsTelemetry: MiruMetricsTelemetry? = null,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    triggerRelayBus: TriggerRelayBus = TriggerRelayBus.Noop,
): CoreRuntime =
    buildCoreRuntime(
        appConfig = appConfig,
        appVersion = appVersion,
        persistenceRuntime = persistenceRuntime,
        authRuntime = authRuntime,
        analyticsRuntime = analyticsRuntime,
        mediaInfrastructure = mediaInfrastructure,
        platformRuntime = platformRuntime,
        integrationRuntime = integrationRuntime,
        metricsTelemetry = metricsTelemetry,
        leadershipState = leadershipState,
        triggerRelayBus = triggerRelayBus,
        jellyfinQuickConnectServiceOverride = null,
        activeSessionRepositoryOverride = null,
    )

/** Test-only entry point exposing the two unit-test seams without leaking overrides into production wiring. */
@Suppress("LongParameterList")
internal fun createCoreRuntimeForTesting(
    appConfig: AppConfig,
    appVersion: String,
    persistenceRuntime: PersistenceRuntime,
    authRuntime: AuthRuntime,
    analyticsRuntime: AnalyticsRuntime,
    mediaInfrastructure: MediaServerInfrastructure,
    platformRuntime: PlatformRuntime,
    integrationRuntime: IntegrationRuntime? = null,
    metricsTelemetry: MiruMetricsTelemetry? = null,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    triggerRelayBus: TriggerRelayBus = TriggerRelayBus.Noop,
    jellyfinQuickConnectServiceOverride: JellyfinQuickConnectService? = null,
    activeSessionRepositoryOverride: ActiveSessionRepository? = null,
): CoreRuntime =
    buildCoreRuntime(
        appConfig = appConfig,
        appVersion = appVersion,
        persistenceRuntime = persistenceRuntime,
        authRuntime = authRuntime,
        analyticsRuntime = analyticsRuntime,
        mediaInfrastructure = mediaInfrastructure,
        platformRuntime = platformRuntime,
        integrationRuntime = integrationRuntime,
        metricsTelemetry = metricsTelemetry,
        leadershipState = leadershipState,
        triggerRelayBus = triggerRelayBus,
        jellyfinQuickConnectServiceOverride = jellyfinQuickConnectServiceOverride,
        activeSessionRepositoryOverride = activeSessionRepositoryOverride,
    )

@Suppress("LongMethod", "LongParameterList")
private fun buildCoreRuntime(
    appConfig: AppConfig,
    appVersion: String,
    persistenceRuntime: PersistenceRuntime,
    authRuntime: AuthRuntime,
    analyticsRuntime: AnalyticsRuntime,
    mediaInfrastructure: MediaServerInfrastructure,
    platformRuntime: PlatformRuntime,
    integrationRuntime: IntegrationRuntime?,
    metricsTelemetry: MiruMetricsTelemetry?,
    leadershipState: LeadershipState,
    triggerRelayBus: TriggerRelayBus,
    jellyfinQuickConnectServiceOverride: JellyfinQuickConnectService?,
    activeSessionRepositoryOverride: ActiveSessionRepository?,
): CoreRuntime {
    val cleanup = StartupCleanupStack()
    return try {
        val mediaServerRegistry = mediaInfrastructure.mediaServerRegistry
        val liveActiveSessionRepository = mediaInfrastructure.liveActiveSessionRepository
        val webhookBundle = platformRuntime.webhookBundle
        val artworkCache = platformRuntime.artworkCache
        val notifications = createCoreNotificationComponents(appConfig, persistenceRuntime, metricsTelemetry, cleanup)
        val canonicalRequestSourceRegistry =
            CompositeCanonicalRequestSourceRegistry(
                mediaServerRegistry = mediaServerRegistry,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                integrationRuntime = integrationRuntime,
            )
        val canonicalIssueSourceRegistry =
            CompositeCanonicalIssueSourceRegistry(
                mediaServerRegistry = mediaServerRegistry,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                integrationRuntime = integrationRuntime,
            )
        val mediaRequestSyncService =
            MediaRequestSyncService(
                sourceRegistry = canonicalRequestSourceRegistry,
                mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
                mediaGraphReadRepository = persistenceRuntime.libraryRepository,
                userRepository = persistenceRuntime.userRepository,
                authAccountRepository = persistenceRuntime.accountRepository,
                transactionRunner = persistenceRuntime.transactionRunner,
                onSyncCompleted = { analyticsRuntime.invalidateCaches() },
                userNotificationEmitter = notifications.emitter,
                webhookEmitter = webhookBundle.rail,
                authMode = appConfig.auth.mode,
            )
        val mediaRequestQueryService =
            MediaRequestQueryService(
                sourceRegistry = canonicalRequestSourceRegistry,
                mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                userRepository = persistenceRuntime.userRepository,
                authAccountRepository = persistenceRuntime.accountRepository,
                allowTriageByConfig = appConfig.requests.allowTriage,
            )
        val mediaRequestTriageService =
            MediaRequestTriageService(
                sourceRegistry = canonicalRequestSourceRegistry,
                mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
                mediaGraphReadRepository = persistenceRuntime.libraryRepository,
                userRepository = persistenceRuntime.userRepository,
                authAccountRepository = persistenceRuntime.accountRepository,
                queryService = mediaRequestQueryService,
                onMutationCompleted = { analyticsRuntime.invalidateCaches() },
                allowTriageByConfig = appConfig.requests.allowTriage,
            )
        val usesManagedRealtimeKeyProvider: (String) -> Boolean = { serverId ->
            mediaServerRegistry.runtimeForServerId(serverId)?.usesManagedRealtimeCredential() == true ||
                mediaServerRegistry.runtimes.any { runtime ->
                    runtime.cachedServerIdOrNull() == serverId && runtime.usesManagedRealtimeCredential()
                }
        }
        val mediaRequestConfigService =
            MediaRequestConfigService(
                sourceRegistry = canonicalRequestSourceRegistry,
                mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
                usesManagedRealtimeKeyProvider = usesManagedRealtimeKeyProvider,
                onConfigChanged = { analyticsRuntime.invalidateCaches() },
                allowTriageByConfig = appConfig.requests.allowTriage,
            )
        val zombieRequestService =
            ZombieRequestService(
                mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
                canonicalRequestSourceRegistry = canonicalRequestSourceRegistry,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                userRepository = persistenceRuntime.userRepository,
                authAccountRepository = persistenceRuntime.accountRepository,
            )
        val requestFunnelService =
            RequestFunnelService(
                mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
                canonicalRequestSourceRegistry = canonicalRequestSourceRegistry,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                userRepository = persistenceRuntime.userRepository,
                authAccountRepository = persistenceRuntime.accountRepository,
                statsCache = analyticsRuntime.statsCache,
                sectionAccessCheckerProvider = { mediaInfrastructure.sectionAccessChecker },
            )
        val mediaRequestContextResolver =
            MediaSeerrContextResolver(
                externalIntegrationRepository = persistenceRuntime.externalIntegrationRepository,
                mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
                canonicalRequestSourceRegistry = canonicalRequestSourceRegistry,
                userRepository = persistenceRuntime.userRepository,
                authAccountRepository = persistenceRuntime.accountRepository,
                seerrIntegrationEnabled = integrationRuntime?.seerrEnabled == true,
                externalIntegrationService = integrationRuntime?.externalIntegrationService,
                mediaRequestsEnabled = appConfig.requests.enabled,
                reportedIssuesEnabled = appConfig.issues.enabled,
            )
        val reportedIssueSyncService =
            ReportedIssueSyncService(
                sourceRegistry = canonicalIssueSourceRegistry,
                reportedIssueRepository = persistenceRuntime.reportedIssueRepository,
                mediaGraphReadRepository = persistenceRuntime.libraryRepository,
                userRepository = persistenceRuntime.userRepository,
                authAccountRepository = persistenceRuntime.accountRepository,
                transactionRunner = persistenceRuntime.transactionRunner,
                userNotificationEmitter = notifications.emitter,
                webhookEmitter = webhookBundle.rail,
                authMode = appConfig.auth.mode,
            )
        val reportedIssueQueryService =
            ReportedIssueQueryService(
                sourceRegistry = canonicalIssueSourceRegistry,
                reportedIssueRepository = persistenceRuntime.reportedIssueRepository,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                userRepository = persistenceRuntime.userRepository,
                authAccountRepository = persistenceRuntime.accountRepository,
            )
        val reportedIssueTriageService =
            ReportedIssueTriageService(
                sourceRegistry = canonicalIssueSourceRegistry,
                reportedIssueRepository = persistenceRuntime.reportedIssueRepository,
                queryService = reportedIssueQueryService,
                onMutationCompleted = { analyticsRuntime.invalidateCaches() },
            )
        val issueTrackerReceiverService =
            IssueTrackerReceiverService(
                reportedIssueRepository = persistenceRuntime.reportedIssueRepository,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                mediaGraphReadRepository = persistenceRuntime.libraryRepository,
                userRepository = persistenceRuntime.userRepository,
                authAccountRepository = persistenceRuntime.accountRepository,
                userNotificationEmitter = notifications.emitter,
                webhookEmitter = webhookBundle.rail,
                authMode = appConfig.auth.mode,
            )

        val mediaRequestSyncTriggerScope =
            CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("media-requests-sync-trigger"))
                .also { cleanup.registerScope("media-requests-sync-trigger-scope", it) }

        val serverIntegrationConfigService =
            ServerIntegrationConfigService(
                requestSourceRegistry = canonicalRequestSourceRegistry,
                issueSourceRegistry = canonicalIssueSourceRegistry,
                mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
                reportedIssueRepository = persistenceRuntime.reportedIssueRepository,
                transactionRunner = persistenceRuntime.transactionRunner,
                usesManagedRealtimeKeyProvider = usesManagedRealtimeKeyProvider,
                supportsInboundWebhookAutoConfigProvider = { serverId ->
                    mediaServerRegistry.adapterForServer(serverId)?.webhookAutoConfig != null
                },
                onConfigChanged = { analyticsRuntime.invalidateCaches() },
                onRequestsEnabled = {
                    if (appConfig.requests.enabled) {
                        launchMediaRequestSyncAsync(mediaRequestSyncTriggerScope, mediaRequestSyncService)
                    }
                },
                onIssuesEnabled = {
                    if (appConfig.issues.enabled) {
                        launchReportedIssueSyncAsync(mediaRequestSyncTriggerScope, reportedIssueSyncService)
                    }
                },
                allowTriageByConfig = appConfig.requests.allowTriage,
                mediaRequestsEnabledByConfig = appConfig.requests.enabled,
                reportedIssuesEnabledByConfig = appConfig.issues.enabled,
            )

        val onboarding =
            createCoreOnboardingBundle(
                appConfig = appConfig,
                appVersion = appVersion,
                persistenceRuntime = persistenceRuntime,
                authRuntime = authRuntime,
                mediaInfrastructure = mediaInfrastructure,
                jellyfinQuickConnectServiceOverride = jellyfinQuickConnectServiceOverride,
                onMediaRequestSourceActivated = {
                    if (appConfig.requests.enabled) {
                        launchMediaRequestSyncAsync(mediaRequestSyncTriggerScope, mediaRequestSyncService)
                    }
                },
                onReportedIssueSourceActivated = {
                    if (appConfig.issues.enabled) {
                        launchReportedIssueSyncAsync(mediaRequestSyncTriggerScope, reportedIssueSyncService)
                    }
                },
                cleanup = cleanup,
            )
        val streamsAndUsersService =
            createStreamsAndUsersService(
                activeSessionRepository = liveActiveSessionRepository,
                userRepository = persistenceRuntime.userRepository,
                playbackHistoryRepository = persistenceRuntime.historyReadRepository,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                mediaServerRegistry = mediaServerRegistry,
                authAccountRepository = persistenceRuntime.accountRepository,
                onAccountProfileChanged = { accountId ->
                    authRuntime.authService.invalidateAccount(accountId)
                    persistenceRuntime.identityCache.invalidate()
                },
                libraryRepository = persistenceRuntime.libraryRepository,
                transactionRunner = persistenceRuntime.transactionRunner,
                identityCache = persistenceRuntime.identityCache,
            )
        val streamControlService =
            StreamControlService(
                adapterResolver = mediaServerRegistry,
                activeSessionRepository = activeSessionRepositoryOverride ?: liveActiveSessionRepository,
                userRepository = persistenceRuntime.userRepository,
                guardrailRuleRepository = persistenceRuntime.guardrailRuleRepository,
                auditRepository = persistenceRuntime.streamTerminationAuditRepository,
                guardrailsConfig = appConfig.guardrails,
                authAccountRepository = persistenceRuntime.accountRepository,
                webhookEmitter = webhookBundle.rail,
                trackingIgnoredUsersProvider = persistenceRuntime.trackingIgnoredUsersSnapshot::allIgnoredUsers,
            )
        val catalog =
            createCoreCatalogBundle(
                persistenceRuntime = persistenceRuntime,
                analyticsRuntime = analyticsRuntime,
                mediaInfrastructure = mediaInfrastructure,
                mediaRequestContextResolver = mediaRequestContextResolver,
                reportedIssueQueryService = reportedIssueQueryService.takeIf { appConfig.issues.enabled },
            )
        val operations =
            createCoreOperationsBundle(
                appConfig = appConfig,
                appVersion = appVersion,
                persistenceRuntime = persistenceRuntime,
                authRuntime = authRuntime,
                analyticsRuntime = analyticsRuntime,
                mediaInfrastructure = mediaInfrastructure,
                integrationRuntime = integrationRuntime,
                streamControlService = streamControlService,
                webhookBundle = webhookBundle,
                artworkCache = artworkCache,
                mediaRequestSyncService = mediaRequestSyncService,
                reportedIssueSyncService = reportedIssueSyncService,
                metricsTelemetry = metricsTelemetry,
                onAutomatedJobFailed =
                    createAutomatedJobFailureNotifier(
                        authAccountRepository = persistenceRuntime.accountRepository,
                        userNotificationEmitter = notifications.emitter,
                        authMode = appConfig.auth.mode,
                    ),
                cleanup = cleanup,
            )
        val (notificationPolicyService, accountNotificationPreferencesService) =
            createNotificationAdminAndPreferenceServices(
                appConfig = appConfig,
                persistenceRuntime = persistenceRuntime,
                canonicalRequestSourceRegistry = canonicalRequestSourceRegistry,
                canonicalIssueSourceRegistry = canonicalIssueSourceRegistry,
                isSqliteBackupsSupported = operations.databaseBackupService.isSupported,
                webPushService = notifications.webPushService,
            )
        val inboundWebhookComponents =
            createInboundWebhookRuntimeComponents(
                appConfig = appConfig,
                persistenceRuntime = persistenceRuntime,
                adapterResolver = mediaInfrastructure.mediaServerRegistry,
                librarySyncTrigger = operations.syncServices.compositeLibrarySyncTrigger,
                mediaRequestSyncService = mediaRequestSyncService,
                reportedIssueSyncService = reportedIssueSyncService,
                leadershipState = leadershipState,
                triggerRelayBus = triggerRelayBus,
                metricsTelemetry = metricsTelemetry,
                cleanup = cleanup,
            )
        val mediaServerManagementService =
            createMediaServerManagementService(
                appConfig = appConfig,
                mediaInfrastructure = mediaInfrastructure,
                mediaServerStatusService = onboarding.mediaServerStatusService,
                webhookBundle = webhookBundle,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
                inboundWebhookService = inboundWebhookComponents.service,
                serverInboundWebhookService = inboundWebhookComponents.serverInboundWebhookService,
                metricsRuntime = operations.metricsRuntime,
                authRuntime = authRuntime,
            )

        CoreRuntime(
            mediaInfrastructure = mediaInfrastructure,
            platformRuntime = platformRuntime,
            mediaServerStatusService = onboarding.mediaServerStatusService,
            mediaServerOnboardingService = onboarding.mediaServerOnboardingService,
            mediaServerManagementService = mediaServerManagementService,
            plexOAuthHttpClient = onboarding.plexOAuthHttpClient,
            plexOAuthService = onboarding.plexOAuthService,
            jellyfinQuickConnectService = onboarding.jellyfinQuickConnectService,
            streamsAndUsersService = streamsAndUsersService,
            streamControlService = streamControlService,
            libraryQueryService = catalog.libraryQueryService,
            libraryExclusionService = catalog.libraryExclusionService,
            libraryBundleService = catalog.libraryBundleService,
            mediaDetailsService = catalog.mediaDetailsService,
            tautulliCompatService = catalog.tautulliCompatService,
            releaseCheckHttpClient = operations.releaseCheckHttpClient,
            releaseCheckService = operations.releaseCheckService,
            telemetryHttpClient = operations.telemetryHttpClient,
            versionTelemetryService = operations.versionTelemetryService,
            s3BackupClient = operations.s3BackupClient,
            databaseBackupService = operations.databaseBackupService,
            syncServices = operations.syncServices,
            metricsRuntime = operations.metricsRuntime,
            userNotificationBus = notifications.bus,
            userNotificationEmitter = notifications.emitter,
            notificationRouterLifecycle = notifications.emitter as? PolicyEnforcingNotificationEmitter,
            notificationRouterScope = notifications.routerScope,
            webPushService = notifications.webPushService,
            webPushDispatcher = notifications.webPushDispatcher,
            notificationPolicyService = notificationPolicyService,
            accountNotificationPreferencesService = accountNotificationPreferencesService,
            webPushPosterCloseable = notifications.webPushPosterCloseable,
            webPushScope = notifications.webPushScope,
            mediaRequestSyncTriggerScope = mediaRequestSyncTriggerScope,
            mediaRequestsEnabled = appConfig.requests.enabled,
            reportedIssuesEnabled = appConfig.issues.enabled,
            canonicalRequestSourceRegistry = canonicalRequestSourceRegistry,
            canonicalIssueSourceRegistry = canonicalIssueSourceRegistry,
            mediaRequestSyncService = mediaRequestSyncService,
            mediaRequestQueryService = mediaRequestQueryService,
            mediaRequestTriageService = mediaRequestTriageService,
            mediaRequestConfigService = mediaRequestConfigService,
            serverIntegrationConfigService = serverIntegrationConfigService,
            zombieRequestService = zombieRequestService,
            requestFunnelService = requestFunnelService,
            reportedIssueSyncService = reportedIssueSyncService,
            reportedIssueQueryService = reportedIssueQueryService,
            reportedIssueTriageService = reportedIssueTriageService,
            issueTrackerReceiverService = issueTrackerReceiverService,
            inboundWebhookComponents = inboundWebhookComponents,
        )
    } catch (t: Throwable) {
        cleanup.cleanupAll(phase = "core runtime initialization failure")
        throw t
    }
}

@Suppress("LongParameterList")
private fun createCoreOperationsBundle(
    appConfig: AppConfig,
    appVersion: String,
    persistenceRuntime: PersistenceRuntime,
    authRuntime: AuthRuntime,
    analyticsRuntime: AnalyticsRuntime,
    mediaInfrastructure: MediaServerInfrastructure,
    integrationRuntime: IntegrationRuntime?,
    streamControlService: StreamControlService,
    webhookBundle: WebhookServicesBundle,
    artworkCache: TieredArtworkCache,
    mediaRequestSyncService: MediaRequestSyncService,
    reportedIssueSyncService: ReportedIssueSyncService,
    metricsTelemetry: MiruMetricsTelemetry?,
    onAutomatedJobFailed: (suspend (ScheduledJobDefinition, ScheduledJobRunRecord) -> Unit)? = null,
    cleanup: StartupCleanupStack,
): CoreOperationsBundle {
    val mediaServerRegistry = mediaInfrastructure.mediaServerRegistry
    val (releaseCheckHttpClient, releaseCheckService) =
        createReleaseCheckServices(appConfig, appVersion, persistenceRuntime.releaseCheckStateRepository)
    cleanup.registerCloseable("release-check-http-client", releaseCheckHttpClient)
    val (telemetryHttpClient, versionTelemetryService) =
        createVersionTelemetryServices(appConfig, appVersion, persistenceRuntime.telemetryStateRepository)
    cleanup.registerCloseable("telemetry-http-client", telemetryHttpClient)
    val s3BackupClient = createS3BackupClient().also { cleanup.registerCloseable("s3-backup-client", it) }
    val databaseBackupService =
        createDatabaseBackupService(
            appConfig = appConfig,
            appVersion = appVersion,
            databaseHandle = persistenceRuntime.databaseHandle,
            settingsRepository = persistenceRuntime.backupSettingsRepository,
            s3ConfigRepository = persistenceRuntime.backupS3ConfigRepository,
            s3Client = s3BackupClient,
            webhookEmitter = webhookBundle.rail,
            metricsListener = metricsTelemetry?.backupMetricsListener() ?: BackupMetricsListener.Noop,
        )
    val syncServices =
        createCoreSyncServices(
            appConfig = appConfig,
            persistenceRuntime = persistenceRuntime,
            authRuntime = authRuntime,
            analyticsRuntime = analyticsRuntime,
            mediaInfrastructure = mediaInfrastructure,
            integrationRuntime = integrationRuntime,
            streamControlService = streamControlService,
            webhookBundle = webhookBundle,
            releaseCheckService = releaseCheckService,
            versionTelemetryService = versionTelemetryService,
            databaseBackupService = databaseBackupService,
            mediaRequestSyncService = mediaRequestSyncService,
            reportedIssueSyncService = reportedIssueSyncService,
            onAutomatedJobFailed = onAutomatedJobFailed,
        )
    cleanup.registerScope("library-collector-scope", syncServices.libraryCollectorScope)
    cleanup.registerScope("media-user-sync-scope", syncServices.userSyncScope)
    syncServices.guardrailScope?.let { cleanup.registerScope("stream-guardrail-scope", it) }
    syncServices.scheduledJobScope?.let { cleanup.registerScope("scheduled-job-scope", it) }
    val metricsRuntime =
        createMetricsRuntime(
            appConfig = appConfig,
            libraryRepository = persistenceRuntime.libraryRepository,
            mediaServerRepository = persistenceRuntime.mediaServerRepository,
            mediaServerRegistry = mediaServerRegistry,
            librarySyncEvents = mediaServerRegistry.librarySyncEvents(),
            artworkCacheStatsProvider = artworkCache::statsFor,
            statsCacheBytesProvider = analyticsRuntime.statsCache::sizeBytes,
            statsCacheEntriesProvider = analyticsRuntime.statsCache::entryCount,
            metricsTelemetry = metricsTelemetry,
        )
    metricsRuntime?.let { mr ->
        cleanup.registerScope("metrics-scope", mr.scope)
        cleanup.register("metrics-service") { mr.service.close() }
        mr.dedicatedServer?.let { server ->
            cleanup.register("metrics-dedicated-server") {
                server.stop(CORE_METRICS_SERVER_STOP_GRACE_MS, CORE_METRICS_SERVER_STOP_TIMEOUT_MS)
            }
        }
    }
    return CoreOperationsBundle(
        releaseCheckHttpClient = releaseCheckHttpClient,
        releaseCheckService = releaseCheckService,
        telemetryHttpClient = telemetryHttpClient,
        versionTelemetryService = versionTelemetryService,
        s3BackupClient = s3BackupClient,
        databaseBackupService = databaseBackupService,
        syncServices = syncServices,
        metricsRuntime = metricsRuntime,
    )
}

@Suppress("LongParameterList")
private fun createCoreOnboardingBundle(
    appConfig: AppConfig,
    appVersion: String,
    persistenceRuntime: PersistenceRuntime,
    authRuntime: AuthRuntime,
    mediaInfrastructure: MediaServerInfrastructure,
    jellyfinQuickConnectServiceOverride: JellyfinQuickConnectService?,
    onMediaRequestSourceActivated: () -> Unit,
    onReportedIssueSourceActivated: () -> Unit,
    cleanup: StartupCleanupStack,
): CoreOnboardingBundle {
    val mediaServerRegistry = mediaInfrastructure.mediaServerRegistry
    val adminProbeRateLimiter = authRuntime.adminProbeRateLimiter
    val mediaServerStatusService =
        MediaServerStatusService(
            mediaServerRegistry = mediaServerRegistry,
            mediaServerRepository = persistenceRuntime.mediaServerRepository,
            userRepository = persistenceRuntime.userRepository,
            encryptionKey = appConfig.security.encryptionKey,
            tautulliCompatEnabled = appConfig.tautulliCompat.enabled,
            libraryExclusionRepository = persistenceRuntime.libraryExclusionRepository,
        ).also { cleanup.registerCloseable("media-server-status-service", it) }
    val mediaServerOnboardingService =
        MediaServerOnboardingService(
            mediaServerRegistry = mediaServerRegistry,
            mediaServerRepository = persistenceRuntime.mediaServerRepository,
            encryptionKey = appConfig.security.encryptionKey,
            libraryExclusionRepository = persistenceRuntime.libraryExclusionRepository,
            onExclusionsChanged = { mediaInfrastructure.sectionAccessChecker.invalidateCache() },
            onServerActivated = { record ->
                val adapter = mediaServerRegistry.runtimeForServerId(record.id)?.adapter
                if (adapter?.mediaRequests != null) {
                    onMediaRequestSourceActivated()
                }
                if (adapter?.mediaIssues != null) {
                    onReportedIssueSourceActivated()
                }
            },
            probeRateLimiter = adminProbeRateLimiter,
        )
    val plexTvAllowedOrigins = setOfNotNull(ServerOrigin.fromHttpUrl(appConfig.mediaServers.plexTvBaseUrl))
    val plexOAuthHttpClient =
        LazyCloseableHttpClient {
            createPlexHttpClient(
                engine = mediaInfrastructure.mediaServerHttpEngine.engine,
                allowedOrigins = plexTvAllowedOrigins,
            )
        }.also { cleanup.registerCloseable("plex-oauth-http-client", it) }
    val plexOAuthService =
        createPlexOAuthService(
            appConfig = appConfig,
            plexOAuthHttpClient = plexOAuthHttpClient,
            mediaServerHttpEngine = mediaInfrastructure.mediaServerHttpEngine,
            appVersion = appVersion,
            onboardingService = mediaServerOnboardingService,
            probeRateLimiter = adminProbeRateLimiter,
        )
    val jellyfinQuickConnectService =
        jellyfinQuickConnectServiceOverride
            ?: JellyfinQuickConnectService(
                encryptionKey = appConfig.security.encryptionKey,
                quickConnectClient = mediaInfrastructure.jellyfinQuickConnectClient,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                onboarding = mediaServerOnboardingService,
                probeRateLimiter = adminProbeRateLimiter,
            )
    return CoreOnboardingBundle(
        mediaServerStatusService = mediaServerStatusService,
        mediaServerOnboardingService = mediaServerOnboardingService,
        plexOAuthHttpClient = plexOAuthHttpClient,
        plexOAuthService = plexOAuthService,
        jellyfinQuickConnectService = jellyfinQuickConnectService,
    )
}

private fun createCoreCatalogBundle(
    persistenceRuntime: PersistenceRuntime,
    analyticsRuntime: AnalyticsRuntime,
    mediaInfrastructure: MediaServerInfrastructure,
    mediaRequestContextResolver: MediaSeerrContextResolver,
    reportedIssueQueryService: ReportedIssueQueryService?,
): CoreCatalogBundle {
    val mediaServerRegistry = mediaInfrastructure.mediaServerRegistry
    val sectionAccessChecker = mediaInfrastructure.sectionAccessChecker
    return CoreCatalogBundle(
        libraryQueryService =
            LibraryQueryService(
                libraryRepository = persistenceRuntime.libraryRepository,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                statsCache = analyticsRuntime.statsCache,
                libraryBundleRepository = persistenceRuntime.libraryBundleRepository,
                historyReadRepository = persistenceRuntime.historyReadRepository,
                sectionAccessChecker = sectionAccessChecker,
                featurePolicy = mediaServerRegistry.featurePolicy,
            ),
        libraryExclusionService =
            LibraryExclusionService(
                mediaServerRegistry = mediaServerRegistry,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                libraryRepository = persistenceRuntime.libraryRepository,
                libraryExclusionRepository = persistenceRuntime.libraryExclusionRepository,
                libraryBundleRepository = persistenceRuntime.libraryBundleRepository,
                onExclusionsChanged = { sectionAccessChecker.invalidateCache() },
            ),
        libraryBundleService =
            LibraryBundleService(
                libraryBundleRepository = persistenceRuntime.libraryBundleRepository,
                libraryRepository = persistenceRuntime.libraryRepository,
                libraryExclusionRepository = persistenceRuntime.libraryExclusionRepository,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                featurePolicy = mediaServerRegistry.featurePolicy,
            ),
        mediaDetailsService =
            MediaDetailsService(
                adapterResolver = mediaServerRegistry,
                playbackHistoryRepository = persistenceRuntime.historyReadRepository,
                libraryRepository = persistenceRuntime.libraryRepository,
                sectionAccessChecker = sectionAccessChecker,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                userRepository = persistenceRuntime.userRepository,
                authAccountRepository = persistenceRuntime.accountRepository,
                seerrContextResolver = mediaRequestContextResolver,
                reportedIssueQueryService = reportedIssueQueryService,
                featurePolicy = mediaServerRegistry.featurePolicy,
            ),
        tautulliCompatService =
            createTautulliCompatService(
                playbackHistoryRepository = persistenceRuntime.historyReadRepository,
                userRepository = persistenceRuntime.userRepository,
                libraryRepository = persistenceRuntime.libraryRepository,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                mediaServerRegistry = mediaServerRegistry,
                authAccountRepository = persistenceRuntime.accountRepository,
                activeSessionRepository = mediaInfrastructure.liveActiveSessionRepository,
            ),
    )
}

@Suppress("LongParameterList")
private fun createCoreSyncServices(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
    authRuntime: AuthRuntime,
    analyticsRuntime: AnalyticsRuntime,
    mediaInfrastructure: MediaServerInfrastructure,
    integrationRuntime: IntegrationRuntime?,
    streamControlService: StreamControlService,
    webhookBundle: WebhookServicesBundle,
    releaseCheckService: ReleaseCheckService,
    versionTelemetryService: VersionTelemetryService,
    databaseBackupService: DatabaseBackupService,
    mediaRequestSyncService: MediaRequestSyncService,
    reportedIssueSyncService: ReportedIssueSyncService,
    onAutomatedJobFailed: (suspend (ScheduledJobDefinition, ScheduledJobRunRecord) -> Unit)? = null,
): SyncServices =
    createSyncServices(
        mediaServerRegistry = mediaInfrastructure.mediaServerRegistry,
        libraryRepository = persistenceRuntime.libraryRepository,
        userRepository = persistenceRuntime.userRepository,
        streamControlService = streamControlService,
        webhookSourceRunner = webhookBundle.sourceRunner,
        webhookRail = webhookBundle.rail,
        webhookDispatcher = webhookBundle.dispatcher,
        webhookScope = webhookBundle.scope,
        webhookTargetRepository = webhookBundle.targetRepository,
        scheduledJobRepository = persistenceRuntime.scheduledJobRepository,
        refreshWrappedPatterns = { analyticsRuntime.wrappedPatternsService.refreshCurrentYearSnapshots() },
        refreshPersonalHighlights = { analyticsRuntime.personalHighlightsService.refreshCurrentSnapshots() },
        runRollupMaintenance = {
            runStatsRollupMaintenance(
                playbackHistoryRepository = persistenceRuntime.playbackWriteRepository,
                optimizeQueryPlanner = persistenceRuntime.databaseHandle::optimizeQueryPlanner,
            )
        },
        releaseCheckService = releaseCheckService,
        versionTelemetryService = versionTelemetryService,
        databaseBackupService = databaseBackupService,
        backupConfig = appConfig.backup,
        onLibrarySynced = { mediaInfrastructure.sectionAccessChecker.invalidateCache() },
        onDeepLibrarySynced = {
            persistenceRuntime.personalHighlightsSnapshotRepository.deleteAll().fold(
                ifLeft = { error ->
                    coreRuntimeLogger.warn(
                        "Failed to invalidate personal highlights snapshots after deep library sync: {}",
                        error.message,
                    )
                },
                ifRight = {},
            )
            persistenceRuntime.wrappedSnapshotRepository.deleteAll().fold(
                ifLeft = { error ->
                    coreRuntimeLogger.warn(
                        "Failed to invalidate wrapped snapshots after deep library sync: {}",
                        error.message,
                    )
                },
                ifRight = {},
            )
        },
        excludedSectionsProvider = mediaInfrastructure.excludedSectionsProvider,
        sessionCleanupScopeOverride = authRuntime.sessionCleanupScope,
        sessionCleanupServiceOverride = authRuntime.sessionCleanupService,
        onAutomatedJobFailed = onAutomatedJobFailed,
        extraScheduledJobs =
            buildList {
                if (appConfig.requests.enabled) add(createMediaRequestsSyncJobDefinition(mediaRequestSyncService))
                if (appConfig.issues.enabled) add(createReportedIssuesSyncJobDefinition(reportedIssueSyncService))
                addAll(integrationRuntime?.scheduledJobs.orEmpty())
            },
    ) {
        authRuntime.emailLinker.relinkAll().fold(
            ifLeft = { error ->
                coreRuntimeLogger.warn("Linking SSO accounts by email after the user sync failed: {}", error.message)
            },
            ifRight = {},
        )
    }

private fun createReleaseCheckServices(
    appConfig: AppConfig,
    appVersion: String,
    stateRepository: ExposedReleaseCheckStateRepository,
): Pair<LazyCloseableHttpClient, ReleaseCheckService> {
    val httpClient = LazyCloseableHttpClient { createReleaseCheckHttpClient() }
    val service =
        ReleaseCheckService(
            currentVersion = appVersion,
            enabled = appConfig.updateCheck.enabled,
            httpClientProvider = { httpClient.client },
            stateRepository = stateRepository,
        )
    return httpClient to service
}

private fun createVersionTelemetryServices(
    appConfig: AppConfig,
    appVersion: String,
    stateRepository: ExposedTelemetryStateRepository,
): Pair<LazyCloseableHttpClient, VersionTelemetryService> {
    val isInMemoryDatabase =
        (appConfig.database as? DatabaseConfig.Sqlite)
            ?.let { DatabaseConfig.Sqlite.isInMemoryPath(it.path) } == true
    val httpClient = LazyCloseableHttpClient { createTelemetryHttpClient() }
    val service =
        VersionTelemetryService(
            currentVersion = appVersion,
            enabled = appConfig.telemetry.enabled,
            isInMemoryDatabase = isInMemoryDatabase,
            httpClientProvider = { httpClient.client },
            stateRepository = stateRepository,
        )
    if (service.isEnabled && !isInMemoryDatabase) {
        runBlocking<Unit> {
            val resolvedId = service.resolveInstallationId()
            coreRuntimeLogger.debug("Resolved telemetry installation id (present={})", resolvedId != null)
        }
    }
    return httpClient to service
}

private fun createMediaServerManagementService(
    appConfig: AppConfig,
    mediaInfrastructure: MediaServerInfrastructure,
    mediaServerStatusService: MediaServerStatusService,
    webhookBundle: WebhookServicesBundle,
    mediaServerRepository: MediaServerRepository,
    mediaRequestRepository: app.hononeko.miru.persistence.repository.MediaRequestRepository,
    inboundWebhookService: InboundWebhookService,
    serverInboundWebhookService: ServerInboundWebhookService,
    metricsRuntime: MetricsRuntime?,
    authRuntime: AuthRuntime,
): MediaServerManagementService =
    MediaServerManagementService(
        mediaServerRegistry = mediaInfrastructure.mediaServerRegistry,
        mediaServerRepository = mediaServerRepository,
        mediaServerStatusService = mediaServerStatusService,
        encryptionKey = appConfig.security.encryptionKey,
        onBeforeServerDisconnected = { serverType, serverId ->
            serverInboundWebhookService.cleanupAutoConfiguredWebhooksForDisconnect(serverType, serverId)
        },
        onServerDisconnected = { serverId ->
            webhookBundle.sourceRunner.onServerDisconnected(serverId)
            metricsRuntime?.service?.onServerDisconnected(serverId)
        },
        onServerRemoved = { serverId ->
            webhookBundle.sourceRunner.onServerDisconnected(serverId)
            metricsRuntime?.service?.onServerRemoved(serverId)
            webhookBundle.targetRepository.invalidateCache()
            mediaInfrastructure.sectionAccessChecker.invalidateCache()
            authRuntime.authService.invalidateAll()
        },
        onServerRemovedWithType = { serverType, serverId ->
            inboundWebhookService
                .deleteEndpointsBySource(serverType, serverId)
                .onLeft { err ->
                    coreRuntimeLogger.warn(
                        "Failed cleaning up inbound webhook endpoints for removed server {}:{}: {}",
                        serverType,
                        serverId,
                        err.message,
                    )
                }
        },
        onExternalUrlCleared = { serverId ->
            mediaRequestRepository
                .clearViewerExternalUrlByServerId(serverId, System.currentTimeMillis())
                .onLeft { err ->
                    coreRuntimeLogger.warn(
                        "Failed to reset viewer external URL opt-in for server {}: {}",
                        serverId,
                        err.message,
                    )
                }
        },
    )

internal fun createMediaRequestsSyncJobDefinition(syncService: MediaRequestSyncService): ScheduledJobDefinition =
    ScheduledJobDefinition(
        id = BuiltInScheduledJobs.MEDIA_REQUESTS_SYNC,
        name = "Media Requests Sync",
        description =
            "Synchronizes media requests from configured request sources (such as Silo and Seerr), " +
                "resolves titles against the Canonical Media Graph and Miru users, and refreshes the local cache.",
        category = "sync",
        defaultCron = "*/10 * * * *",
        defaultEnabled = true,
        defaultRunOnStartup = false,
        supportsManualRun = true,
        action = { syncService.runScheduledSync() },
    )

internal fun createReportedIssuesSyncJobDefinition(syncService: ReportedIssueSyncService): ScheduledJobDefinition =
    ScheduledJobDefinition(
        id = BuiltInScheduledJobs.REPORTED_ISSUES_SYNC,
        name = "Reported Issues Sync",
        description =
            "Synchronizes reported media issues from configured sources (such as Silo and Seerr), " +
                "resolves titles against the Canonical Media Graph and Miru users, and refreshes the local cache.",
        category = "sync",
        defaultCron = "*/15 * * * *",
        defaultEnabled = true,
        defaultRunOnStartup = false,
        supportsManualRun = true,
        action = { syncService.runScheduledSync() },
    )
