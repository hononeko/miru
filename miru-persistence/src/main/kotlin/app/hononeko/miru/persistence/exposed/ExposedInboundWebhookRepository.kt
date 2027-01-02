package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.InboundWebhookEndpointRecord
import app.hononeko.miru.persistence.model.InboundWebhookReceiptFilter
import app.hononeko.miru.persistence.model.InboundWebhookReceiptPage
import app.hononeko.miru.persistence.model.InboundWebhookReceiptRecord
import app.hononeko.miru.persistence.model.InboundWebhookReceiptStatus
import app.hononeko.miru.persistence.repository.InboundWebhookRepository
import app.hononeko.miru.persistence.table.InboundWebhookEndpointsTable
import app.hononeko.miru.persistence.table.InboundWebhookReceiptsTable
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHmacScheme
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import arrow.core.Either
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.slf4j.LoggerFactory

private const val RECEIPT_PRUNE_BATCH_SIZE = 500
private val inboundWebhookRepoLogger =
    LoggerFactory.getLogger("app.hononeko.miru.persistence.exposed.ExposedInboundWebhookRepository")

class ExposedInboundWebhookRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : InboundWebhookRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<InboundWebhookEndpointRecord>> =
        readDatabase.exposedReadQuery("inbound_webhook_find_all") {
            InboundWebhookEndpointsTable
                .selectAll()
                .orderBy(
                    InboundWebhookEndpointsTable.createdAtMs to SortOrder.ASC,
                    InboundWebhookEndpointsTable.id to SortOrder.ASC,
                ).map { it.toInboundWebhookEndpointRecord() }
        }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, InboundWebhookEndpointRecord?> =
        // Read directly from primary writable database so rotated secrets, disables, and deletes
        // take effect immediately even when DATABASE_READ_URL targets a lagging read replica.
        database.exposedQuery("inbound_webhook_find_by_id") {
            InboundWebhookEndpointsTable
                .selectAll()
                .where { InboundWebhookEndpointsTable.id eq id }
                .singleOrNull()
                ?.toInboundWebhookEndpointRecord()
        }

    override suspend fun findBySource(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, List<InboundWebhookEndpointRecord>> =
        readDatabase.exposedReadQuery("inbound_webhook_find_by_source") {
            InboundWebhookEndpointsTable
                .selectAll()
                .where {
                    (InboundWebhookEndpointsTable.sourceType eq sourceType) and
                        (InboundWebhookEndpointsTable.sourceInstanceId eq sourceInstanceId)
                }.orderBy(
                    InboundWebhookEndpointsTable.createdAtMs to SortOrder.ASC,
                    InboundWebhookEndpointsTable.id to SortOrder.ASC,
                ).map { it.toInboundWebhookEndpointRecord() }
        }

    override suspend fun insert(
        record: InboundWebhookEndpointRecord,
    ): Either<MiruError.PersistenceError, InboundWebhookEndpointRecord> =
        database.exposedQuery("inbound_webhook_insert") {
            val encodedTopics = encodeAllowedTopics(record.allowedTopics)
            InboundWebhookEndpointsTable.insert {
                it[id] = record.id
                it[name] = record.name
                it[classifierKey] = record.classifierKey
                it[sourceType] = record.sourceType
                it[sourceInstanceId] = record.sourceInstanceId
                it[allowedTopics] = encodedTopics
                it[authMode] = record.authMode.wireValue
                it[hmacScheme] = record.hmacScheme.wireValue
                it[authHeaderName] = record.authHeaderName
                it[secretHash] = record.secretHash
                it[encryptedSecret] = record.encryptedSecret
                it[secretPrefix] = record.secretPrefix
                it[externalWebhookId] = record.externalWebhookId
                it[receiverBaseUrl] = record.receiverBaseUrl
                it[enabled] = record.enabled
                it[lastReceivedAtMs] = record.lastReceivedAtMs
                it[lastEventLabel] = record.lastEventLabel
                it[createdAtMs] = record.createdAtMs
                it[updatedAtMs] = record.updatedAtMs
            }
            record.copy(allowedTopics = decodeAllowedTopics(encodedTopics))
        }

    override suspend fun update(record: InboundWebhookEndpointRecord): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("inbound_webhook_update") {
            InboundWebhookEndpointsTable.update({ InboundWebhookEndpointsTable.id eq record.id }) {
                it[name] = record.name
                it[classifierKey] = record.classifierKey
                it[sourceType] = record.sourceType
                it[sourceInstanceId] = record.sourceInstanceId
                it[allowedTopics] = encodeAllowedTopics(record.allowedTopics)
                it[hmacScheme] = record.hmacScheme.wireValue
                it[authHeaderName] = record.authHeaderName
                it[externalWebhookId] = record.externalWebhookId
                it[receiverBaseUrl] = record.receiverBaseUrl
                it[enabled] = record.enabled
                it[updatedAtMs] = record.updatedAtMs
            } > 0
        }

    override suspend fun updateWithSecret(
        record: InboundWebhookEndpointRecord,
    ): Either<MiruError.PersistenceError, InboundWebhookEndpointRecord?> =
        database.exposedQuery("inbound_webhook_update_with_secret") {
            val encodedTopics = encodeAllowedTopics(record.allowedTopics)
            val updated =
                InboundWebhookEndpointsTable.update({ InboundWebhookEndpointsTable.id eq record.id }) {
                    it[name] = record.name
                    it[classifierKey] = record.classifierKey
                    it[sourceType] = record.sourceType
                    it[sourceInstanceId] = record.sourceInstanceId
                    it[allowedTopics] = encodedTopics
                    it[hmacScheme] = record.hmacScheme.wireValue
                    it[authHeaderName] = record.authHeaderName
                    it[secretHash] = record.secretHash
                    it[encryptedSecret] = record.encryptedSecret
                    it[secretPrefix] = record.secretPrefix
                    it[externalWebhookId] = record.externalWebhookId
                    it[receiverBaseUrl] = record.receiverBaseUrl
                    it[enabled] = record.enabled
                    it[updatedAtMs] = record.updatedAtMs
                }
            if (updated == 0) {
                null
            } else {
                InboundWebhookEndpointsTable
                    .selectAll()
                    .where { InboundWebhookEndpointsTable.id eq record.id }
                    .singleOrNull()
                    ?.toInboundWebhookEndpointRecord()
            }
        }

    override suspend fun rotateSecret(
        id: String,
        secretHash: String?,
        encryptedSecret: String?,
        secretPrefix: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, InboundWebhookEndpointRecord?> =
        database.exposedQuery("inbound_webhook_rotate_secret") {
            val updated =
                InboundWebhookEndpointsTable.update({ InboundWebhookEndpointsTable.id eq id }) {
                    it[InboundWebhookEndpointsTable.secretHash] = secretHash
                    it[InboundWebhookEndpointsTable.encryptedSecret] = encryptedSecret
                    it[InboundWebhookEndpointsTable.secretPrefix] = secretPrefix
                    it[InboundWebhookEndpointsTable.updatedAtMs] = updatedAtMs
                }
            if (updated == 0) {
                null
            } else {
                InboundWebhookEndpointsTable
                    .selectAll()
                    .where { InboundWebhookEndpointsTable.id eq id }
                    .singleOrNull()
                    ?.toInboundWebhookEndpointRecord()
            }
        }

    override suspend fun recordReceiptUnconditional(
        id: String,
        receivedAtMs: Long,
        eventLabel: String?,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("inbound_webhook_record_receipt_unconditional") {
            InboundWebhookEndpointsTable.update({ InboundWebhookEndpointsTable.id eq id }) {
                it[lastReceivedAtMs] = receivedAtMs
                it[lastEventLabel] = eventLabel
            } > 0
        }

    override suspend fun recordReceiptMonotonic(
        id: String,
        receivedAtMs: Long,
        eventLabel: String?,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("inbound_webhook_record_receipt_monotonic") {
            InboundWebhookEndpointsTable.update({
                (InboundWebhookEndpointsTable.id eq id) and
                    (
                        InboundWebhookEndpointsTable.lastReceivedAtMs.isNull() or
                            (InboundWebhookEndpointsTable.lastReceivedAtMs less receivedAtMs)
                    )
            }) {
                it[lastReceivedAtMs] = receivedAtMs
                it[lastEventLabel] = eventLabel
            } > 0
        }

    override suspend fun insertReceipt(
        record: InboundWebhookReceiptRecord,
        maxRetainedRows: Int,
    ): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("inbound_webhook_receipt_insert") {
            InboundWebhookReceiptsTable.insert {
                it[id] = record.id
                it[endpointId] = record.endpointId
                it[endpointName] = record.endpointName
                it[status] = record.status.name
                it[httpStatus] = record.httpStatus
                it[outcomeCode] = record.outcomeCode
                it[eventLabel] = record.eventLabel
                it[triggeredTopics] = encodeAllowedTopics(record.triggeredTopics)
                it[errorMessage] = record.errorMessage
                it[receivedAtMs] = record.receivedAtMs
            }
            pruneOldestReceiptsInCurrentTransaction(maxRetainedRows.coerceAtLeast(0))
        }

    override suspend fun queryReceipts(
        filter: InboundWebhookReceiptFilter,
    ): Either<MiruError.PersistenceError, InboundWebhookReceiptPage> {
        val safeLimit = filter.limit.coerceIn(0, InboundWebhookReceiptFilter.MAX_LIMIT)
        val safeOffset = filter.offset.coerceAtLeast(0)
        return readDatabase.exposedReadQuery("inbound_webhook_receipt_query") {
            val predicates = mutableListOf<Op<Boolean>>()
            filter.endpointId?.let { predicates += InboundWebhookReceiptsTable.endpointId eq it }
            filter.status?.let { predicates += InboundWebhookReceiptsTable.status eq it.name }
            val condition =
                if (predicates.isEmpty()) {
                    Op.TRUE
                } else {
                    predicates.reduce { acc, next -> acc and next }
                }

            val totalCount =
                InboundWebhookReceiptsTable
                    .selectAll()
                    .where { condition }
                    .count()

            val items =
                if (safeLimit == 0) {
                    emptyList()
                } else {
                    InboundWebhookReceiptsTable
                        .selectAll()
                        .where { condition }
                        .orderBy(
                            InboundWebhookReceiptsTable.receivedAtMs to SortOrder.DESC,
                            InboundWebhookReceiptsTable.id to SortOrder.DESC,
                        ).limit(safeLimit)
                        .offset(safeOffset.toLong())
                        .map { it.toInboundWebhookReceiptRecord() }
                }

            InboundWebhookReceiptPage(
                items = items,
                totalCount = totalCount,
                limit = safeLimit,
                offset = safeOffset,
            )
        }
    }

    override suspend fun deleteById(id: String): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("inbound_webhook_delete_by_id") {
            InboundWebhookEndpointsTable.deleteWhere { InboundWebhookEndpointsTable.id eq id } > 0
        }

    override suspend fun deleteBySource(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("inbound_webhook_delete_by_source") {
            InboundWebhookEndpointsTable.deleteWhere {
                (InboundWebhookEndpointsTable.sourceType eq sourceType) and
                    (InboundWebhookEndpointsTable.sourceInstanceId eq sourceInstanceId)
            }
        }

    private fun pruneOldestReceiptsInCurrentTransaction(cap: Int): Int {
        val total = InboundWebhookReceiptsTable.selectAll().count()
        if (total <= cap) {
            return 0
        }
        val excess = (total - cap).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val idsToDelete =
            InboundWebhookReceiptsTable
                .select(InboundWebhookReceiptsTable.id)
                .orderBy(
                    InboundWebhookReceiptsTable.receivedAtMs to SortOrder.ASC,
                    InboundWebhookReceiptsTable.id to SortOrder.ASC,
                ).limit(excess)
                .map { it[InboundWebhookReceiptsTable.id] }

        var deleted = 0
        for (batch in idsToDelete.chunked(RECEIPT_PRUNE_BATCH_SIZE)) {
            deleted += InboundWebhookReceiptsTable.deleteWhere { InboundWebhookReceiptsTable.id inList batch }
        }
        return deleted
    }
}

private fun encodeAllowedTopics(topics: Collection<InboundWebhookTopic>): String =
    topics
        .map { it.wireValue }
        .distinct()
        .sorted()
        .joinToString(",")

private fun decodeAllowedTopics(raw: String): Set<InboundWebhookTopic> =
    raw
        .split(',')
        .asSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .mapNotNull { token ->
            val parsed = InboundWebhookTopic.fromWireValue(token)
            if (parsed == null) {
                inboundWebhookRepoLogger.warn("Ignoring unknown allowed_topics token '{}' in inbound_webhook_endpoints", token)
            }
            parsed
        }.toCollection(LinkedHashSet())

private fun ResultRow.toInboundWebhookEndpointRecord(): InboundWebhookEndpointRecord {
    val rawAuthMode = this[InboundWebhookEndpointsTable.authMode]
    val parsedAuthMode =
        requireNotNull(InboundWebhookAuthMode.fromWireValue(rawAuthMode)) {
            "Unknown auth_mode '$rawAuthMode' in inbound_webhook_endpoints"
        }
    val rawHmacScheme = this[InboundWebhookEndpointsTable.hmacScheme]
    val parsedHmacScheme =
        requireNotNull(InboundWebhookHmacScheme.fromWireValue(rawHmacScheme)) {
            "Unknown hmac_scheme '$rawHmacScheme' in inbound_webhook_endpoints"
        }
    return InboundWebhookEndpointRecord(
        id = this[InboundWebhookEndpointsTable.id],
        name = this[InboundWebhookEndpointsTable.name],
        classifierKey = this[InboundWebhookEndpointsTable.classifierKey],
        sourceType = this[InboundWebhookEndpointsTable.sourceType],
        sourceInstanceId = this[InboundWebhookEndpointsTable.sourceInstanceId],
        allowedTopics = decodeAllowedTopics(this[InboundWebhookEndpointsTable.allowedTopics]),
        authMode = parsedAuthMode,
        hmacScheme = parsedHmacScheme,
        authHeaderName = this[InboundWebhookEndpointsTable.authHeaderName],
        secretHash = this[InboundWebhookEndpointsTable.secretHash],
        encryptedSecret = this[InboundWebhookEndpointsTable.encryptedSecret],
        secretPrefix = this[InboundWebhookEndpointsTable.secretPrefix],
        externalWebhookId = this[InboundWebhookEndpointsTable.externalWebhookId],
        receiverBaseUrl = this[InboundWebhookEndpointsTable.receiverBaseUrl],
        enabled = this[InboundWebhookEndpointsTable.enabled],
        lastReceivedAtMs = this[InboundWebhookEndpointsTable.lastReceivedAtMs],
        lastEventLabel = this[InboundWebhookEndpointsTable.lastEventLabel],
        createdAtMs = this[InboundWebhookEndpointsTable.createdAtMs],
        updatedAtMs = this[InboundWebhookEndpointsTable.updatedAtMs],
    )
}

private fun ResultRow.toInboundWebhookReceiptRecord(): InboundWebhookReceiptRecord =
    InboundWebhookReceiptRecord(
        id = this[InboundWebhookReceiptsTable.id],
        endpointId = this[InboundWebhookReceiptsTable.endpointId],
        endpointName = this[InboundWebhookReceiptsTable.endpointName],
        status = InboundWebhookReceiptStatus.valueOf(this[InboundWebhookReceiptsTable.status]),
        httpStatus = this[InboundWebhookReceiptsTable.httpStatus],
        outcomeCode = this[InboundWebhookReceiptsTable.outcomeCode],
        eventLabel = this[InboundWebhookReceiptsTable.eventLabel],
        triggeredTopics = decodeAllowedTopics(this[InboundWebhookReceiptsTable.triggeredTopics]).toList(),
        errorMessage = this[InboundWebhookReceiptsTable.errorMessage],
        receivedAtMs = this[InboundWebhookReceiptsTable.receivedAtMs],
    )
