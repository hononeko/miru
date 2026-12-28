package app.hononeko.miru.runtime

import app.hononeko.miru.LazyCloseableHttpClient
import app.hononeko.miru.MetricsRuntime
import app.hononeko.miru.NamedShutdownTask
import app.hononeko.miru.SyncServices
import app.hononeko.miru.adapter.ServerSummary
import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.analytics.service.LibraryQueryService
import app.hononeko.miru.analytics.service.RequestFunnelService
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.artwork.ImageTranscodeMetricsListener
import app.hononeko.miru.artwork.runtime.ArtworkProxyRuntimeOptions
import app.hononeko.miru.artwork.runtime.ArtworkProxyService
import app.hononeko.miru.artwork.runtime.NativeImageTranscoder
import app.hononeko.miru.artwork.runtime.TieredArtworkCache
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.createDatabaseBackupService
import app.hononeko.miru.createMetricsRuntime
import app.hononeko.miru.createPlexOAuthService
import app.hononeko.miru.createS3BackupClient
import app.hononeko.miru.createStreamsAndUsersService
import app.hononeko.miru.createSyncServices
import app.hononeko.miru.createTautulliCompatService
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.metrics.MiruMetricsTelemetry
import app.hononeko.miru.notification.UserNotificationBus
import app.hononeko.miru.notification.WebPushDispatcher
import app.hononeko.miru.notification.WebPushPoster
import app.hononeko.miru.notification.delivery.OkHttpWebPushHttpPoster
import app.hononeko.miru.persistence.exposed.ExposedReleaseCheckStateRepository
import app.hononeko.miru.persistence.exposed.ExposedTelemetryStateRepository
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.CachingWebhookTargetRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.WebhookDeliveryRepository
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.scheduler.builtin.BuiltInScheduledJobs
import app.hononeko.miru.scheduler.builtin.runStatsRollupMaintenance
import app.hononeko.miru.service.DatabaseBackupService
import app.hononeko.miru.service.JellyfinQuickConnectService
import app.hononeko.miru.service.LibraryBundleService
import app.hononeko.miru.service.LibraryExclusionService
import app.hononeko.miru.service.MediaDetailsService
import app.hononeko.miru.service.MediaRequestConfigService
import app.hononeko.miru.service.MediaRequestQueryService
import app.hononeko.miru.service.MediaRequestSyncService
import app.hononeko.miru.service.MediaRequestTriageService
import app.hononeko.miru.service.MediaSeerrContextResolver
import app.hononeko.miru.service.MediaServerManagementService
import app.hononeko.miru.service.MediaServerOnboardingService
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.service.PlexOAuthService
import app.hononeko.miru.service.ReleaseCheckService
import app.hononeko.miru.service.StreamControlService
import app.hononeko.miru.service.TautulliCompatService
import app.hononeko.miru.service.VersionTelemetryService
import app.hononeko.miru.service.WebPushService
import app.hononeko.miru.service.WebhookService
import app.hononeko.miru.service.ZombieRequestService
import app.hononeko.miru.service.http.ReleaseCheckService
import app.hononeko.miru.service.http.VersionTelemetryService
import app.hononeko.miru.service.http.createReleaseCheckHttpClient
import app.hononeko.miru.service.http.createTelemetryHttpClient
import app.hononeko.miru.webhook.DefaultWebhookContextResolver
import app.hononeko.miru.webhook.RealtimeConnectionWebhookSource
import app.hononeko.miru.webhook.RepositoryWebhookTargetProvider
import app.hononeko.miru.webhook.ServerHealthWebhookSource
import app.hononeko.miru.webhook.SessionWebhookSource
import app.hononeko.miru.webhook.WebhookRail
import app.hononeko.miru.webhook.WebhookSourceRunner
import app.hononeko.miru.webhook.delivery.OkHttpWebhookHttpPoster
import app.hononeko.miru.webhook.delivery.WebhookDispatcher
import app.hononeko.miru.webhook.toWebhookServerPayload
import arrow.core.Either
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

internal data class WebhookServicesBundle(
    val scope: CoroutineScope,
    val targetRepository: CachingWebhookTargetRepository,
    val dispatcher: WebhookDispatcher,
    val rail: WebhookRail,
    val sourceRunner: WebhookSourceRunner,
    val service: WebhookService,
    val httpPosterCloseable: AutoCloseable? = null,
)

/**
 * Optional prebuilt collaborators and targeted test overrides for [createCoreRuntime].
 */
internal data class CoreRuntimeOverrides(
    val artworkCache: TieredArtworkCache? = null,
    val artworkProxyService: ArtworkProxyService? = null,
    val webhookBundle: WebhookServicesBundle? = null,
    val userSyncScope: CoroutineScope? = null,
    val metricsTelemetry: MiruMetricsTelemetry? = null,
    val jellyfinQuickConnectService: JellyfinQuickConnectService? = null,
    val activeSessionRepository: ActiveSessionRepository? = null,
    val userNotificationBus: UserNotificationBus? = null,
    val webPushPoster: WebPushPoster? = null,
    val extraScheduledJobs: List<ScheduledJobDefinition> = emptyList(),
)

/**
 * Core domain runtime bundle owning media server HTTP/realtime orchestration, live sessions,
 * guardrails, outbound webhooks, artwork proxy, library/media/compat services, scheduled jobs,
 * metrics runtime, and unified leader/shutdown/close lifecycle hooks.
 */
@Suppress("LongParameterList")
internal class CoreRuntime(
    val mediaInfrastructure: MediaServerInfrastructure,
    val mediaServerStatusService: MediaServerStatusService,
    val mediaServerOnboardingService: MediaServerOnboardingService,
    val mediaServerManagementService: MediaServerManagementService,
    val plexOAuthHttpClient: LazyCloseableHttpClient,
    val plexOAuthService: PlexOAuthService,
    val jellyfinQuickConnectService: JellyfinQuickConnectService,
    val artworkCache: TieredArtworkCache,
    val artworkProxyService: ArtworkProxyService,
    val streamsAndUsersService: StreamsAndUsersService,
    val streamControlService: StreamControlService,
    val libraryQueryService: LibraryQueryService,
    val libraryExclusionService: LibraryExclusionService,
    val libraryBundleService: LibraryBundleService,
    val webhookBundle: WebhookServicesBundle,
    val webhookHttpPoster: AutoCloseable? = null,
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
    val userNotificationBus: UserNotificationBus = UserNotificationBus(),
    val webPushService: WebPushService? = null,
    val webPushDispatcher: WebPushDispatcher? = null,
    private val webPushPosterCloseable: AutoCloseable? = null,
    private val webPushScope: CoroutineScope? = null,
    val canonicalRequestSourceRegistry: CanonicalRequestSourceRegistry? = null,
    val canonicalIssueSourceRegistry: CanonicalIssueSourceRegistry? = null,
    val mediaRequestSyncService: MediaRequestSyncService? = null,
    val mediaRequestQueryService: MediaRequestQueryService? = null,
    val mediaRequestTriageService: MediaRequestTriageService? = null,
    val mediaRequestConfigService: MediaRequestConfigService? = null,
    val zombieRequestService: ZombieRequestService? = null,
    val requestFunnelService: RequestFunnelService? = null,
) : RuntimeBundle {
    override val name: String = "core"

    override val cacheInvalidatables: List<CacheInvalidatable> =
        listOf(
            CacheInvalidatable { mediaInfrastructure.mediaServerRegistry.invalidateSummaries() },
            CacheInvalidatable { mediaInfrastructure.liveActiveSessionRepository.invalidateCache() },
            CacheInvalidatable { mediaInfrastructure.sectionAccessChecker.invalidateCache() },
            CacheInvalidatable { userNotificationBus.clear() },
            CacheInvalidatable { webPushService?.invalidateCache() },
        )

    override val leaderLifecycles: List<LeaderManagedLifecycle> =
        buildList {
            add(
                leaderManagedLifecycle(
                    name = "realtime-pipeline",
                    start = mediaInfrastructure.mediaServerRegistry::start,
                    stop = mediaInfrastructure.mediaServerRegistry::stop,
                ),
            )
            syncServices.streamGuardrailRunner?.let { runner ->
                add(leaderManagedLifecycle("stream-guardrail-runner", start = runner::start, stop = runner::stop))
            }
            syncServices.webhookDispatcher?.let { dispatcher ->
                add(leaderManagedLifecycle("webhook-dispatcher", start = dispatcher::start, stop = dispatcher::stop))
            }
            syncServices.webhookRail?.let { rail ->
                add(leaderManagedLifecycle("webhook-rail", start = rail::start, stop = rail::stop))
            }
            syncServices.webhookSourceRunner?.let { sources ->
                add(leaderManagedLifecycle("webhook-sources", start = sources::start, stop = sources::stop))
            }
            syncServices.scheduledJobService?.let { scheduler ->
                add(leaderManagedLifecycle("scheduled-jobs", start = scheduler::start, stop = scheduler::stop))
            }
            webPushDispatcher?.let { dispatcher ->
                add(leaderManagedLifecycle("web-push-dispatcher", start = dispatcher::start, stop = dispatcher::stop))
            }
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
            syncServices.webhookScope?.let { scope -> add { scope.cancel() } }
            syncServices.scheduledJobScope?.let { scope -> add { scope.cancel() } }
            webPushScope?.let { scope -> add { scope.cancel() } }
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
            add(mediaInfrastructure.jellyfinQuickConnectHttpClient)
            add(mediaInfrastructure.mediaServerHttpEngine)
            add(releaseCheckHttpClient)
            add(telemetryHttpClient)
            s3BackupClient?.let(::add)
            webhookHttpPoster?.let(::add)
            webPushPosterCloseable?.let(::add)
            add(artworkProxyService)
            add(artworkCache)
            metricsRuntime?.service?.let { service ->
                add(AutoCloseable { service.close() })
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

@Suppress("LongMethod")
internal fun createCoreRuntime(
    appConfig: AppConfig,
    appVersion: String,
    persistenceRuntime: PersistenceRuntime,
    authRuntime: AuthRuntime,
    analyticsRuntime: AnalyticsRuntime,
    mediaInfrastructure: MediaServerInfrastructure,
    integrationRuntime: IntegrationRuntime? = null,
    overrides: CoreRuntimeOverrides = CoreRuntimeOverrides(),
): CoreRuntime {
    val mediaServerRegistry = mediaInfrastructure.mediaServerRegistry
    val liveActiveSessionRepository = mediaInfrastructure.liveActiveSessionRepository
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
        )
    val mediaRequestQueryService =
        MediaRequestQueryService(
            sourceRegistry = canonicalRequestSourceRegistry,
            mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
            mediaServerRepository = persistenceRuntime.mediaServerRepository,
            userRepository = persistenceRuntime.userRepository,
            authAccountRepository = persistenceRuntime.accountRepository,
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
        )
    val mediaRequestConfigService =
        MediaRequestConfigService(
            sourceRegistry = canonicalRequestSourceRegistry,
            mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
            usesManagedRealtimeKeyProvider = { serverId ->
                mediaServerRegistry.runtimeForServerId(serverId)?.usesManagedRealtimeCredential() == true ||
                    mediaServerRegistry.runtimes.any { runtime ->
                        runtime.cachedServerIdOrNull() == serverId && runtime.usesManagedRealtimeCredential()
                    }
            },
            onConfigChanged = { analyticsRuntime.invalidateCaches() },
        )
    val zombieRequestService =
        ZombieRequestService(
            externalIntegrationRepository = persistenceRuntime.externalIntegrationRepository,
            seerrRequestRepository = persistenceRuntime.seerrRequestRepository,
            mediaServerRepository = persistenceRuntime.mediaServerRepository,
            userRepository = persistenceRuntime.userRepository,
            authAccountRepository = persistenceRuntime.accountRepository,
            mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
            canonicalRequestSourceRegistry = canonicalRequestSourceRegistry,
        )
    val requestFunnelService =
        RequestFunnelService(
            externalIntegrationRepository = persistenceRuntime.externalIntegrationRepository,
            seerrRequestRepository = persistenceRuntime.seerrRequestRepository,
            mediaServerRepository = persistenceRuntime.mediaServerRepository,
            userRepository = persistenceRuntime.userRepository,
            authAccountRepository = persistenceRuntime.accountRepository,
            statsCache = analyticsRuntime.statsCache,
            sectionAccessCheckerProvider = { mediaInfrastructure.sectionAccessChecker },
            mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
            canonicalRequestSourceRegistry = canonicalRequestSourceRegistry,
        )
    val mediaRequestContextResolver =
        MediaSeerrContextResolver(
            externalIntegrationRepository = persistenceRuntime.externalIntegrationRepository,
            seerrRequestRepository = persistenceRuntime.seerrRequestRepository,
            userRepository = persistenceRuntime.userRepository,
            authAccountRepository = persistenceRuntime.accountRepository,
            seerrIntegrationEnabled = integrationRuntime?.seerrEnabled == true,
            mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
            canonicalRequestSourceRegistry = canonicalRequestSourceRegistry,
        )

    val onboarding =
        createCoreOnboardingBundle(
            appConfig = appConfig,
            appVersion = appVersion,
            persistenceRuntime = persistenceRuntime,
            authRuntime = authRuntime,
            mediaInfrastructure = mediaInfrastructure,
            overrides = overrides,
        )
    val (artworkCache, artworkProxyService) =
        createCoreArtworkComponents(
            appConfig = appConfig,
            persistenceRuntime = persistenceRuntime,
            mediaInfrastructure = mediaInfrastructure,
            overrides = overrides,
        )
    val webhookBundle =
        overrides.webhookBundle
            ?: createWebhookServices(
                targetRepository = persistenceRuntime.webhookTargetRepository,
                deliveryRepository = persistenceRuntime.webhookDeliveryRepository,
                mediaServerRegistry = mediaServerRegistry,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                userRepository = persistenceRuntime.userRepository,
                playbackHistoryRepository = persistenceRuntime.historyReadRepository,
                appConfig = appConfig,
                appVersion = appVersion,
                authAccountRepository = persistenceRuntime.accountRepository,
                probeRateLimiter = authRuntime.adminProbeRateLimiter,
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
            activeSessionRepository = overrides.activeSessionRepository ?: liveActiveSessionRepository,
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
            overrides = overrides,
        )
    val mediaServerManagementService =
        createMediaServerManagementService(
            appConfig = appConfig,
            mediaInfrastructure = mediaInfrastructure,
            mediaServerStatusService = onboarding.mediaServerStatusService,
            webhookBundle = webhookBundle,
            mediaServerRepository = persistenceRuntime.mediaServerRepository,
            mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
            metricsRuntime = operations.metricsRuntime,
            authRuntime = authRuntime,
        )

    val webPush = createCoreWebPushComponents(appConfig, persistenceRuntime, overrides)
    return CoreRuntime(
        mediaInfrastructure = mediaInfrastructure,
        mediaServerStatusService = onboarding.mediaServerStatusService,
        mediaServerOnboardingService = onboarding.mediaServerOnboardingService,
        mediaServerManagementService = mediaServerManagementService,
        plexOAuthHttpClient = onboarding.plexOAuthHttpClient,
        plexOAuthService = onboarding.plexOAuthService,
        jellyfinQuickConnectService = onboarding.jellyfinQuickConnectService,
        artworkCache = artworkCache,
        artworkProxyService = artworkProxyService,
        streamsAndUsersService = streamsAndUsersService,
        streamControlService = streamControlService,
        libraryQueryService = catalog.libraryQueryService,
        libraryExclusionService = catalog.libraryExclusionService,
        libraryBundleService = catalog.libraryBundleService,
        webhookBundle = webhookBundle,
        webhookHttpPoster = webhookBundle.httpPosterCloseable,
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
        userNotificationBus = webPush.bus,
        webPushService = webPush.service,
        webPushDispatcher = webPush.dispatcher,
        webPushPosterCloseable = webPush.posterCloseable,
        webPushScope = webPush.scope,
        canonicalRequestSourceRegistry = canonicalRequestSourceRegistry,
        canonicalIssueSourceRegistry = canonicalIssueSourceRegistry,
        mediaRequestSyncService = mediaRequestSyncService,
        mediaRequestQueryService = mediaRequestQueryService,
        mediaRequestTriageService = mediaRequestTriageService,
        mediaRequestConfigService = mediaRequestConfigService,
        zombieRequestService = zombieRequestService,
        requestFunnelService = requestFunnelService,
    )
}

private data class CoreWebPushComponents(
    val bus: UserNotificationBus,
    val service: WebPushService,
    val dispatcher: WebPushDispatcher?,
    val posterCloseable: AutoCloseable?,
    val scope: CoroutineScope?,
)

private fun createCoreWebPushComponents(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
    overrides: CoreRuntimeOverrides,
): CoreWebPushComponents {
    val bus = overrides.userNotificationBus ?: UserNotificationBus()
    val service =
        WebPushService(
            repository = persistenceRuntime.webPushRepository,
            config = appConfig.webPush,
            encryptionKey = appConfig.security.encryptionKey,
        )
    val scope =
        if (service.isAvailable) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("web-push-dispatcher"))
        } else {
            null
        }
    val ownedPoster = if (scope != null && overrides.webPushPoster == null) OkHttpWebPushHttpPoster() else null
    val effectivePoster = overrides.webPushPoster ?: ownedPoster
    val dispatcher =
        if (scope != null && effectivePoster != null) {
            WebPushDispatcher(
                notificationBus = bus,
                webPushService = service,
                poster = effectivePoster,
                scope = scope,
            )
        } else {
            null
        }
    return CoreWebPushComponents(bus = bus, service = service, dispatcher = dispatcher, posterCloseable = ownedPoster, scope = scope)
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
    overrides: CoreRuntimeOverrides,
): CoreOperationsBundle {
    val mediaServerRegistry = mediaInfrastructure.mediaServerRegistry
    val (releaseCheckHttpClient, releaseCheckService) =
        createReleaseCheckServices(appConfig, appVersion, persistenceRuntime.releaseCheckStateRepository)
    val (telemetryHttpClient, versionTelemetryService) =
        createVersionTelemetryServices(appConfig, appVersion, persistenceRuntime.telemetryStateRepository)
    val s3BackupClient = createS3BackupClient()
    val databaseBackupService =
        createDatabaseBackupService(
            appConfig = appConfig,
            appVersion = appVersion,
            databaseHandle = persistenceRuntime.databaseHandle,
            settingsRepository = persistenceRuntime.backupSettingsRepository,
            s3ConfigRepository = persistenceRuntime.backupS3ConfigRepository,
            s3Client = s3BackupClient,
            webhookEmitter = webhookBundle.rail,
            metricsListener = overrides.metricsTelemetry?.backupMetricsListener() ?: BackupMetricsListener.Noop,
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
            overrides = overrides,
        )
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
            metricsTelemetry = overrides.metricsTelemetry,
        )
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

private fun createCoreOnboardingBundle(
    appConfig: AppConfig,
    appVersion: String,
    persistenceRuntime: PersistenceRuntime,
    authRuntime: AuthRuntime,
    mediaInfrastructure: MediaServerInfrastructure,
    overrides: CoreRuntimeOverrides,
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
        )
    val mediaServerOnboardingService =
        MediaServerOnboardingService(
            mediaServerRegistry = mediaServerRegistry,
            mediaServerRepository = persistenceRuntime.mediaServerRepository,
            encryptionKey = appConfig.security.encryptionKey,
            libraryExclusionRepository = persistenceRuntime.libraryExclusionRepository,
            onExclusionsChanged = { mediaInfrastructure.sectionAccessChecker.invalidateCache() },
            probeRateLimiter = adminProbeRateLimiter,
        )
    val plexTvAllowedOrigins = setOfNotNull(ServerOrigin.fromHttpUrl(appConfig.mediaServers.plexTvBaseUrl))
    val plexOAuthHttpClient =
        LazyCloseableHttpClient {
            createPlexHttpClient(
                engine = mediaInfrastructure.mediaServerHttpEngine.engine,
                allowedOrigins = plexTvAllowedOrigins,
            )
        }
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
        overrides.jellyfinQuickConnectService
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

private fun createCoreArtworkComponents(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
    mediaInfrastructure: MediaServerInfrastructure,
    overrides: CoreRuntimeOverrides,
): Pair<TieredArtworkCache, ArtworkProxyService> {
    val artworkCache =
        overrides.artworkCache
            ?: TieredArtworkCache.fromConfig(
                appConfig = appConfig,
                metricsListener = overrides.metricsTelemetry?.artworkCacheMetricsListener(),
            )
    val artworkProxyService =
        overrides.artworkProxyService
            ?: ArtworkProxyService(
                adapterResolver = mediaInfrastructure.mediaServerRegistry,
                userRepository = persistenceRuntime.userRepository,
                libraryRepository = persistenceRuntime.libraryRepository,
                sectionAccessChecker = mediaInfrastructure.sectionAccessChecker,
                authAccountRepository = persistenceRuntime.accountRepository,
                imageTranscoder =
                    NativeImageTranscoder.tryLoad(
                        configuredPath = appConfig.artworkCache.imageLibPath,
                        metricsListener =
                            overrides.metricsTelemetry?.imageTranscodeMetricsListener()
                                ?: ImageTranscodeMetricsListener.NO_OP,
                    ),
                tieredCache = artworkCache,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                runtimeOptions = ArtworkProxyRuntimeOptions.fromConfig(appConfig.artworkCache),
            )
    return artworkCache to artworkProxyService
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
    overrides: CoreRuntimeOverrides,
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
        sessionRepository = persistenceRuntime.sessionRepository,
        onExpiredSessionsCleaned = { nowMs -> authRuntime.authService.evictExpiredSessions(nowMs) },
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
        userSyncScopeOverride = overrides.userSyncScope,
        extraScheduledJobs =
            listOf(createMediaRequestsSyncJobDefinition(mediaRequestSyncService)) +
                integrationRuntime?.scheduledJobs.orEmpty() +
                overrides.extraScheduledJobs,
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
    metricsRuntime: MetricsRuntime?,
    authRuntime: AuthRuntime,
): MediaServerManagementService =
    MediaServerManagementService(
        mediaServerRegistry = mediaInfrastructure.mediaServerRegistry,
        mediaServerRepository = mediaServerRepository,
        mediaServerStatusService = mediaServerStatusService,
        encryptionKey = appConfig.security.encryptionKey,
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

@Suppress("LongParameterList")
internal fun createWebhookServices(
    targetRepository: CachingWebhookTargetRepository,
    deliveryRepository: WebhookDeliveryRepository,
    mediaServerRegistry: MediaServerRegistry,
    mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    playbackHistoryRepository: HistoryReadRepository,
    appConfig: AppConfig,
    appVersion: String,
    authAccountRepository: AuthAccountRepository?,
    probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
): WebhookServicesBundle {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("outbound-webhooks"))
    val httpPoster = OkHttpWebhookHttpPoster()
    val dispatcher =
        WebhookDispatcher(
            deliveryRepository = deliveryRepository,
            encryptionKey = appConfig.security.encryptionKey,
            appVersion = appVersion,
            scope = scope,
            httpPoster = httpPoster,
        )
    val defaultServerSummary: suspend () -> ServerSummary? = {
        mediaServerRegistry.runtimes.firstNotNullOfOrNull { it.currentServerSummary() }
    }
    val contextResolver =
        DefaultWebhookContextResolver(
            userRepository = userRepository,
            authAccountRepository = authAccountRepository,
            serverSummaryById = { sid -> mediaServerRegistry.serverSummaryById(sid) },
            defaultServerSummary = defaultServerSummary,
        )
    val rail =
        WebhookRail(
            targetProvider = RepositoryWebhookTargetProvider(targetRepository),
            contextResolver = contextResolver,
            deliverySink = dispatcher,
            scope = scope,
        )
    val sessionSource =
        SessionWebhookSource(
            rail = rail,
            watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
            deviceSeenChecker = { uid, machineId ->
                val user = userRepository.findById(uid).getOrNull()
                if (
                    user != null &&
                    (
                        ViewerIdentity.isAnonymousStorageId(user.externalUserId) ||
                            !mediaServerRegistry.capabilitiesForServer(user.serverId).supportsUserIdentity
                    )
                ) {
                    null
                } else {
                    playbackHistoryRepository.hasUserSeenDevice(uid, machineId).getOrNull()
                }
            },
            supportsUserIdentityProvider = { serverId ->
                mediaServerRegistry.capabilitiesForServer(serverId).supportsUserIdentity
            },
            isAnonymousUserProvider = { uid ->
                userRepository.findById(uid).getOrNull()?.let { ViewerIdentity.isAnonymousStorageId(it.externalUserId) } == true
            },
        )
    val healthSource = ServerHealthWebhookSource(emitter = rail)
    val realtimeSource = RealtimeConnectionWebhookSource(emitter = rail, scope = scope)
    val sourceRunner =
        WebhookSourceRunner(
            sessionEvents = mediaServerRegistry.sessionEvents,
            currentSessionsProvider = { mediaServerRegistry.currentSessions() },
            reconcileHealthSignals = mediaServerRegistry.reconcileHealth,
            sessionSource = sessionSource,
            healthSource = healthSource,
            scope = scope,
            realtimeConnectionSignals = mediaServerRegistry.realtimeConnection,
            realtimeConnectionSource = realtimeSource,
        )
    val service =
        WebhookService(
            targetRepository = targetRepository,
            deliveryRepository = deliveryRepository,
            dispatcher = dispatcher,
            encryptionKey = appConfig.security.encryptionKey,
            serverInfoProvider = { defaultServerSummary()?.toWebhookServerPayload() },
            serverInfoByIdProvider = { sid -> mediaServerRegistry.serverSummaryById(sid)?.toWebhookServerPayload() },
            mediaServerRepository = mediaServerRepository,
            probeRateLimiter = probeRateLimiter,
        )
    return WebhookServicesBundle(
        scope = scope,
        targetRepository = targetRepository,
        dispatcher = dispatcher,
        rail = rail,
        sourceRunner = sourceRunner,
        service = service,
        httpPosterCloseable = httpPoster,
    )
}

internal fun createMediaRequestsSyncJobDefinition(syncService: MediaRequestSyncService): ScheduledJobDefinition =
    ScheduledJobDefinition(
        id = BuiltInScheduledJobs.MEDIA_REQUESTS_SYNC,
        name = "Media Requests Sync",
        description =
            "Synchronizes media requests from configured request sources (such as Silo and Seerr), " +
                "resolves titles against the Canonical Media Graph and Miru users, and refreshes the local cache.",
        category = "sync",
        defaultCron = "30 * * * *",
        defaultEnabled = true,
        defaultRunOnStartup = false,
        supportsManualRun = true,
        action = { syncService.runScheduledSync() },
    )
