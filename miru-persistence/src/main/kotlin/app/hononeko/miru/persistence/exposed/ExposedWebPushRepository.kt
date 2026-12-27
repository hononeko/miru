package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.WebPushSubscriptionRecord
import app.hononeko.miru.persistence.model.WebPushVapidConfigRecord
import app.hononeko.miru.persistence.repository.WebPushRepository
import app.hononeko.miru.persistence.table.WebPushConfigTable
import app.hononeko.miru.persistence.table.WebPushSubscriptionsTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

private const val SINGLETON_CONFIG_ID = 1

class ExposedWebPushRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : WebPushRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun getVapidConfig(): Either<MiruError.PersistenceError, WebPushVapidConfigRecord?> =
        readDatabase.exposedReadQuery("web_push_get_vapid_config") {
            WebPushConfigTable
                .selectAll()
                .where { WebPushConfigTable.id eq SINGLETON_CONFIG_ID }
                .limit(1)
                .singleOrNull()
                ?.toWebPushVapidConfigRecord()
        }

    override suspend fun insertVapidConfigIfAbsent(
        record: WebPushVapidConfigRecord,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("web_push_insert_vapid_config") {
            val inserted =
                WebPushConfigTable.insertIgnore {
                    it[id] = SINGLETON_CONFIG_ID
                    it[publicKey] = record.publicKey
                    it[encryptedPrivateKey] = record.encryptedPrivateKey
                    it[createdAtMs] = record.createdAtMs
                    it[updatedAtMs] = record.updatedAtMs
                }
            inserted.insertedCount > 0
        }

    override suspend fun findSubscriptionByEndpointHash(
        accountId: String,
        endpointHash: String,
    ): Either<MiruError.PersistenceError, WebPushSubscriptionRecord?> =
        readDatabase.exposedReadQuery("web_push_find_subscription_by_hash") {
            WebPushSubscriptionsTable
                .selectAll()
                .where {
                    (WebPushSubscriptionsTable.accountId eq accountId) and
                        (WebPushSubscriptionsTable.endpointHash eq endpointHash)
                }.limit(1)
                .singleOrNull()
                ?.toWebPushSubscriptionRecord()
        }

    override suspend fun listSubscriptionsForAccount(
        accountId: String,
    ): Either<MiruError.PersistenceError, List<WebPushSubscriptionRecord>> =
        readDatabase.exposedReadQuery("web_push_list_subscriptions") {
            WebPushSubscriptionsTable
                .selectAll()
                .where { WebPushSubscriptionsTable.accountId eq accountId }
                .orderBy(WebPushSubscriptionsTable.updatedAtMs to SortOrder.DESC)
                .map { it.toWebPushSubscriptionRecord() }
        }

    override suspend fun upsertSubscription(
        record: WebPushSubscriptionRecord,
    ): Either<MiruError.PersistenceError, WebPushSubscriptionRecord> =
        database.exposedQuery("web_push_upsert_subscription") {
            // A browser PushManager endpoint belongs to a single active Miru account on that device;
            // reclaim it atomically from any previous account to prevent cross-account push leaks.
            WebPushSubscriptionsTable.deleteWhere {
                (WebPushSubscriptionsTable.endpointHash eq record.endpointHash) and
                    (WebPushSubscriptionsTable.accountId neq record.accountId)
            }
            val inserted =
                WebPushSubscriptionsTable.insertIgnore {
                    it[id] = record.id
                    it[accountId] = record.accountId
                    it[endpoint] = record.endpoint
                    it[endpointHash] = record.endpointHash
                    it[encryptedKeys] = record.encryptedKeys
                    it[userAgent] = record.userAgent
                    it[createdAtMs] = record.createdAtMs
                    it[updatedAtMs] = record.updatedAtMs
                    it[lastSuccessAtMs] = record.lastSuccessAtMs
                    it[failureCount] = record.failureCount
                }
            if (inserted.insertedCount > 0) {
                record
            } else {
                val existing =
                    WebPushSubscriptionsTable
                        .selectAll()
                        .where {
                            (WebPushSubscriptionsTable.accountId eq record.accountId) and
                                (WebPushSubscriptionsTable.endpointHash eq record.endpointHash)
                        }.limit(1)
                        .singleOrNull()
                        ?.toWebPushSubscriptionRecord()
                if (existing != null) {
                    updateExistingSubscription(existing, record)
                } else {
                    WebPushSubscriptionsTable.insert {
                        it[id] = record.id
                        it[accountId] = record.accountId
                        it[endpoint] = record.endpoint
                        it[endpointHash] = record.endpointHash
                        it[encryptedKeys] = record.encryptedKeys
                        it[userAgent] = record.userAgent
                        it[createdAtMs] = record.createdAtMs
                        it[updatedAtMs] = record.updatedAtMs
                        it[lastSuccessAtMs] = record.lastSuccessAtMs
                        it[failureCount] = record.failureCount
                    }
                    record
                }
            }
        }

    private fun updateExistingSubscription(
        existing: WebPushSubscriptionRecord,
        incoming: WebPushSubscriptionRecord,
    ): WebPushSubscriptionRecord {
        WebPushSubscriptionsTable.update(
            where = { WebPushSubscriptionsTable.id eq existing.id },
        ) {
            it[endpoint] = incoming.endpoint
            it[encryptedKeys] = incoming.encryptedKeys
            it[userAgent] = incoming.userAgent
            it[updatedAtMs] = incoming.updatedAtMs
            it[failureCount] = 0
        }
        return existing.copy(
            endpoint = incoming.endpoint,
            encryptedKeys = incoming.encryptedKeys,
            userAgent = incoming.userAgent,
            updatedAtMs = incoming.updatedAtMs,
            failureCount = 0,
        )
    }

    override suspend fun deleteSubscription(
        accountId: String,
        id: String,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("web_push_delete_subscription") {
            WebPushSubscriptionsTable.deleteWhere {
                (WebPushSubscriptionsTable.id eq id) and (WebPushSubscriptionsTable.accountId eq accountId)
            } > 0
        }

    override suspend fun deleteSubscriptionByEndpointHash(
        accountId: String,
        endpointHash: String,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("web_push_delete_subscription_by_hash") {
            WebPushSubscriptionsTable.deleteWhere {
                (WebPushSubscriptionsTable.accountId eq accountId) and
                    (WebPushSubscriptionsTable.endpointHash eq endpointHash)
            } > 0
        }

    override suspend fun deleteSubscriptionById(id: String): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("web_push_delete_subscription_by_id") {
            WebPushSubscriptionsTable.deleteWhere { WebPushSubscriptionsTable.id eq id } > 0
        }

    override suspend fun deleteSubscriptionsForAccount(accountId: String): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("web_push_delete_subscriptions_for_account") {
            WebPushSubscriptionsTable.deleteWhere { WebPushSubscriptionsTable.accountId eq accountId }
        }

    override suspend fun recordDeliverySuccess(
        id: String,
        atMs: Long,
    ): Either<MiruError.PersistenceError, Unit> =
        database.exposedQuery("web_push_record_delivery_success") {
            WebPushSubscriptionsTable
                .update(where = { WebPushSubscriptionsTable.id eq id }) {
                    it[lastSuccessAtMs] = atMs
                    it[updatedAtMs] = atMs
                    it[failureCount] = 0
                }.let {}
        }

    override suspend fun recordDeliveryFailure(
        id: String,
        atMs: Long,
    ): Either<MiruError.PersistenceError, Int?> =
        database.exposedQuery("web_push_record_delivery_failure") {
            // Atomic SQL increment; intentionally leaves updatedAtMs untouched so failing endpoints
            // do not outrank healthy subscriptions during trimAccountSubscriptions().
            val updatedRows =
                WebPushSubscriptionsTable.update(where = { WebPushSubscriptionsTable.id eq id }) {
                    it[failureCount] = failureCount + 1
                }
            if (updatedRows == 0) {
                return@exposedQuery null
            }
            WebPushSubscriptionsTable
                .selectAll()
                .where { WebPushSubscriptionsTable.id eq id }
                .limit(1)
                .singleOrNull()
                ?.get(WebPushSubscriptionsTable.failureCount)
        }

    override suspend fun trimAccountSubscriptions(
        accountId: String,
        maxKeep: Int,
    ): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("web_push_trim_subscriptions") {
            val orderedIds =
                WebPushSubscriptionsTable
                    .selectAll()
                    .where { WebPushSubscriptionsTable.accountId eq accountId }
                    .orderBy(
                        WebPushSubscriptionsTable.failureCount to SortOrder.ASC,
                        WebPushSubscriptionsTable.updatedAtMs to SortOrder.DESC,
                    ).map { it[WebPushSubscriptionsTable.id] }
            val safeKeep = maxKeep.coerceAtLeast(0)
            if (orderedIds.size <= safeKeep) {
                return@exposedQuery 0
            }
            val excessIds = orderedIds.drop(safeKeep)
            WebPushSubscriptionsTable.deleteWhere { WebPushSubscriptionsTable.id inList excessIds }
        }
}

private fun ResultRow.toWebPushVapidConfigRecord(): WebPushVapidConfigRecord =
    WebPushVapidConfigRecord(
        publicKey = this[WebPushConfigTable.publicKey],
        encryptedPrivateKey = this[WebPushConfigTable.encryptedPrivateKey],
        createdAtMs = this[WebPushConfigTable.createdAtMs],
        updatedAtMs = this[WebPushConfigTable.updatedAtMs],
    )

private fun ResultRow.toWebPushSubscriptionRecord(): WebPushSubscriptionRecord =
    WebPushSubscriptionRecord(
        id = this[WebPushSubscriptionsTable.id],
        accountId = this[WebPushSubscriptionsTable.accountId],
        endpoint = this[WebPushSubscriptionsTable.endpoint],
        endpointHash = this[WebPushSubscriptionsTable.endpointHash],
        encryptedKeys = this[WebPushSubscriptionsTable.encryptedKeys],
        userAgent = this[WebPushSubscriptionsTable.userAgent],
        createdAtMs = this[WebPushSubscriptionsTable.createdAtMs],
        updatedAtMs = this[WebPushSubscriptionsTable.updatedAtMs],
        lastSuccessAtMs = this[WebPushSubscriptionsTable.lastSuccessAtMs],
        failureCount = this[WebPushSubscriptionsTable.failureCount],
    )
