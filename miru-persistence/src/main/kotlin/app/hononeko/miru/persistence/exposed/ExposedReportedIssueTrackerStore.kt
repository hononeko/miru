package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerFilingRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerFilingState
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageDirection
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageRecord
import app.hononeko.miru.persistence.table.ReportedIssueTrackerFilingsTable
import app.hononeko.miru.persistence.table.ReportedIssueTrackerMessagesTable
import app.hononeko.miru.persistence.table.ReportedIssuesCacheTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.util.Locale

private const val MAX_TRACKER_ID_BATCH_CHUNK = 200

/**
 * Persistence store for native `issue_tracker.v1` filing idempotency/settlement,
 * monotonic `status_generation` updates, and cursor-ordered comment relay messages (MRU-380).
 */
internal class ExposedReportedIssueTrackerStore(
    private val database: Database,
    private val readDatabase: Database,
) {
    suspend fun findByIdsForSource(
        sourceType: String,
        sourceInstanceId: String,
        ids: Collection<String>,
    ): Either<MiruError.PersistenceError, List<ReportedIssueCacheRecord>> {
        val cleanIds = ids.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct()
        if (cleanIds.isEmpty()) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("reported_issues_find_by_ids_for_source") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            val results = ArrayList<ReportedIssueCacheRecord>(cleanIds.size)
            for (chunk in cleanIds.chunked(MAX_TRACKER_ID_BATCH_CHUNK)) {
                ReportedIssuesCacheTable
                    .selectAll()
                    .where {
                        (ReportedIssuesCacheTable.sourceType eq normType) and
                            (ReportedIssuesCacheTable.sourceInstanceId eq sourceInstanceId) and
                            (ReportedIssuesCacheTable.id inList chunk)
                    }.mapTo(results) { it.toReportedIssueCacheRecord() }
            }
            results
        }
    }

    suspend fun findByFilingRef(
        sourceType: String,
        sourceInstanceId: String,
        filingRef: String,
    ): Either<MiruError.PersistenceError, ReportedIssueCacheRecord?> =
        readDatabase.exposedReadQuery("reported_issues_find_by_filing_ref") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            ReportedIssuesCacheTable
                .selectAll()
                .where {
                    (ReportedIssuesCacheTable.sourceType eq normType) and
                        (ReportedIssuesCacheTable.sourceInstanceId eq sourceInstanceId) and
                        (ReportedIssuesCacheTable.filingRef eq filingRef)
                }.singleOrNull()
                ?.toReportedIssueCacheRecord()
        }

    suspend fun findTrackerFiling(
        sourceType: String,
        sourceInstanceId: String,
        filingRef: String,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerFilingRecord?> =
        readDatabase.exposedReadQuery("reported_issue_tracker_filing_find") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            ReportedIssueTrackerFilingsTable
                .selectAll()
                .where {
                    (ReportedIssueTrackerFilingsTable.sourceType eq normType) and
                        (ReportedIssueTrackerFilingsTable.sourceInstanceId eq sourceInstanceId) and
                        (ReportedIssueTrackerFilingsTable.filingRef eq filingRef)
                }.singleOrNull()
                ?.toTrackerFilingRecord()
        }

    suspend fun upsertTrackerFiling(
        filing: ReportedIssueTrackerFilingRecord,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerFilingRecord> =
        database.exposedQuery("reported_issue_tracker_filing_upsert") {
            val normType = filing.sourceType.trim().lowercase(Locale.ROOT)
            ReportedIssueTrackerFilingsTable.upsert(
                ReportedIssueTrackerFilingsTable.sourceType,
                ReportedIssueTrackerFilingsTable.sourceInstanceId,
                ReportedIssueTrackerFilingsTable.filingRef,
            ) {
                it[sourceType] = normType
                it[sourceInstanceId] = filing.sourceInstanceId
                it[filingRef] = filing.filingRef
                it[issueId] = filing.issueId
                it[siloIssueId] = filing.siloIssueId
                it[state] = filing.state.wireValue
                it[settledAtMs] = filing.settledAtMs
                it[createdAtMs] = filing.createdAtMs
            }
            filing.copy(sourceType = normType)
        }

    @Suppress("LongParameterList")
    suspend fun applyTrackerStatusGeneration(
        sourceType: String,
        sourceInstanceId: String,
        issueId: String,
        status: CanonicalIssueStatus,
        generation: Long,
        updatedAtMs: Long,
        resolvedAtMs: Long?,
    ): Either<MiruError.PersistenceError, ReportedIssueCacheRecord?> =
        database.exposedQuery("reported_issue_apply_status_generation") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            val existing =
                ReportedIssuesCacheTable
                    .selectAll()
                    .where {
                        (ReportedIssuesCacheTable.id eq issueId) and
                            (ReportedIssuesCacheTable.sourceType eq normType) and
                            (ReportedIssuesCacheTable.sourceInstanceId eq sourceInstanceId)
                    }.singleOrNull()
                    ?.toReportedIssueCacheRecord()
                    ?: return@exposedQuery null

            // Monotonic status_generation rule per silo-plugin-sdk:
            // Apply only when generation is strictly newer than the last accepted generation
            // (or when generation == 0 and no generation has been accepted yet).
            val shouldApply =
                when {
                    generation > existing.statusGeneration -> true
                    generation == 0L && existing.statusGeneration == 0L -> true
                    else -> false
                }
            if (!shouldApply) {
                return@exposedQuery existing
            }

            val nextGeneration = maxOf(existing.statusGeneration, generation)
            ReportedIssuesCacheTable.update({
                (ReportedIssuesCacheTable.id eq issueId) and
                    (ReportedIssuesCacheTable.sourceType eq normType) and
                    (ReportedIssuesCacheTable.sourceInstanceId eq sourceInstanceId)
            }) {
                it[ReportedIssuesCacheTable.status] = status.wireValue
                it[ReportedIssuesCacheTable.statusGeneration] = nextGeneration
                it[ReportedIssuesCacheTable.updatedAtMs] = maxOf(existing.updatedAtMs, updatedAtMs)
                it[ReportedIssuesCacheTable.resolvedAtMs] =
                    if (status == CanonicalIssueStatus.OPEN) null else (resolvedAtMs ?: existing.resolvedAtMs ?: updatedAtMs)
                it[ReportedIssuesCacheTable.syncedAtMs] = updatedAtMs
                it[ReportedIssuesCacheTable.trackerManaged] = true
            }

            ReportedIssuesCacheTable
                .selectAll()
                .where { ReportedIssuesCacheTable.id eq issueId }
                .single()
                .toReportedIssueCacheRecord()
        }

    suspend fun findTrackerMessageBySiloId(
        issueId: String,
        siloMessageId: String,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerMessageRecord?> =
        readDatabase.exposedReadQuery("reported_issue_tracker_message_find_by_silo_id") {
            ReportedIssueTrackerMessagesTable
                .selectAll()
                .where {
                    (ReportedIssueTrackerMessagesTable.issueId eq issueId) and
                        (ReportedIssueTrackerMessagesTable.siloMessageId eq siloMessageId)
                }.singleOrNull()
                ?.toTrackerMessageRecord()
        }

    suspend fun insertTrackerMessage(
        message: ReportedIssueTrackerMessageRecord,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerMessageRecord> =
        database.exposedQuery("reported_issue_tracker_message_insert") {
            val normType = message.sourceType.trim().lowercase(Locale.ROOT)
            val generatedCursorId =
                ReportedIssueTrackerMessagesTable.insert {
                    it[externalMessageId] = message.externalMessageId
                    it[issueId] = message.issueId
                    it[sourceType] = normType
                    it[sourceInstanceId] = message.sourceInstanceId
                    it[direction] = message.direction.wireValue
                    it[siloMessageId] = message.siloMessageId
                    it[siloSeq] = message.siloSeq
                    it[authorRole] = message.authorRole
                    it[authorLabel] = message.authorLabel
                    it[body] = message.body
                    it[reporterVisible] = message.reporterVisible
                    it[createdAtMs] = message.createdAtMs
                }[ReportedIssueTrackerMessagesTable.cursorId]
            message.copy(cursorId = generatedCursorId, sourceType = normType)
        }

    suspend fun findTrackerMessagesAfterCursor(
        issueId: String,
        afterCursorId: Long,
        limit: Int,
        direction: ReportedIssueTrackerMessageDirection?,
    ): Either<MiruError.PersistenceError, List<ReportedIssueTrackerMessageRecord>> =
        readDatabase.exposedReadQuery("reported_issue_tracker_message_find_after_cursor") {
            val safeLimit = limit.coerceIn(1, 100)
            ReportedIssueTrackerMessagesTable
                .selectAll()
                .where {
                    val base =
                        (ReportedIssueTrackerMessagesTable.issueId eq issueId) and
                            (ReportedIssueTrackerMessagesTable.cursorId greater afterCursorId)
                    if (direction != null) {
                        base and (ReportedIssueTrackerMessagesTable.direction eq direction.wireValue)
                    } else {
                        base
                    }
                }.orderBy(ReportedIssueTrackerMessagesTable.cursorId to SortOrder.ASC)
                .limit(safeLimit)
                .map { it.toTrackerMessageRecord() }
        }

    suspend fun findTrackerMessagesForIssue(
        issueId: String,
    ): Either<MiruError.PersistenceError, List<ReportedIssueTrackerMessageRecord>> =
        readDatabase.exposedReadQuery("reported_issue_tracker_message_find_for_issue") {
            ReportedIssueTrackerMessagesTable
                .selectAll()
                .where { ReportedIssueTrackerMessagesTable.issueId eq issueId }
                .orderBy(ReportedIssueTrackerMessagesTable.cursorId to SortOrder.ASC)
                .map { it.toTrackerMessageRecord() }
        }
}

private fun ResultRow.toTrackerFilingRecord(): ReportedIssueTrackerFilingRecord =
    ReportedIssueTrackerFilingRecord(
        sourceType = this[ReportedIssueTrackerFilingsTable.sourceType],
        sourceInstanceId = this[ReportedIssueTrackerFilingsTable.sourceInstanceId],
        filingRef = this[ReportedIssueTrackerFilingsTable.filingRef],
        issueId = this[ReportedIssueTrackerFilingsTable.issueId],
        siloIssueId = this[ReportedIssueTrackerFilingsTable.siloIssueId],
        state = ReportedIssueTrackerFilingState.parse(this[ReportedIssueTrackerFilingsTable.state]),
        settledAtMs = this[ReportedIssueTrackerFilingsTable.settledAtMs],
        createdAtMs = this[ReportedIssueTrackerFilingsTable.createdAtMs],
    )

private fun ResultRow.toTrackerMessageRecord(): ReportedIssueTrackerMessageRecord =
    ReportedIssueTrackerMessageRecord(
        cursorId = this[ReportedIssueTrackerMessagesTable.cursorId],
        externalMessageId = this[ReportedIssueTrackerMessagesTable.externalMessageId],
        issueId = this[ReportedIssueTrackerMessagesTable.issueId],
        sourceType = this[ReportedIssueTrackerMessagesTable.sourceType],
        sourceInstanceId = this[ReportedIssueTrackerMessagesTable.sourceInstanceId],
        direction = ReportedIssueTrackerMessageDirection.parse(this[ReportedIssueTrackerMessagesTable.direction]),
        siloMessageId = this[ReportedIssueTrackerMessagesTable.siloMessageId],
        siloSeq = this[ReportedIssueTrackerMessagesTable.siloSeq],
        authorRole = this[ReportedIssueTrackerMessagesTable.authorRole],
        authorLabel = this[ReportedIssueTrackerMessagesTable.authorLabel],
        body = this[ReportedIssueTrackerMessagesTable.body],
        reporterVisible = this[ReportedIssueTrackerMessagesTable.reporterVisible],
        createdAtMs = this[ReportedIssueTrackerMessagesTable.createdAtMs],
    )
