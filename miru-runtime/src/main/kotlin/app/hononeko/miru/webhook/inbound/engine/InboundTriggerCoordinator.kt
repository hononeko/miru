package app.hononeko.miru.webhook.inbound.engine

import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.webhook.inbound.InboundTriggerOutcome
import app.hononeko.miru.webhook.inbound.InboundTriggerSink
import app.hononeko.miru.webhook.inbound.InboundWebhookHandler
import app.hononeko.miru.webhook.inbound.InboundWebhookMetricsListener
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import app.hononeko.miru.webhook.inbound.InboundWebhookTrigger
import app.hononeko.miru.webhook.inbound.TriggerSubmissionResult
import arrow.core.Either
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Coalescing key isolating trigger bursts per topic and optional source binding. */
data class TriggerCoalescingKey(
    val topic: InboundWebhookTopic,
    val sourceType: String? = null,
    val sourceInstanceId: String? = null,
)

/**
 * Leader-managed coalescing and backpressure engine for inbound webhook triggers.
 *
 * Implements an explicit `IDLE -> SCHEDULED -> RUNNING -> COOLDOWN` per-key state machine:
 * - Fixed leading-edge batch window ([debounceDelay], non-resetting) prevents debounce starvation.
 * - Post-completion cooldown ([minCooldown]) gives slow or degraded upstreams a recovery window.
 * - Trailing-edge `dirty` flag transitions directly `COOLDOWN(dirty=true) -> RUNNING` without
 *   double-waiting, guaranteeing at least one execution starts after the latest accepted trigger.
 * - Bounded tracked keys ([maxTrackedKeys]) fall back deterministically onto topic-global keys
 *   `(topic, null, null)` so memory stays strictly bounded with zero dropped nudges.
 * - Restartable across HA leader step-down and re-acquisition; [stop] cancels pending timers
 *   immediately and drains in-flight handlers before returning.
 */
@Suppress("LongParameterList")
class InboundTriggerCoordinator(
    initialHandlers: Map<InboundWebhookTopic, List<InboundWebhookHandler>> = emptyMap(),
    private val debounceDelay: Duration = DEFAULT_DEBOUNCE_DELAY,
    private val minCooldown: Duration = DEFAULT_MIN_COOLDOWN,
    private val maxTrackedKeys: Int = DEFAULT_MAX_TRACKED_KEYS,
    maxConcurrentHandlers: Int = DEFAULT_MAX_CONCURRENT_HANDLERS,
    private val maxConflictRetries: Int = DEFAULT_MAX_CONFLICT_RETRIES,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val metricsListener: InboundWebhookMetricsListener = InboundWebhookMetricsListener.Noop,
    private val nanoClock: () -> Long = System::nanoTime,
) : RealtimeLifecycle,
    InboundTriggerSink {
    init {
        require(!debounceDelay.isNegative()) { "debounceDelay must be >= 0" }
        require(!minCooldown.isNegative()) { "minCooldown must be >= 0" }
        require(maxTrackedKeys >= 1) { "maxTrackedKeys must be >= 1" }
        require(maxConcurrentHandlers >= 1) { "maxConcurrentHandlers must be >= 1" }
        require(maxConflictRetries >= 0) { "maxConflictRetries must be >= 0" }
    }

    private enum class KeyPhase {
        SCHEDULED,
        RUNNING,
        COOLDOWN,
    }

    private class KeyEntry(
        var phase: KeyPhase,
        var latestTrigger: InboundWebhookTrigger,
        var dirty: Boolean = false,
        var consecutiveConflicts: Int = 0,
        var activeJob: Job? = null,
    )

    private val logger = LoggerFactory.getLogger(InboundTriggerCoordinator::class.java)
    private val handlersByTopic = ConcurrentHashMap<InboundWebhookTopic, CopyOnWriteArrayList<InboundWebhookHandler>>()
    private val handlerSemaphore = Semaphore(maxConcurrentHandlers)

    private val stateLock = Any()
    private val entries = LinkedHashMap<TriggerCoalescingKey, KeyEntry>()
    private var running: Boolean = false
    private var lifecycleJob: Job? = null
    private var timerJob: Job? = null
    private var handlerJob: Job? = null
    private var timerScope: CoroutineScope? = null
    private var handlerScope: CoroutineScope? = null

    init {
        for ((topic, topicHandlers) in initialHandlers) {
            if (topicHandlers.isNotEmpty()) {
                handlersByTopic.computeIfAbsent(topic) { CopyOnWriteArrayList() }.addAll(topicHandlers)
            }
        }
    }

    fun registerHandler(
        topic: InboundWebhookTopic,
        handler: InboundWebhookHandler,
    ) {
        handlersByTopic.computeIfAbsent(topic) { CopyOnWriteArrayList() }.add(handler)
    }

    override fun start() {
        synchronized(stateLock) {
            if (running) return
            val root = SupervisorJob()
            val timers = SupervisorJob(root)
            val handlers = SupervisorJob(root)
            lifecycleJob = root
            timerJob = timers
            handlerJob = handlers
            timerScope = CoroutineScope(timers + dispatcher + CoroutineName("inbound-trigger-timers"))
            val handlerExceptionLogger =
                CoroutineExceptionHandler { _, throwable ->
                    logger.error(
                        "Uncaught fatal error in inbound webhook handler coroutine: {}",
                        throwable.message ?: throwable::class.simpleName,
                        throwable,
                    )
                }
            handlerScope =
                CoroutineScope(handlers + dispatcher + CoroutineName("inbound-trigger-handlers") + handlerExceptionLogger)
            running = true
        }
    }

    override suspend fun stop() {
        val activeTimerJob: Job?
        val activeHandlerJob: Job?
        val activeLifecycleJob: Job?
        synchronized(stateLock) {
            if (!running && lifecycleJob == null) return
            running = false
            activeTimerJob = timerJob
            activeHandlerJob = handlerJob
            activeLifecycleJob = lifecycleJob
            timerJob = null
            handlerJob = null
            lifecycleJob = null
            timerScope = null
            handlerScope = null
            // Cancel pending debounce/cooldown timers immediately so no new executions launch during drain.
            activeTimerJob?.cancel()
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                entry.dirty = false
                if (entry.phase != KeyPhase.RUNNING) {
                    iterator.remove()
                }
            }
        }
        try {
            activeTimerJob?.cancelAndJoin()
            activeHandlerJob?.children?.toList()?.forEach { child -> child.join() }
        } finally {
            withContext(NonCancellable) {
                activeLifecycleJob?.cancelAndJoin()
                synchronized(stateLock) {
                    entries.clear()
                }
            }
        }
    }

    override fun submit(trigger: InboundWebhookTrigger): TriggerSubmissionResult {
        synchronized(stateLock) {
            val activeTimerScope = timerScope
            if (!running || activeTimerScope == null) {
                return TriggerSubmissionResult.NOT_RUNNING
            }
            if (handlersFor(trigger.topic).isEmpty()) {
                metricsListener.onTriggerOutcome(trigger.topic, InboundTriggerOutcome.DROPPED_NO_HANDLER)
                return TriggerSubmissionResult.NO_HANDLER
            }
            val requestedKey =
                TriggerCoalescingKey(
                    topic = trigger.topic,
                    sourceType = trigger.sourceType,
                    sourceInstanceId = trigger.sourceInstanceId,
                )
            val (effectiveKey, effectiveTrigger) = resolveEffectiveKey(requestedKey, trigger)
            val existing = entries[effectiveKey]
            if (existing == null) {
                val created = KeyEntry(phase = KeyPhase.SCHEDULED, latestTrigger = effectiveTrigger)
                entries[effectiveKey] = created
                created.activeJob =
                    activeTimerScope.launch {
                        delay(debounceDelay)
                        onDebounceFired(effectiveKey)
                    }
                return TriggerSubmissionResult.ACCEPTED
            }

            existing.latestTrigger = effectiveTrigger
            existing.consecutiveConflicts = 0
            if (existing.phase != KeyPhase.SCHEDULED) {
                existing.dirty = true
            }
            metricsListener.onTriggerOutcome(trigger.topic, InboundTriggerOutcome.COALESCED)
            return TriggerSubmissionResult.ACCEPTED
        }
    }

    fun isRunning(): Boolean = synchronized(stateLock) { running }

    internal fun trackedKeyCount(): Int = synchronized(stateLock) { entries.size }

    private fun resolveEffectiveKey(
        requestedKey: TriggerCoalescingKey,
        trigger: InboundWebhookTrigger,
    ): Pair<TriggerCoalescingKey, InboundWebhookTrigger> {
        if (requestedKey in entries || entries.size < maxTrackedKeys) {
            return requestedKey to trigger
        }
        metricsListener.onTriggerOutcome(trigger.topic, InboundTriggerOutcome.OVERFLOW_FALLBACK)
        val globalKey = TriggerCoalescingKey(topic = trigger.topic, sourceType = null, sourceInstanceId = null)
        val globalTrigger = trigger.copy(sourceType = null, sourceInstanceId = null)
        return globalKey to globalTrigger
    }

    private fun onDebounceFired(key: TriggerCoalescingKey) {
        synchronized(stateLock) {
            val activeHandlerScope = handlerScope
            if (!running || activeHandlerScope == null) return
            val entry = entries[key] ?: return
            if (entry.phase != KeyPhase.SCHEDULED) return
            launchExecutionLocked(key, entry, activeHandlerScope)
        }
    }

    private fun launchExecutionLocked(
        key: TriggerCoalescingKey,
        entry: KeyEntry,
        activeHandlerScope: CoroutineScope,
    ) {
        entry.phase = KeyPhase.RUNNING
        entry.dirty = false
        val triggerToRun = entry.latestTrigger
        entry.activeJob =
            activeHandlerScope.launch {
                executeHandlers(key, triggerToRun)
            }
    }

    private suspend fun executeHandlers(
        key: TriggerCoalescingKey,
        trigger: InboundWebhookTrigger,
    ) {
        var completedNormally = false
        var hadRetryableConflict = false
        try {
            handlerSemaphore.withPermit {
                val snapshot = handlersFor(trigger.topic)
                if (snapshot.isEmpty()) {
                    metricsListener.onTriggerOutcome(trigger.topic, InboundTriggerOutcome.DROPPED_NO_HANDLER)
                    return@withPermit
                }
                for (handler in snapshot) {
                    if (invokeHandler(handler, trigger)) {
                        hadRetryableConflict = true
                    }
                }
            }
            completedNormally = true
        } finally {
            if (!completedNormally) {
                synchronized(stateLock) { entries.remove(key) }
            }
        }
        onExecutionCompleted(key, trigger, hadRetryableConflict)
    }

    /** Returns `true` when the handler returned [MiruError.Conflict] (another sync is currently running). */
    private suspend fun invokeHandler(
        handler: InboundWebhookHandler,
        trigger: InboundWebhookTrigger,
    ): Boolean {
        val startNanos = nanoClock()
        val invocation = Either.catch { handler.handle(trigger) }
        val elapsedNanos = (nanoClock() - startNanos).coerceAtLeast(0L)
        metricsListener.onTriggerExecutionDuration(trigger.topic, elapsedNanos)
        return invocation.fold(
            ifLeft = { throwable ->
                logger.warn(
                    "Inbound webhook handler threw for topic={} endpointId={}: {}",
                    trigger.topic.wireValue,
                    trigger.endpointId,
                    throwable.message ?: throwable::class.simpleName,
                )
                metricsListener.onTriggerOutcome(trigger.topic, InboundTriggerOutcome.FAILED)
                false
            },
            ifRight = { handlerResult ->
                handlerResult.fold(
                    ifLeft = { error ->
                        if (error is MiruError.Conflict) {
                            true
                        } else {
                            logger.warn(
                                "Inbound webhook handler failed for topic={} endpointId={}: {}",
                                trigger.topic.wireValue,
                                trigger.endpointId,
                                error.message,
                            )
                            metricsListener.onTriggerOutcome(trigger.topic, InboundTriggerOutcome.FAILED)
                            false
                        }
                    },
                    ifRight = {
                        metricsListener.onTriggerOutcome(trigger.topic, InboundTriggerOutcome.SUCCEEDED)
                        false
                    },
                )
            },
        )
    }

    private fun onExecutionCompleted(
        key: TriggerCoalescingKey,
        trigger: InboundWebhookTrigger,
        hadRetryableConflict: Boolean,
    ) {
        var conflictExhausted = false
        var deferredAttempt = 0
        synchronized(stateLock) {
            val activeTimerScope = timerScope
            if (!running || activeTimerScope == null) {
                entries.remove(key)
                return
            }
            val entry = entries[key] ?: return
            if (hadRetryableConflict) {
                if (entry.consecutiveConflicts < maxConflictRetries) {
                    entry.consecutiveConflicts += 1
                    deferredAttempt = entry.consecutiveConflicts
                    entry.dirty = true
                } else {
                    conflictExhausted = true
                }
            } else {
                entry.consecutiveConflicts = 0
            }
            entry.phase = KeyPhase.COOLDOWN
            entry.activeJob =
                activeTimerScope.launch {
                    delay(minCooldown)
                    onCooldownExpired(key)
                }
        }
        if (deferredAttempt > 0) {
            logger.info(
                "Inbound webhook sync deferred because another sync is running (topic={} endpointId={} attempt={}/{})",
                trigger.topic.wireValue,
                trigger.endpointId,
                deferredAttempt,
                maxConflictRetries,
            )
            metricsListener.onTriggerOutcome(trigger.topic, InboundTriggerOutcome.COALESCED)
        } else if (conflictExhausted) {
            logger.warn(
                "Inbound webhook sync exhausted conflict retries for topic={} endpointId={} after {} attempts",
                trigger.topic.wireValue,
                trigger.endpointId,
                maxConflictRetries,
            )
            metricsListener.onTriggerOutcome(trigger.topic, InboundTriggerOutcome.FAILED)
        }
    }

    private fun onCooldownExpired(key: TriggerCoalescingKey) {
        synchronized(stateLock) {
            if (!running) {
                entries.remove(key)
                return
            }
            val entry = entries[key] ?: return
            if (entry.phase != KeyPhase.COOLDOWN) return
            if (entry.dirty) {
                val activeHandlerScope = handlerScope
                if (activeHandlerScope == null) {
                    entries.remove(key)
                    return
                }
                launchExecutionLocked(key, entry, activeHandlerScope)
            } else {
                entries.remove(key)
            }
        }
    }

    private fun handlersFor(topic: InboundWebhookTopic): List<InboundWebhookHandler> =
        handlersByTopic[topic]?.toList().orEmpty()

    companion object {
        val DEFAULT_DEBOUNCE_DELAY: Duration = 2.seconds
        val DEFAULT_MIN_COOLDOWN: Duration = 5.seconds
        const val DEFAULT_MAX_TRACKED_KEYS: Int = 512
        const val DEFAULT_MAX_CONCURRENT_HANDLERS: Int = 4
        const val DEFAULT_MAX_CONFLICT_RETRIES: Int = 6
    }
}
