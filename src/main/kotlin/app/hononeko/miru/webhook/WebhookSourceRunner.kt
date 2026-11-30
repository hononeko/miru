package app.hononeko.miru.webhook

import app.hononeko.miru.adapter.ReconcileHealthSignal
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.session.SessionEvent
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
 * Thin background collector that connects Miru's live [sessionEvents] and [reconcileHealthSignals]
 * flows to [SessionWebhookSource] and [ServerHealthWebhookSource].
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
) {
    private val logger = LoggerFactory.getLogger(WebhookSourceRunner::class.java)
    private val lock = Any()
    private var job: Job? = null

    fun start(): Job =
        synchronized(lock) {
            job?.takeIf { it.isActive }
                ?: scope.launch(CoroutineName("webhook-sources")) { run() }.also { job = it }
        }

    suspend fun stop() {
        val current = synchronized(lock) { job.also { job = null } }
        current?.cancelAndJoin()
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
        }
    }
}
