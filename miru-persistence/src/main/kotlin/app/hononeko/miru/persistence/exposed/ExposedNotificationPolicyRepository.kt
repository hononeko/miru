package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.notification.NotificationCatalog
import app.hononeko.miru.notification.NotificationDeliveryMode
import app.hononeko.miru.notification.NotificationTopic
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.NotificationPolicySnapshot
import app.hononeko.miru.persistence.repository.NotificationPolicyRepository
import app.hononeko.miru.persistence.table.NotificationPolicySettingsTable
import app.hononeko.miru.persistence.table.NotificationTopicPoliciesTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert
import java.util.EnumMap

private const val SINGLETON_SETTINGS_ID = 1

class ExposedNotificationPolicyRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : NotificationPolicyRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun getPolicySnapshot(): Either<MiruError.PersistenceError, NotificationPolicySnapshot> =
        readDatabase.exposedReadQuery("notification_policy_get_snapshot") {
            readSnapshotInTx()
        }

    override suspend fun updatePolicy(
        webPushEnabled: Boolean?,
        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode>,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, NotificationPolicySnapshot> =
        database.exposedQuery("notification_policy_update") {
            if (webPushEnabled != null) {
                NotificationPolicySettingsTable.upsert(NotificationPolicySettingsTable.id) {
                    it[id] = SINGLETON_SETTINGS_ID
                    it[NotificationPolicySettingsTable.webPushEnabled] = webPushEnabled
                    it[NotificationPolicySettingsTable.updatedAtMs] = updatedAtMs
                }
            }
            for ((topic, mode) in topicUpdates.entries.sortedBy { it.key.name }) {
                val descriptor = NotificationCatalog.descriptorFor(topic)
                if (mode == descriptor.defaultMode) {
                    NotificationTopicPoliciesTable.deleteWhere { NotificationTopicPoliciesTable.topic eq topic.name }
                } else {
                    NotificationTopicPoliciesTable.upsert(NotificationTopicPoliciesTable.topic) {
                        it[NotificationTopicPoliciesTable.topic] = topic.name
                        it[deliveryMode] = mode.name
                        it[NotificationTopicPoliciesTable.updatedAtMs] = updatedAtMs
                    }
                }
            }
            readSnapshotInTx()
        }

    override suspend fun resetPolicy(): Either<MiruError.PersistenceError, NotificationPolicySnapshot> =
        database.exposedQuery("notification_policy_reset") {
            NotificationTopicPoliciesTable.deleteAll()
            NotificationPolicySettingsTable.deleteAll()
            NotificationPolicySnapshot(
                webPushEnabled = true,
                topicModes = emptyMap(),
                updatedAtMs = null,
            )
        }

    private fun readSnapshotInTx(): NotificationPolicySnapshot {
        val settingsRow =
            NotificationPolicySettingsTable
                .selectAll()
                .where { NotificationPolicySettingsTable.id eq SINGLETON_SETTINGS_ID }
                .limit(1)
                .singleOrNull()
        val webPushEnabled = settingsRow?.get(NotificationPolicySettingsTable.webPushEnabled) ?: true
        var maxUpdatedAtMs: Long? = settingsRow?.get(NotificationPolicySettingsTable.updatedAtMs)
        val topicModes = EnumMap<NotificationTopic, NotificationDeliveryMode>(NotificationTopic::class.java)
        NotificationTopicPoliciesTable.selectAll().forEach { row ->
            val topic = NotificationTopic.fromStorageValue(row[NotificationTopicPoliciesTable.topic]) ?: return@forEach
            val mode = NotificationDeliveryMode.fromStorageValue(row[NotificationTopicPoliciesTable.deliveryMode]) ?: return@forEach
            val rowUpdatedAt = row[NotificationTopicPoliciesTable.updatedAtMs]
            topicModes[topic] = mode
            maxUpdatedAtMs = if (maxUpdatedAtMs == null || rowUpdatedAt > maxUpdatedAtMs) rowUpdatedAt else maxUpdatedAtMs
        }
        return NotificationPolicySnapshot(
            webPushEnabled = webPushEnabled,
            topicModes = topicModes.toMap(),
            updatedAtMs = maxUpdatedAtMs,
        )
    }
}
