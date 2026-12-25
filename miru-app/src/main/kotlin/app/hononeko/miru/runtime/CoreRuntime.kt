package app.hononeko.miru.runtime

import app.hononeko.miru.CoreServiceWiring
import app.hononeko.miru.MetricsRuntime
import app.hononeko.miru.NamedShutdownTask
import app.hononeko.miru.SyncServices
import app.hononeko.miru.WebhookServicesBundle
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.analytics.service.LibraryQueryService
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.artwork.runtime.ArtworkProxyService
import app.hononeko.miru.artwork.runtime.TieredArtworkCache
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.createCoreServiceWiring
import app.hononeko.miru.createMediaServerManagementService
import app.hononeko.miru.createMetricsRuntime
import app.hononeko.miru.metrics.MiruMetricsTelemetry
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.scheduler.ScheduledJobService
import app.hononeko.miru.service.DatabaseBackupService
import app.hononeko.miru.service.JellyfinQuickConnectService
import app.hononeko.miru.service.LibraryBundleService
import app.hononeko.miru.service.LibraryExclusionService
import app.hononeko.miru.service.MediaDetailsService
import app.hononeko.miru.service.MediaSectionAccessChecker
import app.hononeko.miru.service.MediaSeerrContextResolver
import app.hononeko.miru.service.MediaServerManagementService
import app.hononeko.miru.service.MediaServerOnboardingService
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.service.PlexOAuthService
import app.hononeko.miru.service.ReleaseCheckService
import app.hononeko.miru.service.SeerrRequestSyncService
import app.hononeko.miru.service.StreamControlService
import app.hononeko.miru.service.StreamGuardrailRunner
import app.hononeko.miru.service.TautulliCompatService
import app.hononeko.miru.service.VersionTelemetryService
import app.hononeko.miru.session.LiveActiveSessionRepository
import arrow.core.Either
import kotlinx.coroutines.CoroutineScope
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
 * Core domain runtime bundle owning media server HTTP/realtime orchestration, live sessions,
 * guardrails, outbound webhooks, artwork proxy, library/media/compat services, scheduled jobs,
 * metrics runtime, and unified leader/shutdown/close lifecycle hooks.
 */
internal class CoreRuntime(
    val wiring: CoreServiceWiring,
    val mediaServerManagementService: MediaServerManagementService,
    val metricsRuntime: MetricsRuntime?,
) : RuntimeBundle {
    override val name: String = "core"

    val mediaServerHttpEngine: SharedMediaServerHttpEngine
        get() = wiring.mediaServerHttpEngine

    val mediaServerRegistry: MediaServerRegistry
        get() = wiring.mediaServerRegistry

    val mediaServerStatusService: MediaServerStatusService
        get() = wiring.mediaServerStatusService

    val mediaServerOnboardingService: MediaServerOnboardingService
        get() = wiring.mediaServerOnboardingService

    val plexOAuthService: PlexOAuthService
        get() = wiring.plexOAuthService

    val jellyfinQuickConnectService: JellyfinQuickConnectService
        get() = wiring.jellyfinQuickConnectService

    val artworkCache: TieredArtworkCache
        get() = wiring.artworkCache

    val artworkProxyService: ArtworkProxyService
        get() = wiring.artworkProxyService

    val sectionAccessChecker: MediaSectionAccessChecker
        get() = wiring.sectionAccessChecker

    val liveActiveSessionRepository: LiveActiveSessionRepository
        get() = wiring.liveActiveSessionRepository

    val streamsAndUsersService: StreamsAndUsersService
        get() = wiring.streamsAndUsersService

    val streamControlService: StreamControlService
        get() = wiring.streamControlService

    val libraryQueryService: LibraryQueryService
        get() = wiring.libraryQueryService

    val libraryExclusionService: LibraryExclusionService
        get() = wiring.libraryExclusionService

    val libraryBundleService: LibraryBundleService
        get() = wiring.libraryBundleService

    val webhookBundle: WebhookServicesBundle
        get() = wiring.webhookBundle

    val mediaDetailsService: MediaDetailsService
        get() = wiring.mediaDetailsService

    val tautulliCompatService: TautulliCompatService
        get() = wiring.tautulliCompatService

    val releaseCheckService: ReleaseCheckService
        get() = wiring.releaseCheckService

    val versionTelemetryService: VersionTelemetryService
        get() = wiring.versionTelemetryService

    val databaseBackupService: DatabaseBackupService
        get() = wiring.databaseBackupService

    val syncServices: SyncServices
        get() = wiring.syncServices

    val streamGuardrailRunner: StreamGuardrailRunner?
        get() = wiring.syncServices.streamGuardrailRunner

    val scheduledJobService: ScheduledJobService?
        get() = wiring.syncServices.scheduledJobService

    override val cacheInvalidatables: List<CacheInvalidatable> =
        listOf(
            CacheInvalidatable { wiring.mediaServerRegistry.invalidateSummaries() },
            CacheInvalidatable { wiring.liveActiveSessionRepository.invalidateCache() },
            CacheInvalidatable { wiring.sectionAccessChecker.invalidateCache() },
        )

    override val leaderLifecycles: List<LeaderManagedLifecycle> =
        buildList {
            add(
                leaderManagedLifecycle(
                    name = "realtime-pipeline",
                    realtime = wiring.mediaServerRegistry,
                    start = wiring.mediaServerRegistry::start,
                    stop = wiring.mediaServerRegistry::stop,
                ),
            )
            wiring.syncServices.streamGuardrailRunner?.let { runner ->
                add(leaderManagedLifecycle("stream-guardrail-runner", start = runner::start, stop = runner::stop))
            }
            wiring.syncServices.webhookDispatcher?.let { dispatcher ->
                add(leaderManagedLifecycle("webhook-dispatcher", start = dispatcher::start, stop = dispatcher::stop))
            }
            wiring.syncServices.webhookRail?.let { rail ->
                add(leaderManagedLifecycle("webhook-rail", start = rail::start, stop = rail::stop))
            }
            wiring.syncServices.webhookSourceRunner?.let { sources ->
                add(leaderManagedLifecycle("webhook-sources", start = sources::start, stop = sources::stop))
            }
            wiring.syncServices.scheduledJobService?.let { scheduler ->
                add(leaderManagedLifecycle("scheduled-jobs", start = scheduler::start, stop = scheduler::stop))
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
            add { wiring.syncServices.libraryCollectorScope.cancel() }
            add {
                drainCoroutineScope(
                    scope = wiring.syncServices.userSyncScope,
                    budget = USER_SYNC_SCOPE_DRAIN_BUDGET,
                    label = "media user sync",
                )
            }
            wiring.syncServices.guardrailScope?.let { scope -> add { scope.cancel() } }
            wiring.syncServices.webhookScope?.let { scope -> add { scope.cancel() } }
            wiring.syncServices.scheduledJobScope?.let { scope -> add { scope.cancel() } }
            metricsRuntime?.scope?.let { scope -> add { scope.cancel() } }
            metricsRuntime?.dedicatedServer?.let { server ->
                add {
                    Either
                        .catch { server.stop(CORE_METRICS_SERVER_STOP_GRACE_MS, CORE_METRICS_SERVER_STOP_TIMEOUT_MS) }
                        .onLeft { err ->
                            coreRuntimeLogger.warn(
                                "Failed to stop Prometheus metrics listener on shutdown: {}",
                                err.message,
                            )
                        }
                }
            }
        }

    override val closeables: List<AutoCloseable> =
        buildList {
            add(wiring.mediaServerStatusService)
            add(wiring.plexOAuthHttpClient)
            add(
                AutoCloseable {
                    runBlocking {
                        withTimeoutOrNull(QUICK_CONNECT_CLEANUP_TIMEOUT_MS) {
                            wiring.jellyfinQuickConnectService.cleanupPendingAttempts()
                        }
                    }
                },
            )
            add(wiring.jellyfinQuickConnectHttpClient)
            add(wiring.mediaServerHttpEngine)
            add(wiring.releaseCheckHttpClient)
            add(wiring.telemetryHttpClient)
            add(wiring.artworkProxyService)
            add(wiring.artworkCache)
            metricsRuntime?.service?.let { service ->
                add(AutoCloseable { service.close() })
            }
        }
}

internal data class PrebuiltCoreComponents(
    val mediaInfrastructure: MediaServerInfrastructure? = null,
    val artworkCache: TieredArtworkCache? = null,
    val artworkProxyService: ArtworkProxyService? = null,
    val webhookBundle: WebhookServicesBundle? = null,
    val userSyncScope: CoroutineScope? = null,
    val metricsTelemetry: MiruMetricsTelemetry? = null,
)

internal fun createCoreRuntime(
    appConfig: AppConfig,
    appVersion: String,
    persistenceRuntime: PersistenceRuntime,
    authRuntime: AuthRuntime,
    analyticsRuntime: AnalyticsRuntime,
    isLeader: () -> Boolean,
    mediaServerHttpEngine: SharedMediaServerHttpEngine = SharedMediaServerHttpEngine(),
    seerrRequestSyncService: SeerrRequestSyncService? = null,
    mediaSeerrContextResolver: MediaSeerrContextResolver? = null,
    extraScheduledJobs: List<ScheduledJobDefinition> = emptyList(),
    prebuilt: PrebuiltCoreComponents = PrebuiltCoreComponents(),
): CoreRuntime {
    val wiring =
        createCoreServiceWiring(
            appConfig = appConfig,
            appVersion = appVersion,
            databaseHandle = persistenceRuntime.databaseHandle,
            mediaServerRepository = persistenceRuntime.mediaServerRepository,
            userRepository = persistenceRuntime.userRepository,
            playbackWriteRepository = persistenceRuntime.playbackWriteRepository,
            historyReadRepository = persistenceRuntime.historyReadRepository,
            sessionRepository = persistenceRuntime.sessionRepository,
            emailLinker = authRuntime.emailLinker,
            accountRepository = persistenceRuntime.accountRepository,
            onExpiredSessionsCleaned = { nowMs -> authRuntime.authService.evictExpiredSessions(nowMs) },
            onAccountProfileChanged = { accountId ->
                authRuntime.authService.invalidateAccount(accountId)
                persistenceRuntime.identityCache.invalidate()
            },
            isCacheActive = isLeader,
            transactionRunner = persistenceRuntime.transactionRunner,
            refreshWrappedPatterns = { analyticsRuntime.wrappedPatternsService.refreshCurrentYearSnapshots() },
            refreshPersonalHighlights = { analyticsRuntime.personalHighlightsService.refreshCurrentSnapshots() },
            onDeepLibrarySynced = {
                persistenceRuntime.personalHighlightsSnapshotRepository.deleteAll().onLeft { error ->
                    coreRuntimeLogger.warn(
                        "Failed to invalidate personal highlights snapshots after deep library sync: {}",
                        error.message,
                    )
                }
                persistenceRuntime.wrappedSnapshotRepository.deleteAll().onLeft { error ->
                    coreRuntimeLogger.warn(
                        "Failed to invalidate wrapped snapshots after deep library sync: {}",
                        error.message,
                    )
                }
            },
            statsCache = analyticsRuntime.statsCache,
            libraryRepository = persistenceRuntime.libraryRepository,
            libraryExclusionRepository = persistenceRuntime.libraryExclusionRepository,
            libraryBundleRepository = persistenceRuntime.libraryBundleRepository,
            identityCache = persistenceRuntime.identityCache,
            sessionCleanupScopeOverride = authRuntime.sessionCleanupScope,
            sessionCleanupServiceOverride = authRuntime.sessionCleanupService,
            activeSessionRepositoryOverride = persistenceRuntime.activeSessionRepository,
            scheduledJobRepositoryOverride = persistenceRuntime.scheduledJobRepository,
            releaseCheckStateRepositoryOverride = persistenceRuntime.releaseCheckStateRepository,
            telemetryStateRepositoryOverride = persistenceRuntime.telemetryStateRepository,
            backupSettingsRepositoryOverride = persistenceRuntime.backupSettingsRepository,
            backupS3ConfigRepositoryOverride = persistenceRuntime.backupS3ConfigRepository,
            guardrailRuleRepositoryOverride = persistenceRuntime.guardrailRuleRepository,
            streamTerminationAuditRepositoryOverride = persistenceRuntime.streamTerminationAuditRepository,
            webhookTargetRepositoryOverride = persistenceRuntime.webhookTargetRepository,
            webhookDeliveryRepositoryOverride = persistenceRuntime.webhookDeliveryRepository,
            mediaServerHttpEngineOverride = mediaServerHttpEngine,
            seerrRequestSyncService = seerrRequestSyncService,
            mediaSeerrContextResolver = mediaSeerrContextResolver,
            extraScheduledJobs = extraScheduledJobs,
            adminProbeRateLimiter = authRuntime.adminProbeRateLimiter,
            prebuilt = prebuilt,
        )
    val metricsRuntime =
        createMetricsRuntime(
            appConfig = appConfig,
            libraryRepository = wiring.libraryRepository,
            mediaServerRepository = persistenceRuntime.mediaServerRepository,
            mediaServerRegistry = wiring.mediaServerRegistry,
            librarySyncEvents = wiring.mediaServerRegistry.librarySyncEvents(),
            artworkCacheStatsProvider = wiring.artworkCache::statsFor,
            statsCacheBytesProvider = analyticsRuntime.statsCache::sizeBytes,
            statsCacheEntriesProvider = analyticsRuntime.statsCache::entryCount,
            metricsTelemetry = prebuilt.metricsTelemetry,
        )
    val mediaServerManagementService =
        createMediaServerManagementService(
            appConfig = appConfig,
            wiring = wiring,
            mediaServerRepository = persistenceRuntime.mediaServerRepository,
            metricsRuntime = metricsRuntime,
            authService = authRuntime.authService,
        )
    return CoreRuntime(
        wiring = wiring,
        mediaServerManagementService = mediaServerManagementService,
        metricsRuntime = metricsRuntime,
    )
}
