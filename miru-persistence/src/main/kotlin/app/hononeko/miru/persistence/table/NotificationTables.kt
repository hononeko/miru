package app.hononeko.miru.persistence.table

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table

object NotificationPolicySettingsTable : Table("notification_policy_settings") {
    val id = integer("id")
    val webPushEnabled = bool("web_push_enabled").default(true)
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(id)
}

object NotificationTopicPoliciesTable : Table("notification_topic_policies") {
    val topic = text("topic")
    val deliveryMode = text("delivery_mode")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(topic)
}

object AccountNotificationPreferencesTable : Table("account_notification_preferences") {
    val accountId = text("account_id").references(AuthAccountsTable.id, onDelete = ReferenceOption.CASCADE)
    val topic = text("topic")
    val deliveryMode = text("delivery_mode")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(accountId, topic)
}
