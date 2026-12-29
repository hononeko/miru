package app.hononeko.miru.webhook.engine

import app.hononeko.miru.adapter.RealtimeConnectionSignal
import app.hononeko.miru.adapter.ReconcileHealthSignal
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.session.event.SessionEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import org.slf4j.LoggerFactory

/**
 * Thin background collector that connects Miru's live [sessionEvents], [reconcileHealthSignals],
 * and [realtimeConnectionSignals] flows to [SessionWebhookSource], [ServerHealthWebhookSource],
 * and [RealtimeConnectionWebhookSource].
 *
 * Direct event producers (such as [app.hononeko.miru.service.StreamControlService]) emit straight onto
 * [WebhookEmitter] and do not need to be wired through this runner.
 */
class WebhookSourceRunner(
    private val sessionEvents: SharedFlow<SessionEvent>,
    private val currentSessionsProvider: suspend () -> List<ActiveSessionRecord>,
    private val reconcileHealthSignals: SharedFlow<ReconcileHealthSignal>,
    private val sessionSource: SessionWebhookSource,
    private val healthSource: ServerHealthWebhookSource,
    private val scope: CoroutineScope,
    private val realtimeConnectionSignals: SharedFlow<RealtimeConnectionSignal>? = null,
    private val realtimeConnectionSource: RealtimeConnectionWebhookSource? = null,
) {
    private val logger = LoggerFactory.getLogger(WebhookSourceRunner::class.java)
    private val lock = Any()
    private var job: Job? = null

    fun start(): Job =
        synchronized(lock) {
            job?.takeIf { it.isActive }
                ?: scope.launch(CoroutineName("webhook-sources")) { run() }.also { job = it }
        }

    suspend fun onServerDisconnected(serverId: String) {
        healthSource.clearServerState(serverId)
        realtimeConnectionSource?.clearServerState(serverId)
    }

    suspend fun stop() {
        val current = synchronized(lock) { job.also { job = null } }
        current?.cancelAndJoin()
        realtimeConnectionSource?.stop()
    }

    private suspend fun run() {
        supervisorScope {
            launch(CoroutineName("webhook-source-sessions")) {
                sessionEvents.collect { event ->
                    try {
                        sessionSource.onSessionEvent(event, currentSessionsProvider())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.warn("Webhook session source failed for {}: {}", event.key, e.message)
                    }
                }
            }
            launch(CoroutineName("webhook-source-health")) {
                reconcileHealthSignals.collect { signal ->
                    try {
                        healthSource.onHealthSignal(signal)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.warn("Webhook server health source failed: {}", e.message)
                    }
                }
            }
            val rtSignals = realtimeConnectionSignals
            val rtSource = realtimeConnectionSource
            if (rtSignals != null && rtSource != null) {
                launch(CoroutineName("webhook-source-realtime")) {
                    rtSignals.collect { signal ->
                        try {
                            rtSource.onSignal(signal)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logger.warn("Webhook realtime connection source failed: {}", e.message)
                        }
                    }
                }
            }
        }
    }
}
