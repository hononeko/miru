package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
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
import app.hononeko.miru.persistence.model.NotificationPolicySnapshot
import app.hononeko.miru.persistence.model.activeIssueSourceKeys
import app.hononeko.miru.persistence.model.activeRequestSourceKeys
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.NotificationPolicyRepository
import app.hononeko.miru.persistence.repository.ReportedIssueRepository
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import arrow.core.Either
import arrow.core.raise.either
import java.util.EnumMap

/** Read-only resolver computing dynamic UI visibility/context hints for notification capability gates. */
class NotificationCapabilityContext(
    private val canonicalRequestSourceRegistry: CanonicalRequestSourceRegistry? = null,
    private val mediaRequestRepository: MediaRequestRepository? = null,
    private val canonicalIssueSourceRegistry: CanonicalIssueSourceRegistry? = null,
    private val reportedIssueRepository: ReportedIssueRepository? = null,
    private val isSqliteBackupsSupported: Boolean = false,
    private val mediaRequestsEnabled: Boolean = true,
    private val reportedIssuesEnabled: Boolean = true,
) {
    suspend fun resolveActiveGates(): Either<MiruError, Set<NotificationCapabilityGate>> =
        either {
            val active = LinkedHashSet<NotificationCapabilityGate>()
            active += NotificationCapabilityGate.NONE
            if (isSqliteBackupsSupported) {
                active += NotificationCapabilityGate.SQLITE_BACKUPS
            }
            if (hasActiveRequestSource().bind()) {
                active += NotificationCapabilityGate.MEDIA_REQUESTS
            }
            if (hasActiveIssueSource().bind()) {
                active += NotificationCapabilityGate.REPORTED_ISSUES
            }
            active
        }

    private suspend fun hasActiveRequestSource(): Either<MiruError, Boolean> =
        either {
            if (!mediaRequestsEnabled) return@either false
            val registry = canonicalRequestSourceRegistry ?: return@either false
            val requestRepo = mediaRequestRepository ?: return@either false
            val sources = registry.listSources().bind()
            if (sources.isEmpty()) return@either false
            val settings = requestRepo.findAllSourceSettings().bind()
            activeRequestSourceKeys(sources, settings).isNotEmpty()
        }

    private suspend fun hasActiveIssueSource(): Either<MiruError, Boolean> =
        either {
            if (!reportedIssuesEnabled) return@either false
            val registry = canonicalIssueSourceRegistry ?: return@either false
            val sources = registry.listSources().bind()
            if (sources.isEmpty()) return@either false
            val settings = reportedIssueRepository?.findAllSourceSettings()?.bind().orEmpty()
            val statuses = reportedIssueRepository?.findAllSourceStatuses()?.bind().orEmpty()
            activeIssueSourceKeys(sources, settings, statuses).isNotEmpty()
        }
}

data class AdminNotificationWebPushStatusView(
    val envEnabled: Boolean,
    val encryptionKeyConfigured: Boolean,
    val policyEnabled: Boolean,
    val effectiveEnabled: Boolean,
    val disabledReason: WebPushDisabledReason?,
    val subject: String?,
)

data class AdminNotificationTopicPolicyView(
    val topic: NotificationTopic,
    val category: NotificationCategory,
    val group: NotificationTopicGroup,
    val audience: NotificationAudience,
    val supportedModes: List<NotificationDeliveryMode>,
    val defaultMode: NotificationDeliveryMode,
    val policyMode: NotificationDeliveryMode,
    val customized: Boolean,
    val capabilityGate: NotificationCapabilityGate,
    val featureActive: Boolean,
)

data class AdminNotificationPolicyView(
    val webPush: AdminNotificationWebPushStatusView,
    val hasCustomizations: Boolean,
    val updatedAtMs: Long?,
    val topics: List<AdminNotificationTopicPolicyView>,
)

/**
 * Admin service managing instance-wide notification issuance policy and runtime Web Push toggling.
 */
class NotificationPolicyService(
    private val policyRepository: NotificationPolicyRepository,
    private val capabilityContext: NotificationCapabilityContext,
    private val webPushService: WebPushService? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun getPolicy(principal: MiruPrincipal): Either<MiruError, AdminNotificationPolicyView> =
        either {
            principal.requireAdmin().bind()
            val policy = policyRepository.getPolicySnapshot().bind()
            val activeGates = capabilityContext.resolveActiveGates().bind()
            buildView(policy, activeGates)
        }

    suspend fun updatePolicy(
        principal: MiruPrincipal,
        webPushEnabled: Boolean?,
        rawTopics: Map<String, String>?,
    ): Either<MiruError, AdminNotificationPolicyView> =
        either {
            principal.requireAdmin().bind()
            if (webPushEnabled == null && rawTopics.isNullOrEmpty()) {
                raise(
                    MiruError.ValidationError(
                        message = "Provide webPushEnabled or at least one topic policy override",
                        fieldErrors = mapOf("topics" to "must not be empty when webPushEnabled is omitted"),
                    ),
                )
            }

            val fieldErrors = LinkedHashMap<String, String>()
            val parsedUpdates = EnumMap<NotificationTopic, NotificationDeliveryMode>(NotificationTopic::class.java)
            rawTopics?.forEach { (rawTopic, rawMode) ->
                val topic = NotificationTopic.fromWireValue(rawTopic)
                if (topic == null) {
                    fieldErrors["topics.$rawTopic"] = "unknown notification topic"
                    return@forEach
                }
                val descriptor = NotificationCatalog.descriptorFor(topic)
                val mode = NotificationDeliveryMode.fromWireValue(rawMode)
                if (mode == null) {
                    fieldErrors["topics.$rawTopic"] =
                        "must be one of: ${NotificationDeliveryMode.entries.joinToString(", ") { it.wireValue }}"
                } else if (mode !in descriptor.supportedModes) {
                    fieldErrors["topics.$rawTopic"] =
                        "unsupported mode '${mode.wireValue}' for topic '${topic.wireValue}'"
                } else {
                    parsedUpdates[topic] = mode
                }
            }
            if (fieldErrors.isNotEmpty()) {
                raise(
                    MiruError.ValidationError(
                        message = "Invalid notification policy update",
                        fieldErrors = fieldErrors,
                    ),
                )
            }

            val updated =
                policyRepository
                    .updatePolicy(
                        webPushEnabled = webPushEnabled,
                        topicUpdates = parsedUpdates.toMap(),
                        updatedAtMs = clock(),
                    ).bind()
            val activeGates = capabilityContext.resolveActiveGates().bind()
            buildView(updated, activeGates)
        }

    suspend fun resetPolicy(principal: MiruPrincipal): Either<MiruError, AdminNotificationPolicyView> =
        either {
            principal.requireAdmin().bind()
            val reset = policyRepository.resetPolicy().bind()
            val activeGates = capabilityContext.resolveActiveGates().bind()
            buildView(reset, activeGates)
        }

    private fun buildView(
        policy: NotificationPolicySnapshot,
        activeGates: Set<NotificationCapabilityGate>,
    ): AdminNotificationPolicyView {
        val envEnabled = webPushService?.isEnvEnabled ?: false
        val keyConfigured = webPushService?.isEncryptionKeyConfigured ?: false
        val disabledReason =
            when {
                !envEnabled -> WebPushDisabledReason.ENV_DISABLED
                !keyConfigured -> WebPushDisabledReason.ENCRYPTION_KEY_MISSING
                !policy.webPushEnabled -> WebPushDisabledReason.ADMIN_POLICY_DISABLED
                else -> null
            }
        val topics =
            NotificationCatalog.allTopicDescriptors().map { descriptor ->
                descriptor.toAdminTopicView(policy, activeGates)
            }
        val hasCustomizations = !policy.webPushEnabled || topics.any { it.customized }
        return AdminNotificationPolicyView(
            webPush =
                AdminNotificationWebPushStatusView(
                    envEnabled = envEnabled,
                    encryptionKeyConfigured = keyConfigured,
                    policyEnabled = policy.webPushEnabled,
                    effectiveEnabled = disabledReason == null,
                    disabledReason = disabledReason,
                    subject = if (envEnabled) webPushService.subject else null,
                ),
            hasCustomizations = hasCustomizations,
            updatedAtMs = policy.updatedAtMs,
            topics = topics,
        )
    }
}

private fun NotificationTopicDescriptor.toAdminTopicView(
    policy: NotificationPolicySnapshot,
    activeGates: Set<NotificationCapabilityGate>,
): AdminNotificationTopicPolicyView {
    val policyMode = NotificationDeliveryPolicyEvaluator.resolvePolicyMode(this, policy)
    return AdminNotificationTopicPolicyView(
        topic = topic,
        category = category,
        group = group,
        audience = audience,
        supportedModes = supportedModes,
        defaultMode = defaultMode,
        policyMode = policyMode,
        customized = policyMode != defaultMode,
        capabilityGate = capabilityGate,
        featureActive = capabilityGate in activeGates,
    )
}
