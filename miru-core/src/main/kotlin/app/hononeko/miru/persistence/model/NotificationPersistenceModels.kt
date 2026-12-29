package app.hononeko.miru.persistence.model

import app.hononeko.miru.notification.NotificationDeliveryMode
import app.hononeko.miru.notification.NotificationTopic

/** Singleton instance-wide notification policy settings (`notification_policy_settings`). */
data class NotificationPolicySettingsRecord(
    val webPushEnabled: Boolean,
    val updatedAtMs: Long,
)

/** Per-topic instance-wide policy override row (`notification_topic_policies`). */
data class NotificationTopicPolicyRecord(
    val topic: NotificationTopic,
    val deliveryMode: NotificationDeliveryMode,
    val updatedAtMs: Long,
)

/** Per-account per-topic notification preference override row (`account_notification_preferences`). */
data class AccountNotificationPreferenceRecord(
    val accountId: String,
    val topic: NotificationTopic,
    val deliveryMode: NotificationDeliveryMode,
    val updatedAtMs: Long,
)

/** Coherent point-in-time snapshot of admin notification policy read in a single DB transaction. */
data class NotificationPolicySnapshot(
    val webPushEnabled: Boolean = true,
    val topicModes: Map<NotificationTopic, NotificationDeliveryMode> = emptyMap(),
    val updatedAtMs: Long? = null,
)

/** Coherent snapshot of an account's personal notification preference overrides. */
data class AccountNotificationPreferencesSnapshot(
    val topicModes: Map<NotificationTopic, NotificationDeliveryMode> = emptyMap(),
    val updatedAtMs: Long? = null,
)
