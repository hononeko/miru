package app.hononeko.miru.notification.engine

import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.notification.NotificationAudience
import app.hononeko.miru.notification.NotificationCatalog
import app.hononeko.miru.notification.NotificationDeliveryPolicyEvaluator
import app.hononeko.miru.notification.NotificationRoutingMetricsListener
import app.hononeko.miru.notification.NotificationRoutingOutcome
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationBus
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.sanitized
import app.hononeko.miru.persistence.model.isUnclaimed
import app.hononeko.miru.persistence.repository.AccountNotificationPreferencesRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.NotificationPolicyRepository
import arrow.core.Either
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = LoggerFactory.getLogger(PolicyEnforcingNotificationEmitter::class.java)
private const val DEFAULT_ROUTER_QUEUE_CAPACITY = 512
private val DEFAULT_ROUTER_STOP_TIMEOUT: Duration = 1.seconds

/**
 * Authoritative, non-blocking server-side notification policy router placed upstream of
 * [UserNotificationBus] so SSE fan-out, reconnect replay buffers, and [WebPushDispatcher]
 * never receive admin-disabled or user-muted notifications.
 *
 * Fails closed (drops and records [NotificationRoutingOutcome.DROPPED_ERROR]) whenever policy
 * or preference persistence reads return an error.
 */
class PolicyEnforcingNotificationEmitter(
    private val delegateBus: UserNotificationBus,
    private val policyRepository: NotificationPolicyRepository,
    private val preferencesRepository: AccountNotificationPreferencesRepository,
    private val scope: CoroutineScope,
    private val metricsListener: NotificationRoutingMetricsListener = NotificationRoutingMetricsListener.Noop,
    private val queueCapacity: Int = DEFAULT_ROUTER_QUEUE_CAPACITY,
    private val stopTimeout: Duration = DEFAULT_ROUTER_STOP_TIMEOUT,
    private val accountRepository: AuthAccountRepository? = null,
) : UserNotificationEmitter,
    RealtimeLifecycle {
    private val lifecycleLock = Any()

    @Volatile
    private var activeQueue: Channel<UserNotification>? = null
    private var workerJob: Job? = null

    private fun createChannel(): Channel<UserNotification> =
        Channel(
            capacity = queueCapacity,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
            onUndeliveredElement = { dropped ->
                logger.warn(
                    "Notification router queue overflow; dropping notification {}",
                    kv("topic", dropped.topic.wireValue),
                )
                metricsListener.onRouted(dropped.topic, NotificationRoutingOutcome.DROPPED_OVERFLOW)
            },
        )

    override fun start() {
        synchronized(lifecycleLock) {
            if (workerJob?.isActive == true) return
            val channel = createChannel()
            activeQueue = channel
            workerJob =
                scope.launch(
                    context = CoroutineName("notification-policy-router"),
                    start = CoroutineStart.UNDISPATCHED,
                ) {
                    for (notification in channel) {
                        processNotification(notification)
                    }
                }
        }
    }

    override suspend fun stop() {
        val (channel, worker) =
            synchronized(lifecycleLock) {
                val ch = activeQueue
                val job = workerJob
                activeQueue = null
                workerJob = null
                ch to job
            }
        channel?.close()
        if (worker != null) {
            val drained =
                withTimeoutOrNull(stopTimeout) {
                    worker.join()
                    true
                } ?: false
            if (!drained) {
                logger.warn(
                    "Timed out draining notification policy router after {}; cancelling worker",
                    stopTimeout,
                )
                worker.cancel()
                worker.join()
            }
        }
    }

    override fun emit(notification: UserNotification) {
        val sanitized = notification.sanitized(assignedId = "") ?: return
        val channel = activeQueue ?: return
        val result = channel.trySend(sanitized)
        if (result.isFailure && !result.isClosed) {
            logger.warn(
                "Notification router rejected queued notification {}",
                kv("topic", sanitized.topic.wireValue),
            )
            metricsListener.onRouted(sanitized.topic, NotificationRoutingOutcome.DROPPED_OVERFLOW)
        }
    }

    internal suspend fun processNotification(notification: UserNotification) {
        val policy =
            Either
                .catch { policyRepository.getPolicySnapshot() }
                .fold(
                    ifLeft = { err ->
                        logFailClosedError(notification, "policy read threw", err.message)
                        return
                    },
                    ifRight = { result ->
                        result.fold(
                            ifLeft = { err ->
                                logFailClosedError(notification, "policy read failed", err.message)
                                return
                            },
                            ifRight = { it },
                        )
                    },
                )
        val prefs =
            Either
                .catch { preferencesRepository.getPreferences(notification.targetAccountId) }
                .fold(
                    ifLeft = { err ->
                        logFailClosedError(notification, "preferences read threw", err.message)
                        return
                    },
                    ifRight = { result ->
                        result.fold(
                            ifLeft = { err ->
                                logFailClosedError(notification, "preferences read failed", err.message)
                                return
                            },
                            ifRight = { it },
                        )
                    },
                )

        val descriptor = NotificationCatalog.descriptorFor(notification.topic)
        if (accountRepository != null && descriptor.audience == NotificationAudience.ADMIN) {
            val account =
                Either
                    .catch { accountRepository.findById(notification.targetAccountId) }
                    .fold(
                        ifLeft = { err ->
                            logFailClosedError(notification, "account role check threw", err.message)
                            return
                        },
                        ifRight = { result ->
                            result.fold(
                                ifLeft = { err ->
                                    logFailClosedError(notification, "account role check failed", err.message)
                                    return
                                },
                                ifRight = { it },
                            )
                        },
                    )
            val resolvedRole =
                account
                    ?.takeIf { !it.disabled && !it.isUnclaimed() }
                    ?.let { MiruRole.entries.firstOrNull { role -> role.name.equals(it.role, ignoreCase = true) } }
            if (resolvedRole == null || !descriptor.isVisibleTo(resolvedRole)) {
                metricsListener.onRouted(notification.topic, NotificationRoutingOutcome.SUPPRESSED_POLICY)
                logger.debug(
                    "Suppressed admin-audience notification for ineligible account {}",
                    kv("topic", notification.topic.wireValue),
                )
                return
            }
        }
        val savedUserMode = prefs.topicModes[notification.topic]
        val evaluation =
            NotificationDeliveryPolicyEvaluator.evaluate(
                descriptor = descriptor,
                policy = policy,
                savedUserMode = savedUserMode,
                requestedChannels = notification.channels,
            )
        metricsListener.onRouted(notification.topic, evaluation.outcome)

        if (evaluation.effectiveChannels.isNotEmpty()) {
            delegateBus.emit(notification.copy(channels = evaluation.effectiveChannels))
        } else {
            logger.debug(
                "Suppressed notification {} {}",
                kv("topic", notification.topic.wireValue),
                kv("outcome", evaluation.outcome.wireValue),
            )
        }
    }

    private fun logFailClosedError(
        notification: UserNotification,
        reason: String,
        errorMessage: String?,
    ) {
        logger.warn(
            "Dropping notification fail-closed ({}) {}: {}",
            reason,
            kv("topic", notification.topic.wireValue),
            errorMessage ?: "unknown error",
        )
        metricsListener.onRouted(notification.topic, NotificationRoutingOutcome.DROPPED_ERROR)
    }
}
