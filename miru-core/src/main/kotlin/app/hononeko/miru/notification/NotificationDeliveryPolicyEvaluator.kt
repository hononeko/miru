package app.hononeko.miru.notification

import app.hononeko.miru.persistence.model.NotificationPolicySnapshot

/** Bounded-cardinality routing outcome emitted to metrics and structured debug/warn logs. */
enum class NotificationRoutingOutcome(
    val wireValue: String,
) {
    DELIVERED("delivered"),
    SUPPRESSED_POLICY("suppressed_policy"),
    SUPPRESSED_PREFERENCE("suppressed_preference"),
    DROPPED_ERROR("dropped_error"),
    DROPPED_OVERFLOW("dropped_overflow"),
}

/** Synchronous bounded-cardinality metrics hook for [app.hononeko.miru.notification.engine.PolicyEnforcingNotificationEmitter]. */
fun interface NotificationRoutingMetricsListener {
    fun onRouted(
        topic: NotificationTopic,
        outcome: NotificationRoutingOutcome,
    )

    companion object {
        val Noop: NotificationRoutingMetricsListener = NotificationRoutingMetricsListener { _, _ -> }
    }
}

/** Full evaluation result combining policy ceiling, personal preference clamping, and effective channels. */
data class NotificationPolicyEvaluation(
    val policyMode: NotificationDeliveryMode,
    val effectiveMode: NotificationDeliveryMode,
    val effectiveChannels: Set<NotificationChannel>,
    val clampedByPolicy: Boolean,
    val disabledByPolicy: Boolean,
    val outcome: NotificationRoutingOutcome,
)

/**
 * Pure monotonic delivery policy evaluator shared by read-time API projections and runtime dispatch.
 */
object NotificationDeliveryPolicyEvaluator {
    fun resolvePolicyMode(
        descriptor: NotificationTopicDescriptor,
        policy: NotificationPolicySnapshot,
    ): NotificationDeliveryMode =
        (policy.topicModes[descriptor.topic] ?: descriptor.defaultMode)
            .clampTo(descriptor.maxSupportedMode)

    fun evaluateMode(
        descriptor: NotificationTopicDescriptor,
        policy: NotificationPolicySnapshot,
        savedUserMode: NotificationDeliveryMode?,
    ): NotificationDeliveryMode {
        val policyMode = resolvePolicyMode(descriptor, policy)
        return (savedUserMode ?: policyMode).clampTo(policyMode)
    }

    fun evaluateChannels(
        descriptor: NotificationTopicDescriptor,
        policy: NotificationPolicySnapshot,
        savedUserMode: NotificationDeliveryMode?,
        requestedChannels: Set<NotificationChannel>,
    ): Set<NotificationChannel> =
        evaluate(descriptor, policy, savedUserMode, requestedChannels).effectiveChannels

    fun evaluate(
        descriptor: NotificationTopicDescriptor,
        policy: NotificationPolicySnapshot,
        savedUserMode: NotificationDeliveryMode?,
        requestedChannels: Set<NotificationChannel>,
    ): NotificationPolicyEvaluation {
        val policyMode = resolvePolicyMode(descriptor, policy)
        val effectiveMode = (savedUserMode ?: policyMode).clampTo(policyMode)
        val effectiveChannels = requestedChannels intersect effectiveMode.toChannels()
        val policyChannels = requestedChannels intersect policyMode.toChannels()
        val disabledByPolicy = policyMode == NotificationDeliveryMode.OFF
        val clampedByPolicy = savedUserMode != null && savedUserMode.rank > policyMode.rank
        val outcome =
            when {
                effectiveChannels.isNotEmpty() -> NotificationRoutingOutcome.DELIVERED
                disabledByPolicy || policyChannels.isEmpty() -> NotificationRoutingOutcome.SUPPRESSED_POLICY
                else -> NotificationRoutingOutcome.SUPPRESSED_PREFERENCE
            }
        return NotificationPolicyEvaluation(
            policyMode = policyMode,
            effectiveMode = effectiveMode,
            effectiveChannels = effectiveChannels,
            clampedByPolicy = clampedByPolicy,
            disabledByPolicy = disabledByPolicy,
            outcome = outcome,
        )
    }
}
