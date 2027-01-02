package app.hononeko.miru.runtime

import app.hononeko.miru.StartupCleanupStack
import app.hononeko.miru.adapter.ServerSummary
import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.artwork.ImageTranscodeMetricsListener
import app.hononeko.miru.artwork.runtime.ArtworkProxyRuntimeOptions
import app.hononeko.miru.artwork.runtime.ArtworkProxyService
import app.hononeko.miru.artwork.runtime.NativeImageTranscoder
import app.hononeko.miru.artwork.runtime.TieredArtworkCache
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.domain.BoundedTtlCache
import app.hononeko.miru.metrics.MiruMetricsTelemetry
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.CachingWebhookTargetRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.WebhookDeliveryRepository
import app.hononeko.miru.service.WebhookService
import app.hononeko.miru.webhook.engine.DefaultWebhookContextResolver
import app.hononeko.miru.webhook.engine.RealtimeConnectionWebhookSource
import app.hononeko.miru.webhook.engine.RepositoryWebhookTargetProvider
import app.hononeko.miru.webhook.engine.ServerHealthWebhookSource
import app.hononeko.miru.webhook.engine.SessionWebhookSource
import app.hononeko.miru.webhook.engine.WebhookRail
import app.hononeko.miru.webhook.engine.WebhookSourceRunner
import app.hononeko.miru.webhook.delivery.OkHttpWebhookHttpPoster
import app.hononeko.miru.webhook.delivery.WebhookDispatcher
import app.hononeko.miru.webhook.toWebhookServerPayload
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

private const val ANONYMOUS_USER_CACHE_MAX_ENTRIES = 10_000
private const val ANONYMOUS_USER_CACHE_TTL_MS = 600_000L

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
 * Shared platform services runtime bundle (artwork caching/proxying and outbound webhooks) built
 * strictly on [PersistenceRuntime] and [MediaServerInfrastructure] so [AuthRuntime] and
 * [CoreRuntime] consume concrete instances with zero circular overrides or duplicate builders.
 */
internal class PlatformRuntime(
    val artworkCache: TieredArtworkCache,
    val artworkProxyService: ArtworkProxyService,
    val webhookBundle: WebhookServicesBundle,
) : RuntimeBundle {
    override val name: String = "platform"

    override val leaderLifecycles: List<LeaderManagedLifecycle> =
        listOf(
            leaderManagedLifecycle(
                name = "webhook-dispatcher",
                start = webhookBundle.dispatcher::start,
                stop = webhookBundle.dispatcher::stop,
            ),
            leaderManagedLifecycle(
                name = "webhook-rail",
                start = webhookBundle.rail::start,
                stop = webhookBundle.rail::stop,
            ),
            leaderManagedLifecycle(
                name = "webhook-sources",
                start = webhookBundle.sourceRunner::start,
                stop = webhookBundle.sourceRunner::stop,
            ),
        )

    override val scopeShutdownHooks: List<() -> Unit> =
        listOf { webhookBundle.scope.cancel() }

    override val closeables: List<AutoCloseable> =
        buildList {
            webhookBundle.httpPosterCloseable?.let(::add)
            add(artworkProxyService)
            add(artworkCache)
        }
}

/**
 * Builds [PlatformRuntime] once per server with exception-safe partial-initialization teardown:
 * if any later collaborator fails during construction, earlier caches, posters, and scopes close
 * cleanly in reverse order before the exception propagates.
 */
internal fun createPlatformRuntime(
    appConfig: AppConfig,
    appVersion: String,
    persistenceRuntime: PersistenceRuntime,
    mediaInfrastructure: MediaServerInfrastructure,
    adminProbeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    metricsTelemetry: MiruMetricsTelemetry? = null,
): PlatformRuntime {
    val cleanup = StartupCleanupStack()
    return try {
        val imageTranscoder =
            NativeImageTranscoder.tryLoad(
                configuredPath = appConfig.artworkCache.imageLibPath,
                metricsListener = metricsTelemetry?.imageTranscodeMetricsListener() ?: ImageTranscodeMetricsListener.NO_OP,
            )
        val artworkCache =
            TieredArtworkCache.fromConfig(
                appConfig = appConfig,
                metricsListener = metricsTelemetry?.artworkCacheMetricsListener(),
            )
        cleanup.registerCloseable("artwork-cache", artworkCache)
        val artworkProxyService =
            ArtworkProxyService(
                adapterResolver = mediaInfrastructure.mediaServerRegistry,
                userRepository = persistenceRuntime.userRepository,
                libraryRepository = persistenceRuntime.libraryRepository,
                sectionAccessChecker = mediaInfrastructure.sectionAccessChecker,
                authAccountRepository = persistenceRuntime.accountRepository,
                imageTranscoder = imageTranscoder,
                tieredCache = artworkCache,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                runtimeOptions = ArtworkProxyRuntimeOptions.fromConfig(appConfig.artworkCache),
            )
        cleanup.registerCloseable("artwork-proxy-service", artworkProxyService)
        val webhookBundle =
            createWebhookServices(
                targetRepository = persistenceRuntime.webhookTargetRepository,
                deliveryRepository = persistenceRuntime.webhookDeliveryRepository,
                mediaServerRegistry = mediaInfrastructure.mediaServerRegistry,
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                userRepository = persistenceRuntime.userRepository,
                playbackHistoryRepository = persistenceRuntime.historyReadRepository,
                appConfig = appConfig,
                appVersion = appVersion,
                authAccountRepository = persistenceRuntime.accountRepository,
                probeRateLimiter = adminProbeRateLimiter,
                cleanup = cleanup,
            )
        PlatformRuntime(
            artworkCache = artworkCache,
            artworkProxyService = artworkProxyService,
            webhookBundle = webhookBundle,
        )
    } catch (t: Throwable) {
        cleanup.cleanupAll(phase = "platform runtime initialization failure")
        throw t
    }
}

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
    cleanup: StartupCleanupStack? = null,
): WebhookServicesBundle {
    val localCleanup = cleanup ?: StartupCleanupStack()
    return try {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("outbound-webhooks"))
        localCleanup.registerScope("webhook-scope", scope)
        val httpPoster = OkHttpWebhookHttpPoster()
        localCleanup.registerCloseable("webhook-http-poster", httpPoster)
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
        val anonymousUserCache =
            BoundedTtlCache<String, Boolean>(
                maxEntries = ANONYMOUS_USER_CACHE_MAX_ENTRIES,
                defaultTtlMs = ANONYMOUS_USER_CACHE_TTL_MS,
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
                    anonymousUserCache.get(uid)
                        ?: run {
                            val user = userRepository.findById(uid).getOrNull() ?: return@run false
                            val anonymous = ViewerIdentity.isAnonymousStorageId(user.externalUserId)
                            anonymousUserCache.put(uid, anonymous)
                            anonymous
                        }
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
                enabledFeatures = appConfig.enabledFeatures(),
            )
        WebhookServicesBundle(
            scope = scope,
            targetRepository = targetRepository,
            dispatcher = dispatcher,
            rail = rail,
            sourceRunner = sourceRunner,
            service = service,
            httpPosterCloseable = httpPoster,
        )
    } catch (t: Throwable) {
        if (cleanup == null) {
            localCleanup.cleanupAll(phase = "webhook services initialization failure")
        }
        throw t
    }
}
