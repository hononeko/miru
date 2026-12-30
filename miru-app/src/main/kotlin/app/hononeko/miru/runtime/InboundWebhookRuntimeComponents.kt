package app.hononeko.miru.runtime

import app.hononeko.miru.StartupCleanupStack
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.metrics.MiruMetricsTelemetry
import app.hononeko.miru.service.GenericInboundWebhookClassifier
import app.hononeko.miru.service.InboundWebhookRateLimiter
import app.hononeko.miru.service.InboundWebhookService
import app.hononeko.miru.service.MediaRequestSyncService
import app.hononeko.miru.service.ReportedIssueSyncService
import app.hononeko.miru.webhook.inbound.InboundWebhookHandler
import app.hononeko.miru.webhook.inbound.InboundWebhookMetricsListener
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import app.hononeko.miru.webhook.inbound.TriggerRelayBus
import app.hononeko.miru.webhook.inbound.engine.InboundTriggerCoordinator

internal data class InboundWebhookRuntimeComponents(
    val coordinator: InboundTriggerCoordinator,
    val rateLimiter: InboundWebhookRateLimiter,
    val service: InboundWebhookService,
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
    mediaRequestSyncService: MediaRequestSyncService,
    reportedIssueSyncService: ReportedIssueSyncService,
    leadershipState: LeadershipState,
    triggerRelayBus: TriggerRelayBus,
    metricsTelemetry: MiruMetricsTelemetry?,
    cleanup: StartupCleanupStack,
): InboundWebhookRuntimeComponents {
    val metricsListener =
        metricsTelemetry?.inboundWebhookMetricsListener() ?: InboundWebhookMetricsListener.Noop
    val coordinator =
        InboundTriggerCoordinator(
            metricsListener = metricsListener,
        )
    if (appConfig.requests.enabled) {
        coordinator.registerHandler(
            InboundWebhookTopic.MEDIA_REQUESTS,
            InboundWebhookHandler {
                mediaRequestSyncService
                    .syncAllAfterActive(shouldProceedAfterWait = coordinator::isRunning)
                    .map {}
            },
        )
    }
    if (appConfig.issues.enabled) {
        coordinator.registerHandler(
            InboundWebhookTopic.REPORTED_ISSUES,
            InboundWebhookHandler {
                reportedIssueSyncService
                    .syncAllAfterActive(shouldProceedAfterWait = coordinator::isRunning)
                    .map {}
            },
        )
    }
    val unregisterRelayListener =
        triggerRelayBus.addTriggerListener { trigger -> coordinator.submit(trigger) }
    cleanup.register("inbound-trigger-relay-unsubscribe", unregisterRelayListener)
    val rateLimiter = InboundWebhookRateLimiter()
    val service =
        InboundWebhookService(
            repository = persistenceRuntime.inboundWebhookRepository,
            triggerSink = coordinator,
            triggerRelayBus = triggerRelayBus,
            leadershipState = leadershipState,
            encryptionKey = appConfig.security.encryptionKey,
            classifiers = listOf(GenericInboundWebhookClassifier()),
            metricsListener = metricsListener,
        )
    return InboundWebhookRuntimeComponents(
        coordinator = coordinator,
        rateLimiter = rateLimiter,
        service = service,
        triggerRelayBus = triggerRelayBus,
        unregisterRelayListener = unregisterRelayListener,
    )
}
