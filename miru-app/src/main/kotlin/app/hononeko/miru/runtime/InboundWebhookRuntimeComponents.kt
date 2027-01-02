package app.hononeko.miru.runtime

import app.hononeko.miru.StartupCleanupStack
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.SessionReconcileTrigger
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.library.LibrarySyncTrigger
import app.hononeko.miru.metrics.MiruMetricsTelemetry
import app.hononeko.miru.service.GenericInboundWebhookClassifier
import app.hononeko.miru.service.InboundWebhookRateLimiter
import app.hononeko.miru.service.InboundWebhookService
import app.hononeko.miru.service.MediaRequestSyncService
import app.hononeko.miru.service.ReportedIssueSyncService
import app.hononeko.miru.service.SeerrInboundWebhookClassifier
import app.hononeko.miru.service.SeerrInboundWebhookService
import app.hononeko.miru.service.ServerCompanionPluginService
import app.hononeko.miru.service.ServerInboundWebhookService
import app.hononeko.miru.service.SiloInboundWebhookClassifier
import app.hononeko.miru.webhook.inbound.InboundWebhookClassifier
import app.hononeko.miru.webhook.inbound.InboundWebhookHandler
import app.hononeko.miru.webhook.inbound.InboundWebhookMetricsListener
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import app.hononeko.miru.webhook.inbound.TriggerRelayBus
import app.hononeko.miru.webhook.inbound.engine.InboundTriggerCoordinator

internal data class InboundWebhookRuntimeComponents(
    val coordinator: InboundTriggerCoordinator,
    val rateLimiter: InboundWebhookRateLimiter,
    val service: InboundWebhookService,
    val serverInboundWebhookService: ServerInboundWebhookService,
    val serverCompanionPluginService: ServerCompanionPluginService,
    val seerrInboundWebhookService: SeerrInboundWebhookService? = null,
    val triggerRelayBus: TriggerRelayBus,
    val unregisterRelayListener: () -> Unit,
) {
    fun toLeaderManagedLifecycle(): LeaderManagedLifecycle =
        // Strict ADR-006 HA ordering: start coordinator before PG LISTEN relay on leader acquire;
        // stop PG LISTEN relay before draining/stopping coordinator on step-down or shutdown.
        leaderManagedLifecycle(
            name = "inbound-webhook-receiver",
            start = {
                coordinator.start()
                triggerRelayBus.start()
            },
            stop = {
                try {
                    triggerRelayBus.stop()
                } finally {
                    coordinator.stop()
                }
            },
        )

    fun toCloseable(): AutoCloseable =
        AutoCloseable {
            unregisterRelayListener()
            triggerRelayBus.close()
        }
}

@Suppress("LongParameterList")
internal fun createInboundWebhookRuntimeComponents(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
    adapterResolver: ServerAdapterResolver,
    librarySyncTrigger: LibrarySyncTrigger,
    sessionReconcileTrigger: SessionReconcileTrigger,
    mediaRequestSyncService: MediaRequestSyncService,
    reportedIssueSyncService: ReportedIssueSyncService,
    integrationRuntime: IntegrationRuntime? = null,
    leadershipState: LeadershipState,
    triggerRelayBus: TriggerRelayBus,
    metricsTelemetry: MiruMetricsTelemetry?,
    cleanup: StartupCleanupStack,
): InboundWebhookRuntimeComponents {
    val metricsListener =
        metricsTelemetry?.inboundWebhookMetricsListener() ?: InboundWebhookMetricsListener.Noop
    val coordinator = InboundTriggerCoordinator(metricsListener = metricsListener)
    registerInboundWebhookHandlers(
        coordinator = coordinator,
        appConfig = appConfig,
        librarySyncTrigger = librarySyncTrigger,
        sessionReconcileTrigger = sessionReconcileTrigger,
        mediaRequestSyncService = mediaRequestSyncService,
        reportedIssueSyncService = reportedIssueSyncService,
    )
    val unregisterRelayListener =
        triggerRelayBus.addTriggerListener { trigger -> coordinator.submit(trigger) }
    cleanup.register("inbound-trigger-relay-unsubscribe", unregisterRelayListener)
    val rateLimiter = InboundWebhookRateLimiter()
    val enabledTopics =
        buildSet {
            add(InboundWebhookTopic.LIBRARY_CATALOG)
            add(InboundWebhookTopic.LIVE_SESSIONS)
            if (appConfig.requests.enabled) {
                add(InboundWebhookTopic.MEDIA_REQUESTS)
            }
            if (appConfig.issues.enabled) {
                add(InboundWebhookTopic.REPORTED_ISSUES)
            }
        }
    val service =
        InboundWebhookService(
            repository = persistenceRuntime.inboundWebhookRepository,
            triggerSink = coordinator,
            triggerRelayBus = triggerRelayBus,
            leadershipState = leadershipState,
            encryptionKey = appConfig.security.encryptionKey,
            classifiers = builtInInboundWebhookClassifiers(appConfig),
            metricsListener = metricsListener,
            enabledTopics = enabledTopics,
            seerrIntegrationEnabled = appConfig.integrations.seerr.enabled,
        )
    val isScopedReadOnlyKeyProvider: suspend (String, String) -> Boolean = { sourceType, sourceInstanceId ->
        isScopedReadOnlySourceKey(persistenceRuntime, sourceType, sourceInstanceId)
    }
    val serverInboundWebhookService =
        ServerInboundWebhookService(
            mediaServerRepository = persistenceRuntime.mediaServerRepository,
            adapterResolver = adapterResolver,
            inboundWebhookService = service,
            isScopedReadOnlyKeyProvider = isScopedReadOnlyKeyProvider,
            mediaRequestsEnabled = appConfig.requests.enabled,
            reportedIssuesEnabled = appConfig.issues.enabled,
        )
    val serverCompanionPluginService =
        ServerCompanionPluginService(
            mediaServerRepository = persistenceRuntime.mediaServerRepository,
            adapterResolver = adapterResolver,
            inboundWebhookService = service,
            isScopedReadOnlyKeyProvider = isScopedReadOnlyKeyProvider,
            reportedIssuesEnabled = appConfig.issues.enabled,
        )
    val seerrInboundWebhookService =
        integrationRuntime?.seerrWebhookSettingsPort?.let { seerrWebhookPort ->
            SeerrInboundWebhookService(
                externalIntegrationService = integrationRuntime.externalIntegrationService,
                seerrWebhookClient = seerrWebhookPort,
                inboundWebhookService = service,
                mediaRequestsEnabled = appConfig.requests.enabled,
                reportedIssuesEnabled = appConfig.issues.enabled,
            )
        }
    return InboundWebhookRuntimeComponents(
        coordinator = coordinator,
        rateLimiter = rateLimiter,
        service = service,
        serverInboundWebhookService = serverInboundWebhookService,
        serverCompanionPluginService = serverCompanionPluginService,
        seerrInboundWebhookService = seerrInboundWebhookService,
        triggerRelayBus = triggerRelayBus,
        unregisterRelayListener = unregisterRelayListener,
    )
}

internal fun builtInInboundWebhookClassifiers(appConfig: AppConfig): List<InboundWebhookClassifier> =
    buildList {
        add(GenericInboundWebhookClassifier())
        add(SiloInboundWebhookClassifier())
        if (appConfig.integrations.seerr.enabled) {
            add(SeerrInboundWebhookClassifier())
        }
    }

@Suppress("LongParameterList")
private fun registerInboundWebhookHandlers(
    coordinator: InboundTriggerCoordinator,
    appConfig: AppConfig,
    librarySyncTrigger: LibrarySyncTrigger,
    sessionReconcileTrigger: SessionReconcileTrigger,
    mediaRequestSyncService: MediaRequestSyncService,
    reportedIssueSyncService: ReportedIssueSyncService,
) {
    if (appConfig.requests.enabled) {
        coordinator.registerHandler(
            InboundWebhookTopic.MEDIA_REQUESTS,
            InboundWebhookHandler { trigger ->
                val sourceType = trigger.sourceType
                val sourceInstanceId = trigger.sourceInstanceId
                if (sourceType != null && sourceInstanceId != null) {
                    mediaRequestSyncService
                        .syncSourceAfterActive(
                            sourceType = sourceType,
                            sourceInstanceId = sourceInstanceId,
                            shouldProceedAfterWait = coordinator::isRunning,
                        ).map {}
                } else {
                    mediaRequestSyncService
                        .syncAllAfterActive(shouldProceedAfterWait = coordinator::isRunning)
                        .map {}
                }
            },
        )
    }
    if (appConfig.issues.enabled) {
        coordinator.registerHandler(
            InboundWebhookTopic.REPORTED_ISSUES,
            InboundWebhookHandler { trigger ->
                val sourceType = trigger.sourceType
                val sourceInstanceId = trigger.sourceInstanceId
                if (sourceType != null && sourceInstanceId != null) {
                    reportedIssueSyncService
                        .syncSourceAfterActive(
                            sourceType = sourceType,
                            sourceInstanceId = sourceInstanceId,
                            shouldProceedAfterWait = coordinator::isRunning,
                        ).map {}
                } else {
                    reportedIssueSyncService
                        .syncAllAfterActive(shouldProceedAfterWait = coordinator::isRunning)
                        .map {}
                }
            },
        )
    }
    coordinator.registerHandler(
        InboundWebhookTopic.LIBRARY_CATALOG,
        InboundWebhookHandler { trigger ->
            librarySyncTrigger
                .triggerSync(
                    deep = false,
                    sectionKey = null,
                    serverId = trigger.sourceInstanceId,
                ).map {}
        },
    )
    coordinator.registerHandler(
        InboundWebhookTopic.LIVE_SESSIONS,
        InboundWebhookHandler { trigger ->
            sessionReconcileTrigger.triggerSessionReconcile(serverId = trigger.sourceInstanceId)
        },
    )
}

private suspend fun isScopedReadOnlySourceKey(
    persistenceRuntime: PersistenceRuntime,
    sourceType: String,
    sourceInstanceId: String,
): Boolean {
    val reqReadOnly =
        persistenceRuntime.mediaRequestRepository
            .findAllSourceStatuses()
            .getOrNull()
            ?.any {
                it.sourceType.equals(sourceType, ignoreCase = true) &&
                    it.sourceInstanceId == sourceInstanceId &&
                    it.accessMode == CanonicalAccessMode.READ_ONLY
            } == true
    val issueCountsOnly =
        persistenceRuntime.reportedIssueRepository
            .findAllSourceStatuses()
            .getOrNull()
            ?.any {
                it.sourceType.equals(sourceType, ignoreCase = true) &&
                    it.sourceInstanceId == sourceInstanceId &&
                    it.accessMode == CanonicalAccessMode.COUNTS_ONLY
            } == true
    return reqReadOnly || issueCountsOnly
}
