package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.notification.NotificationAudience
import app.hononeko.miru.notification.NotificationCapabilityGate
import app.hononeko.miru.notification.NotificationCatalog
import app.hononeko.miru.notification.NotificationCategory
import app.hononeko.miru.notification.NotificationDeliveryMode
import app.hononeko.miru.notification.NotificationDeliveryPolicyEvaluator
import app.hononeko.miru.notification.NotificationTopic
import app.hononeko.miru.notification.NotificationTopicDescriptor
import app.hononeko.miru.notification.NotificationTopicGroup
import app.hononeko.miru.notification.WebPushDisabledReason
import app.hononeko.miru.persistence.model.AccountNotificationPreferencesSnapshot
import app.hononeko.miru.persistence.model.NotificationPolicySnapshot
import app.hononeko.miru.persistence.repository.AccountNotificationPreferencesRepository
import app.hononeko.miru.persistence.repository.NotificationPolicyRepository
import arrow.core.Either
import arrow.core.raise.either
import java.util.EnumMap

data class AccountNotificationTopicPreferenceView(
    val topic: NotificationTopic,
    val category: NotificationCategory,
    val group: NotificationTopicGroup,
    val audience: NotificationAudience,
    val supportedModes: List<NotificationDeliveryMode>,
    val policyMode: NotificationDeliveryMode,
    val savedMode: NotificationDeliveryMode?,
    val effectiveMode: NotificationDeliveryMode,
    val clampedByPolicy: Boolean,
    val disabledByPolicy: Boolean,
    val capabilityGate: NotificationCapabilityGate,
    val featureActive: Boolean,
)

data class AccountNotificationPreferencesView(
    val webPushAvailable: Boolean,
    val webPushPolicyEnabled: Boolean,
    val webPushDisabledReason: WebPushDisabledReason?,
    val hasCustomizations: Boolean,
    val updatedAtMs: Long?,
    val topics: List<AccountNotificationTopicPreferenceView>,
)

/**
 * Account-scoped notification preferences service enforcing role visibility, supported mode bounds,
 * and dynamic admin policy ceiling checks.
 */
class AccountNotificationPreferencesService(
    private val policyRepository: NotificationPolicyRepository,
    private val preferencesRepository: AccountNotificationPreferencesRepository,
    private val capabilityContext: NotificationCapabilityContext,
    private val webPushService: WebPushService? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun getMyPreferences(
        principal: MiruPrincipal,
    ): Either<MiruError, AccountNotificationPreferencesView> =
        either {
            val policy = policyRepository.getPolicySnapshot().bind()
            val prefs = preferencesRepository.getPreferences(principal.accountId).bind()
            val activeGates = capabilityContext.resolveActiveGates().bind()
            buildView(principal, policy, prefs, activeGates)
        }

    suspend fun updateMyPreferences(
        principal: MiruPrincipal,
        rawTopics: Map<String, String?>,
    ): Either<MiruError, AccountNotificationPreferencesView> =
        either {
            if (rawTopics.isEmpty()) {
                raise(
                    MiruError.ValidationError(
                        message = "Provide at least one notification topic preference",
                        fieldErrors = mapOf("topics" to "must not be empty"),
                    ),
                )
            }

            val policy = policyRepository.getPolicySnapshot().bind()
            val fieldErrors = LinkedHashMap<String, String>()
            val conflicts = ArrayList<String>()
            val parsedUpdates = EnumMap<NotificationTopic, NotificationDeliveryMode?>(NotificationTopic::class.java)

            for ((rawTopic, rawMode) in rawTopics) {
                val topic = NotificationTopic.fromWireValue(rawTopic)
                val descriptor = topic?.let(NotificationCatalog::descriptorFor)
                if (topic == null || descriptor == null || !descriptor.isVisibleTo(principal.role)) {
                    fieldErrors["topics.$rawTopic"] = "unknown notification topic"
                    continue
                }
                if (rawMode == null) {
                    parsedUpdates[topic] = null
                    continue
                }
                val mode = NotificationDeliveryMode.fromWireValue(rawMode)
                if (mode == null) {
                    fieldErrors["topics.$rawTopic"] =
                        "must be one of: ${NotificationDeliveryMode.entries.joinToString(", ") { it.wireValue }}"
                } else if (mode !in descriptor.supportedModes) {
                    fieldErrors["topics.$rawTopic"] =
                        "unsupported mode '${mode.wireValue}' for topic '${topic.wireValue}'"
                } else {
                    val policyMode = NotificationDeliveryPolicyEvaluator.resolvePolicyMode(descriptor, policy)
                    if (mode.rank > policyMode.rank) {
                        conflicts +=
                            "Topic '${topic.wireValue}' is limited to '${policyMode.wireValue}' by server policy"
                    } else {
                        parsedUpdates[topic] = mode
                    }
                }
            }

            if (fieldErrors.isNotEmpty()) {
                raise(
                    MiruError.ValidationError(
                        message = "Invalid notification preferences update",
                        fieldErrors = fieldErrors,
                    ),
                )
            }
            if (conflicts.isNotEmpty()) {
                raise(MiruError.Conflict(conflicts.joinToString("; ")))
            }

            val updated =
                preferencesRepository
                    .updatePreferences(
                        accountId = principal.accountId,
                        topicUpdates = parsedUpdates.toMap(),
                        updatedAtMs = clock(),
                    ).bind()
            val activeGates = capabilityContext.resolveActiveGates().bind()
            buildView(principal, policy, updated, activeGates)
        }

    suspend fun resetMyPreferences(
        principal: MiruPrincipal,
    ): Either<MiruError, AccountNotificationPreferencesView> =
        either {
            preferencesRepository.deleteAllForAccount(principal.accountId).map {}.bind()
            val policy = policyRepository.getPolicySnapshot().bind()
            val prefs = preferencesRepository.getPreferences(principal.accountId).bind()
            val activeGates = capabilityContext.resolveActiveGates().bind()
            buildView(principal, policy, prefs, activeGates)
        }

    private fun buildView(
        principal: MiruPrincipal,
        policy: NotificationPolicySnapshot,
        prefs: AccountNotificationPreferencesSnapshot,
        activeGates: Set<NotificationCapabilityGate>,
    ): AccountNotificationPreferencesView {
        val envEnabled = webPushService?.isEnvEnabled ?: false
        val keyConfigured = webPushService?.isEncryptionKeyConfigured ?: false
        val disabledReason =
            when {
                !envEnabled -> WebPushDisabledReason.ENV_DISABLED
                !keyConfigured -> WebPushDisabledReason.ENCRYPTION_KEY_MISSING
                !policy.webPushEnabled -> WebPushDisabledReason.ADMIN_POLICY_DISABLED
                else -> null
            }
        val visibleTopics =
            NotificationCatalog
                .allTopicDescriptors()
                .filter { it.isVisibleTo(principal.role) }
                .map { descriptor ->
                    descriptor.toAccountPreferenceView(policy, prefs, activeGates)
                }
        val hasCustomizations = visibleTopics.any { it.savedMode != null }
        return AccountNotificationPreferencesView(
            webPushAvailable = disabledReason == null,
            webPushPolicyEnabled = policy.webPushEnabled,
            webPushDisabledReason = disabledReason,
            hasCustomizations = hasCustomizations,
            updatedAtMs = prefs.updatedAtMs,
            topics = visibleTopics,
        )
    }
}

private fun NotificationTopicDescriptor.toAccountPreferenceView(
    policy: NotificationPolicySnapshot,
    prefs: AccountNotificationPreferencesSnapshot,
    activeGates: Set<NotificationCapabilityGate>,
): AccountNotificationTopicPreferenceView {
    val savedMode = prefs.topicModes[topic]
    val evaluation =
        NotificationDeliveryPolicyEvaluator.evaluate(
            descriptor = this,
            policy = policy,
            savedUserMode = savedMode,
            requestedChannels = maxSupportedMode.toChannels(),
        )
    return AccountNotificationTopicPreferenceView(
        topic = topic,
        category = category,
        group = group,
        audience = audience,
        supportedModes = supportedModes,
        policyMode = evaluation.policyMode,
        savedMode = savedMode,
        effectiveMode = evaluation.effectiveMode,
        clampedByPolicy = evaluation.clampedByPolicy,
        disabledByPolicy = evaluation.disabledByPolicy,
        capabilityGate = capabilityGate,
        featureActive = capabilityGate in activeGates,
    )
}
