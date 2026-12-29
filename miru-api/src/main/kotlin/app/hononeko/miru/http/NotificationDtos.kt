package app.hononeko.miru.http

import app.hononeko.miru.service.AccountNotificationPreferencesView
import app.hononeko.miru.service.AccountNotificationTopicPreferenceView
import app.hononeko.miru.service.AdminNotificationPolicyView
import app.hononeko.miru.service.AdminNotificationTopicPolicyView
import app.hononeko.miru.service.AdminNotificationWebPushStatusView
import kotlinx.serialization.Serializable

@Serializable
data class AdminNotificationWebPushStatusDto(
    val envEnabled: Boolean,
    val encryptionKeyConfigured: Boolean,
    val policyEnabled: Boolean,
    val effectiveEnabled: Boolean,
    val disabledReason: String? = null,
    val subject: String? = null,
)

@Serializable
data class AdminNotificationTopicPolicyDto(
    val topic: String,
    val category: String,
    val group: String,
    val audience: String,
    val supportedModes: List<String>,
    val defaultMode: String,
    val policyMode: String,
    val customized: Boolean,
    val capabilityGate: String,
    val featureActive: Boolean,
)

@Serializable
data class AdminNotificationPolicyResponse(
    val webPush: AdminNotificationWebPushStatusDto,
    val hasCustomizations: Boolean,
    val updatedAtMs: Long? = null,
    val topics: List<AdminNotificationTopicPolicyDto>,
)

@Serializable
data class UpdateAdminNotificationPolicyRequest(
    val webPushEnabled: Boolean? = null,
    val topics: Map<String, String>? = null,
)

@Serializable
data class AccountNotificationTopicPreferenceDto(
    val topic: String,
    val category: String,
    val group: String,
    val audience: String,
    val supportedModes: List<String>,
    val policyMode: String,
    val savedMode: String? = null,
    val effectiveMode: String,
    val clampedByPolicy: Boolean,
    val disabledByPolicy: Boolean,
    val capabilityGate: String,
    val featureActive: Boolean,
)

@Serializable
data class AccountNotificationPreferencesResponse(
    val webPushAvailable: Boolean,
    val webPushPolicyEnabled: Boolean,
    val webPushDisabledReason: String? = null,
    val hasCustomizations: Boolean,
    val updatedAtMs: Long? = null,
    val topics: List<AccountNotificationTopicPreferenceDto>,
)

@Serializable
data class UpdateAccountNotificationPreferencesRequest(
    val topics: Map<String, String?>,
)

internal fun AdminNotificationPolicyView.toDto(): AdminNotificationPolicyResponse =
    AdminNotificationPolicyResponse(
        webPush = webPush.toDto(),
        hasCustomizations = hasCustomizations,
        updatedAtMs = updatedAtMs,
        topics = topics.map { it.toDto() },
    )

private fun AdminNotificationWebPushStatusView.toDto(): AdminNotificationWebPushStatusDto =
    AdminNotificationWebPushStatusDto(
        envEnabled = envEnabled,
        encryptionKeyConfigured = encryptionKeyConfigured,
        policyEnabled = policyEnabled,
        effectiveEnabled = effectiveEnabled,
        disabledReason = disabledReason?.wireValue,
        subject = subject,
    )

private fun AdminNotificationTopicPolicyView.toDto(): AdminNotificationTopicPolicyDto =
    AdminNotificationTopicPolicyDto(
        topic = topic.wireValue,
        category = category.wireValue,
        group = group.wireValue,
        audience = audience.wireValue,
        supportedModes = supportedModes.map { it.wireValue },
        defaultMode = defaultMode.wireValue,
        policyMode = policyMode.wireValue,
        customized = customized,
        capabilityGate = capabilityGate.wireValue,
        featureActive = featureActive,
    )

internal fun AccountNotificationPreferencesView.toDto(): AccountNotificationPreferencesResponse =
    AccountNotificationPreferencesResponse(
        webPushAvailable = webPushAvailable,
        webPushPolicyEnabled = webPushPolicyEnabled,
        webPushDisabledReason = webPushDisabledReason?.wireValue,
        hasCustomizations = hasCustomizations,
        updatedAtMs = updatedAtMs,
        topics = topics.map { it.toDto() },
    )

private fun AccountNotificationTopicPreferenceView.toDto(): AccountNotificationTopicPreferenceDto =
    AccountNotificationTopicPreferenceDto(
        topic = topic.wireValue,
        category = category.wireValue,
        group = group.wireValue,
        audience = audience.wireValue,
        supportedModes = supportedModes.map { it.wireValue },
        policyMode = policyMode.wireValue,
        savedMode = savedMode?.wireValue,
        effectiveMode = effectiveMode.wireValue,
        clampedByPolicy = clampedByPolicy,
        disabledByPolicy = disabledByPolicy,
        capabilityGate = capabilityGate.wireValue,
        featureActive = featureActive,
    )
