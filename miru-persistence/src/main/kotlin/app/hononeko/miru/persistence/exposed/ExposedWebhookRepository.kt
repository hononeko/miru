package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.WebhookDeliveryFilter
import app.hononeko.miru.persistence.model.WebhookDeliveryPage
import app.hononeko.miru.persistence.model.WebhookDeliveryRecord
import app.hononeko.miru.persistence.model.WebhookDeliveryStatus
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookServerScope
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.table.WebhookDeliveriesTable
import app.hononeko.miru.persistence.table.WebhookTargetServersTable
import app.hononeko.miru.persistence.table.WebhookTargetsTable
import arrow.core.Either
import arrow.core.raise.either
import org.slf4j.LoggerFactory
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import app.hononeko.miru.persistence.repository.WebhookDeliveryRepository
import app.hononeko.miru.persistence.repository.WebhookTargetRepository

private const val PRUNE_BATCH_SIZE = 500
private val webhookRepoLogger = LoggerFactory.getLogger("app.hononeko.miru.persistence.exposed.ExposedWebhookRepository")

class ExposedWebhookTargetRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : WebhookTargetRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<WebhookTargetRecord>> =
        readDatabase.exposedReadQuery("webhook_target_find_all") {
            val rows =
                WebhookTargetsTable
                    .selectAll()
                    .orderBy(
                        WebhookTargetsTable.createdAtMs to SortOrder.ASC,
                        WebhookTargetsTable.id to SortOrder.ASC,
                    ).toList()
            val serverIdsByTarget = loadServerIdsByTarget(rows.map { it[WebhookTargetsTable.id] })
            rows.map { row -> row.toWebhookTargetRecord(serverIdsByTarget[row[WebhookTargetsTable.id]].orEmpty()) }
        }

    override suspend fun findEnabled(): Either<MiruError.PersistenceError, List<WebhookTargetRecord>> =
        readDatabase.exposedReadQuery("webhook_target_find_enabled") {
            val rows =
                WebhookTargetsTable
                    .selectAll()
                    .where { WebhookTargetsTable.enabled eq true }
                    .orderBy(
                        WebhookTargetsTable.createdAtMs to SortOrder.ASC,
                        WebhookTargetsTable.id to SortOrder.ASC,
                    ).toList()
            val serverIdsByTarget = loadServerIdsByTarget(rows.map { it[WebhookTargetsTable.id] })
            rows.map { row -> row.toWebhookTargetRecord(serverIdsByTarget[row[WebhookTargetsTable.id]].orEmpty()) }
        }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, WebhookTargetRecord?> =
        readDatabase.exposedReadQuery("webhook_target_find_by_id") {
            val row =
                WebhookTargetsTable
                    .selectAll()
                    .where { WebhookTargetsTable.id eq id }
                    .singleOrNull()
                    ?: return@exposedReadQuery null
            val serverIds = loadServerIdsByTarget(listOf(id))[id].orEmpty()
            row.toWebhookTargetRecord(serverIds)
        }

    override suspend fun insert(record: WebhookTargetRecord): Either<MiruError.PersistenceError, WebhookTargetRecord> =
        database.exposedQuery("webhook_target_insert") {
            val effectiveServerIds = normalizeScopedServerIds(record.serverScope, record.serverIds)
            WebhookTargetsTable.insert {
                it[id] = record.id
                it[name] = record.name
                it[url] = record.url
                it[enabled] = record.enabled
                it[subscribedEvents] = encodeSubscribedEvents(record.subscribedEvents)
                it[encryptedSigningSecret] = record.encryptedSigningSecret
                it[authHeaderName] = record.authHeaderName
                it[encryptedAuthHeaderValue] = record.encryptedAuthHeaderValue
                it[cooldownSeconds] = record.cooldownSeconds
                it[concurrentStreamThreshold] = record.concurrentStreamThreshold
                it[bufferingSpikeThreshold] = record.bufferingSpikeThreshold
                it[bufferingWindowSeconds] = record.bufferingWindowSeconds
                it[transcode4kOnly] = record.transcode4kOnly
                it[transcodeSwOnly] = record.transcodeSwOnly
                it[bandwidthThresholdMbps] = record.bandwidthThresholdMbps
                it[bandwidthWanOnly] = record.bandwidthWanOnly
                it[staleMediaUnwatchedDays] = record.staleMediaUnwatchedDays
                it[serverScope] = record.serverScope.name
                it[createdAtMs] = record.createdAtMs
                it[updatedAtMs] = record.updatedAtMs
            }
            replaceTargetServerLinks(record.id, effectiveServerIds)
            record.copy(serverIds = effectiveServerIds)
        }

    override suspend fun update(record: WebhookTargetRecord): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("webhook_target_update") {
            val effectiveServerIds = normalizeScopedServerIds(record.serverScope, record.serverIds)
            val updated =
                WebhookTargetsTable.update({ WebhookTargetsTable.id eq record.id }) {
                    it[name] = record.name
                    it[url] = record.url
                    it[enabled] = record.enabled
                    it[subscribedEvents] = encodeSubscribedEvents(record.subscribedEvents)
                    it[encryptedSigningSecret] = record.encryptedSigningSecret
                    it[authHeaderName] = record.authHeaderName
                    it[encryptedAuthHeaderValue] = record.encryptedAuthHeaderValue
                    it[cooldownSeconds] = record.cooldownSeconds
                    it[concurrentStreamThreshold] = record.concurrentStreamThreshold
                    it[bufferingSpikeThreshold] = record.bufferingSpikeThreshold
                    it[bufferingWindowSeconds] = record.bufferingWindowSeconds
                    it[transcode4kOnly] = record.transcode4kOnly
                    it[transcodeSwOnly] = record.transcodeSwOnly
                    it[bandwidthThresholdMbps] = record.bandwidthThresholdMbps
                    it[bandwidthWanOnly] = record.bandwidthWanOnly
                    it[staleMediaUnwatchedDays] = record.staleMediaUnwatchedDays
                    it[serverScope] = record.serverScope.name
                    it[updatedAtMs] = record.updatedAtMs
                }
            if (updated > 0) {
                replaceTargetServerLinks(record.id, effectiveServerIds)
            }
            updated > 0
        }

    override suspend fun deleteById(id: String): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("webhook_target_delete") {
            WebhookTargetsTable.deleteWhere { WebhookTargetsTable.id eq id } > 0
        }
}

class ExposedWebhookDeliveryRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : WebhookDeliveryRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun insert(record: WebhookDeliveryRecord): Either<MiruError.PersistenceError, WebhookDeliveryRecord> =
        database.exposedQuery("webhook_delivery_insert") {
            insertDeliveryRow(record)
            record
        }

    override suspend fun update(record: WebhookDeliveryRecord): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("webhook_delivery_update") {
            updateDeliveryRow(record)
        }

    override suspend fun query(filter: WebhookDeliveryFilter): Either<MiruError.PersistenceError, WebhookDeliveryPage> {
        val safeLimit = filter.limit.coerceAtLeast(0)
        val safeOffset = filter.offset.coerceAtLeast(0)
        return readDatabase.exposedReadQuery("webhook_delivery_query") {
            val predicates = mutableListOf<Op<Boolean>>()
            filter.targetId?.let { predicates += WebhookDeliveriesTable.targetId eq it }
            filter.eventType?.let { predicates += WebhookDeliveriesTable.eventType eq it }
            filter.status?.let { predicates += WebhookDeliveriesTable.status eq it.name }
            val condition =
                if (predicates.isEmpty()) {
                    Op.TRUE
                } else {
                    predicates.reduce { acc, next -> acc and next }
                }

            val totalCount =
                WebhookDeliveriesTable
                    .selectAll()
                    .where { condition }
                    .count()

            val items =
                if (safeLimit == 0) {
                    emptyList()
                } else {
                    WebhookDeliveriesTable
                        .selectAll()
                        .where { condition }
                        .orderBy(
                            WebhookDeliveriesTable.createdAtMs to SortOrder.DESC,
                            WebhookDeliveriesTable.id to SortOrder.DESC,
                        ).limit(safeLimit)
                        .offset(safeOffset.toLong())
                        .map { it.toWebhookDeliveryRecord() }
                }

            WebhookDeliveryPage(
                items = items,
                totalCount = totalCount,
                limit = safeLimit,
                offset = safeOffset,
            )
        }
    }

    override suspend fun pruneOldest(maxRows: Int): Either<MiruError.PersistenceError, Int> =
        either {
            val cap = maxRows.coerceAtLeast(0)
            val observedTotal =
                readDatabase
                    .exposedReadQuery("webhook_delivery_prune_check") {
                        WebhookDeliveriesTable.selectAll().count()
                    }.bind()
            if (observedTotal <= cap) {
                return@either 0
            }
            database
                .exposedQuery("webhook_delivery_prune") {
                    pruneOldestInCurrentTransaction(cap)
                }.bind()
        }

    override suspend fun recordFinalDelivery(
        record: WebhookDeliveryRecord,
        alreadyInserted: Boolean,
        maxRetainedRows: Int,
    ): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("webhook_delivery_record_final") {
            if (alreadyInserted) {
                updateDeliveryRow(record)
            } else {
                insertDeliveryRow(record)
            }
            pruneOldestInCurrentTransaction(maxRetainedRows.coerceAtLeast(0))
        }

    private fun insertDeliveryRow(record: WebhookDeliveryRecord) {
        WebhookDeliveriesTable.insert {
            it[id] = record.id
            it[targetId] = record.targetId
            it[targetName] = record.targetName
            it[eventId] = record.eventId
            it[eventType] = record.eventType
            it[status] = record.status.name
            it[attemptCount] = record.attemptCount
            it[httpStatus] = record.httpStatus
            it[durationMs] = record.durationMs
            it[errorMessage] = record.errorMessage
            it[createdAtMs] = record.createdAtMs
            it[completedAtMs] = record.completedAtMs
        }
    }

    private fun updateDeliveryRow(record: WebhookDeliveryRecord): Boolean =
        WebhookDeliveriesTable.update({ WebhookDeliveriesTable.id eq record.id }) {
            it[targetName] = record.targetName
            it[status] = record.status.name
            it[attemptCount] = record.attemptCount
            it[httpStatus] = record.httpStatus
            it[durationMs] = record.durationMs
            it[errorMessage] = record.errorMessage
            it[completedAtMs] = record.completedAtMs
        } > 0

    private fun pruneOldestInCurrentTransaction(cap: Int): Int {
        val total = WebhookDeliveriesTable.selectAll().count()
        if (total <= cap) {
            return 0
        }
        val excess = (total - cap).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val idsToDelete =
            WebhookDeliveriesTable
                .select(WebhookDeliveriesTable.id)
                .orderBy(
                    WebhookDeliveriesTable.createdAtMs to SortOrder.ASC,
                    WebhookDeliveriesTable.id to SortOrder.ASC,
                ).limit(excess)
                .map { it[WebhookDeliveriesTable.id] }

        var deleted = 0
        for (batch in idsToDelete.chunked(PRUNE_BATCH_SIZE)) {
            deleted += WebhookDeliveriesTable.deleteWhere { WebhookDeliveriesTable.id inList batch }
        }
        return deleted
    }
}

private fun encodeSubscribedEvents(events: List<WebhookEventType>): String =
    MiruJson.encodeToString(events.map { it.eventKey })

private fun decodeSubscribedEvents(raw: String): List<WebhookEventType> =
    Either
        .catch { MiruJson.decodeFromString<List<String>>(raw) }
        .fold(
            ifLeft = { error ->
                webhookRepoLogger.warn("Malformed subscribed_events JSON in webhook_targets: {}", error.message)
                emptyList()
            },
            ifRight = { keys -> keys.mapNotNull { WebhookEventType.fromKey(it) }.distinct() },
        )

private fun loadServerIdsByTarget(targetIds: List<String>): Map<String, List<String>> {
    if (targetIds.isEmpty()) return emptyMap()
    val grouped = linkedMapOf<String, MutableList<String>>()
    WebhookTargetServersTable
        .selectAll()
        .where { WebhookTargetServersTable.targetId inList targetIds }
        .orderBy(WebhookTargetServersTable.serverId to SortOrder.ASC)
        .forEach { row ->
            grouped
                .getOrPut(row[WebhookTargetServersTable.targetId]) { mutableListOf() }
                .add(row[WebhookTargetServersTable.serverId])
        }
    return grouped
}

private fun normalizeScopedServerIds(
    scope: WebhookServerScope,
    serverIds: List<String>,
): List<String> =
    when (scope) {
        WebhookServerScope.ALL -> emptyList()
        WebhookServerScope.SELECTED ->
            serverIds
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
    }

private fun replaceTargetServerLinks(
    targetId: String,
    serverIds: List<String>,
) {
    WebhookTargetServersTable.deleteWhere { WebhookTargetServersTable.targetId eq targetId }
    for (sid in serverIds) {
        WebhookTargetServersTable.insert {
            it[WebhookTargetServersTable.targetId] = targetId
            it[WebhookTargetServersTable.serverId] = sid
        }
    }
}

private fun parseServerScope(raw: String): WebhookServerScope =
    WebhookServerScope.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
        ?: WebhookServerScope.ALL

private fun ResultRow.toWebhookTargetRecord(serverIds: List<String>): WebhookTargetRecord =
    WebhookTargetRecord(
        id = this[WebhookTargetsTable.id],
        name = this[WebhookTargetsTable.name],
        url = this[WebhookTargetsTable.url],
        enabled = this[WebhookTargetsTable.enabled],
        subscribedEvents = decodeSubscribedEvents(this[WebhookTargetsTable.subscribedEvents]),
        encryptedSigningSecret = this[WebhookTargetsTable.encryptedSigningSecret],
        authHeaderName = this[WebhookTargetsTable.authHeaderName],
        encryptedAuthHeaderValue = this[WebhookTargetsTable.encryptedAuthHeaderValue],
        cooldownSeconds = this[WebhookTargetsTable.cooldownSeconds],
        concurrentStreamThreshold = this[WebhookTargetsTable.concurrentStreamThreshold],
        bufferingSpikeThreshold = this[WebhookTargetsTable.bufferingSpikeThreshold],
        bufferingWindowSeconds = this[WebhookTargetsTable.bufferingWindowSeconds],
        transcode4kOnly = this[WebhookTargetsTable.transcode4kOnly],
        transcodeSwOnly = this[WebhookTargetsTable.transcodeSwOnly],
        bandwidthThresholdMbps = this[WebhookTargetsTable.bandwidthThresholdMbps],
        bandwidthWanOnly = this[WebhookTargetsTable.bandwidthWanOnly],
        staleMediaUnwatchedDays = this[WebhookTargetsTable.staleMediaUnwatchedDays],
        serverScope = parseServerScope(this[WebhookTargetsTable.serverScope]),
        serverIds = serverIds,
        createdAtMs = this[WebhookTargetsTable.createdAtMs],
        updatedAtMs = this[WebhookTargetsTable.updatedAtMs],
    )

private fun ResultRow.toWebhookDeliveryRecord(): WebhookDeliveryRecord =
    WebhookDeliveryRecord(
        id = this[WebhookDeliveriesTable.id],
        targetId = this[WebhookDeliveriesTable.targetId],
        targetName = this[WebhookDeliveriesTable.targetName],
        eventId = this[WebhookDeliveriesTable.eventId],
        eventType = this[WebhookDeliveriesTable.eventType],
        status = WebhookDeliveryStatus.valueOf(this[WebhookDeliveriesTable.status]),
        attemptCount = this[WebhookDeliveriesTable.attemptCount],
        httpStatus = this[WebhookDeliveriesTable.httpStatus],
        durationMs = this[WebhookDeliveriesTable.durationMs],
        errorMessage = this[WebhookDeliveriesTable.errorMessage],
        createdAtMs = this[WebhookDeliveriesTable.createdAtMs],
        completedAtMs = this[WebhookDeliveriesTable.completedAtMs],
    )
