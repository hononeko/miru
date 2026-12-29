package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.notification.NotificationDeliveryMode
import app.hononeko.miru.notification.NotificationTopic
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.AccountNotificationPreferencesSnapshot
import app.hononeko.miru.persistence.repository.AccountNotificationPreferencesRepository
import app.hononeko.miru.persistence.table.AccountNotificationPreferencesTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert
import java.util.EnumMap

class ExposedAccountNotificationPreferencesRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : AccountNotificationPreferencesRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun getPreferences(
        accountId: String,
    ): Either<MiruError.PersistenceError, AccountNotificationPreferencesSnapshot> =
        readDatabase.exposedReadQuery("account_notification_preferences_get") {
            readPreferencesInTx(accountId)
        }

    override suspend fun updatePreferences(
        accountId: String,
        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode?>,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AccountNotificationPreferencesSnapshot> =
        database.exposedQuery("account_notification_preferences_update") {
            for ((topic, mode) in topicUpdates.entries.sortedBy { it.key.name }) {
                val predicate =
                    (AccountNotificationPreferencesTable.accountId eq accountId) and
                        (AccountNotificationPreferencesTable.topic eq topic.name)
                if (mode == null) {
                    AccountNotificationPreferencesTable.deleteWhere { predicate }
                } else {
                    AccountNotificationPreferencesTable.upsert(
                        AccountNotificationPreferencesTable.accountId,
                        AccountNotificationPreferencesTable.topic,
                    ) {
                        it[AccountNotificationPreferencesTable.accountId] = accountId
                        it[AccountNotificationPreferencesTable.topic] = topic.name
                        it[deliveryMode] = mode.name
                        it[AccountNotificationPreferencesTable.updatedAtMs] = updatedAtMs
                    }
                }
            }
            readPreferencesInTx(accountId)
        }

    override suspend fun deleteAllForAccount(accountId: String): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("account_notification_preferences_delete_all") {
            AccountNotificationPreferencesTable.deleteWhere {
                AccountNotificationPreferencesTable.accountId eq accountId
            }
        }

    private fun readPreferencesInTx(accountId: String): AccountNotificationPreferencesSnapshot {
        val topicModes = EnumMap<NotificationTopic, NotificationDeliveryMode>(NotificationTopic::class.java)
        var maxUpdatedAtMs: Long? = null
        AccountNotificationPreferencesTable
            .selectAll()
            .where { AccountNotificationPreferencesTable.accountId eq accountId }
            .forEach { row ->
                val topic =
                    NotificationTopic.fromStorageValue(row[AccountNotificationPreferencesTable.topic]) ?: return@forEach
                val mode =
                    NotificationDeliveryMode.fromStorageValue(row[AccountNotificationPreferencesTable.deliveryMode])
                        ?: return@forEach
                val rowUpdatedAt = row[AccountNotificationPreferencesTable.updatedAtMs]
                topicModes[topic] = mode
                maxUpdatedAtMs = if (maxUpdatedAtMs == null || rowUpdatedAt > maxUpdatedAtMs) rowUpdatedAt else maxUpdatedAtMs
            }
        return AccountNotificationPreferencesSnapshot(
            topicModes = topicModes.toMap(),
            updatedAtMs = maxUpdatedAtMs,
        )
    }
}
