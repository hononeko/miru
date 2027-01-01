package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueActivity
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueJsonCodec
import app.hononeko.miru.persistence.model.ReportedIssueTrackerFilingRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerFilingState
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageDirection
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageRecord
import app.hononeko.miru.persistence.model.TrackerFilingAttemptResult
import app.hononeko.miru.persistence.model.TrackerFindAttemptResult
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
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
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
@Suppress("TooManyFunctions")
internal class ExposedReportedIssueTrackerStore(
    private val database: Database,
    private val readDatabase: Database,
    private val insertIssueInTx: JdbcTransaction.(ReportedIssueCacheRecord) -> ReportedIssueCacheRecord,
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
                }.limit(1)
                .firstOrNull()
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
                }.limit(1)
                .firstOrNull()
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
                onUpdateExclude = listOf(ReportedIssueTrackerFilingsTable.createdAtMs),
            ) {
                it[sourceType] = normType
                it[sourceInstanceId] = filing.sourceInstanceId
                it[serverId] = filing.serverId
                it[filingRef] = filing.filingRef
                it[issueId] = filing.issueId
                it[siloIssueId] = filing.siloIssueId
                it[state] = filing.state.wireValue
                it[settledAtMs] = filing.settledAtMs
                it[createdAtMs] = filing.createdAtMs
            }
            ReportedIssueTrackerFilingsTable
                .selectAll()
                .where {
                    (ReportedIssueTrackerFilingsTable.sourceType eq normType) and
                        (ReportedIssueTrackerFilingsTable.sourceInstanceId eq filing.sourceInstanceId) and
                        (ReportedIssueTrackerFilingsTable.filingRef eq filing.filingRef)
                }.single()
                .toTrackerFilingRecord()
        }

    /**
     * Atomically claims `(sourceType, sourceInstanceId, filingRef)` or resolves an existing filing/issue
     * inside a single write transaction so `CreateIssue` never clobbers a `SETTLED` fence and
     * concurrent retries never emit duplicate notifications.
     */
    suspend fun fileTrackerIssue(
        filing: ReportedIssueTrackerFilingRecord,
        candidateIssue: ReportedIssueCacheRecord,
    ): Either<MiruError.PersistenceError, TrackerFilingAttemptResult> =
        database.exposedQuery("reported_issue_tracker_file_issue") {
            val dialect = SqlDialectOps.forTransaction(this)
            val normType = filing.sourceType.trim().lowercase(Locale.ROOT)
            val normalizedCandidate = candidateIssue.copy(sourceType = normType)
            val inserted =
                insertTrackerFilingIfAbsent(
                    dialect = dialect,
                    filing =
                        filing.copy(
                            sourceType = normType,
                            issueId = null,
                            state = ReportedIssueTrackerFilingState.FILED,
                            settledAtMs = null,
                        ),
                )

            if (inserted == 0) {
                resolveExistingFilingForCreate(
                    dialect = dialect,
                    normType = normType,
                    filing = filing,
                    candidateIssue = normalizedCandidate,
                )
            } else {
                completeWonFilingClaim(
                    dialect = dialect,
                    normType = normType,
                    filing = filing,
                    candidateIssue = normalizedCandidate,
                )
            }
        }

    /**
     * Atomically checks an existing `filingRef` or inserts a `SETTLED` fence in a single write transaction.
     * Short-circuits immediately when `existingFiling.state == SETTLED`.
     */
    @Suppress("LongParameterList")
    suspend fun settleOrFindTrackerFiling(
        sourceType: String,
        sourceInstanceId: String,
        serverId: String?,
        filingRef: String,
        siloIssueId: String?,
        nowMs: Long,
    ): Either<MiruError.PersistenceError, TrackerFindAttemptResult> =
        database.exposedQuery("reported_issue_tracker_settle_or_find") {
            val dialect = SqlDialectOps.forTransaction(this)
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            val settledCandidate =
                ReportedIssueTrackerFilingRecord(
                    sourceType = normType,
                    sourceInstanceId = sourceInstanceId,
                    serverId = serverId,
                    filingRef = filingRef,
                    issueId = null,
                    siloIssueId = siloIssueId,
                    state = ReportedIssueTrackerFilingState.SETTLED,
                    settledAtMs = nowMs,
                    createdAtMs = nowMs,
                )
            val inserted = insertTrackerFilingIfAbsent(dialect = dialect, filing = settledCandidate)

            if (inserted == 0) {
                val existingFiling = lockTrackerFiling(dialect, normType, sourceInstanceId, filingRef)
                if (existingFiling.state == ReportedIssueTrackerFilingState.SETTLED) {
                    return@exposedQuery TrackerFindAttemptResult.NotFound(existingFiling)
                }
                val issue =
                    resolveFiledIssueInTx(
                        normType = normType,
                        sourceInstanceId = sourceInstanceId,
                        filingRef = filingRef,
                        issueId = existingFiling.issueId,
                        siloIssueId = siloIssueId ?: existingFiling.siloIssueId,
                    )
                if (issue != null) {
                    if (existingFiling.issueId != issue.id) {
                        updateFilingIssueLink(normType, sourceInstanceId, filingRef, issue.id, issue.externalIssueId)
                    }
                    TrackerFindAttemptResult.Found(issue, existingFiling.copy(issueId = issue.id))
                } else {
                    TrackerFindAttemptResult.NotFound(existingFiling)
                }
            } else {
                // Edge case: if an issue already carries this exact filing_ref (e.g. pre-seeded without a
                // filings row), promote the fence to FILED so FindIssue remains consistent.
                val existingByRef = findIssueByFilingRefInTx(normType, sourceInstanceId, filingRef)
                if (existingByRef != null) {
                    ReportedIssueTrackerFilingsTable.update({
                        (ReportedIssueTrackerFilingsTable.sourceType eq normType) and
                            (ReportedIssueTrackerFilingsTable.sourceInstanceId eq sourceInstanceId) and
                            (ReportedIssueTrackerFilingsTable.filingRef eq filingRef)
                    }) {
                        it[ReportedIssueTrackerFilingsTable.issueId] = existingByRef.id
                        it[ReportedIssueTrackerFilingsTable.siloIssueId] = existingByRef.externalIssueId
                        it[ReportedIssueTrackerFilingsTable.state] = ReportedIssueTrackerFilingState.FILED.wireValue
                        it[ReportedIssueTrackerFilingsTable.settledAtMs] = null
                    }
                    TrackerFindAttemptResult.Found(
                        issue = existingByRef,
                        filing =
                            settledCandidate.copy(
                                issueId = existingByRef.id,
                                siloIssueId = existingByRef.externalIssueId,
                                state = ReportedIssueTrackerFilingState.FILED,
                                settledAtMs = null,
                            ),
                    )
                } else {
                    TrackerFindAttemptResult.NotFound(settledCandidate)
                }
            }
        }

    suspend fun touchIssueUpdatedAt(
        issueId: String,
        updatedAtMs: Long,
        syncedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("reported_issue_touch_updated_at") {
            val dialect = SqlDialectOps.forTransaction(this)
            val rows =
                buildSql(dialect) {
                    append(
                        "UPDATE reported_issues_cache SET updated_at_ms = " +
                            dialect.greatest("updated_at_ms", ":updatedAtMs") +
                            ", synced_at_ms = :syncedAtMs WHERE id = :issueId",
                    )
                    bind("updatedAtMs", updatedAtMs)
                    bind("syncedAtMs", syncedAtMs)
                    bind("issueId", issueId)
                }.executeUpdate(this, dialect)
            rows > 0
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
            val dialect = SqlDialectOps.forTransaction(this)
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            val existing =
                dialect
                    .applyForUpdate(
                        ReportedIssuesCacheTable
                            .selectAll()
                            .where {
                                (ReportedIssuesCacheTable.id eq issueId) and
                                    (ReportedIssuesCacheTable.sourceType eq normType) and
                                    (ReportedIssuesCacheTable.sourceInstanceId eq sourceInstanceId)
                            },
                    ).singleOrNull()
                    ?.toReportedIssueCacheRecord()
                    ?: return@exposedQuery null

            // Monotonic status_generation rule per silo-plugin-sdk:
            // Apply only when generation is strictly newer than the last accepted generation,
            // or when generation == 0, no generation was accepted yet, and no local admin status
            // mutation has already occurred on this issue.
            val hasLocalAdminStatusMutation =
                existing.detail.activity.any { it.kind == "status_change" && it.authorRole == "admin" }
            val shouldApply =
                when {
                    generation > existing.statusGeneration -> true
                    generation == 0L && existing.statusGeneration == 0L && !hasLocalAdminStatusMutation -> true
                    else -> false
                }
            if (!shouldApply) {
                return@exposedQuery existing
            }

            // Preserve Miru's DISMISSED status when Silo echoes "resolved" (issue_tracker.v1 only has open/resolved).
            val effectiveStatus =
                if (status == CanonicalIssueStatus.RESOLVED && existing.status == CanonicalIssueStatus.DISMISSED) {
                    CanonicalIssueStatus.DISMISSED
                } else {
                    status
                }
            val nextGeneration = maxOf(existing.statusGeneration, generation)
            val nextResolutionNote =
                if (effectiveStatus == CanonicalIssueStatus.OPEN) null else existing.resolutionNote
            val nextResolvedAtMs =
                if (effectiveStatus == CanonicalIssueStatus.OPEN) {
                    null
                } else {
                    resolvedAtMs ?: existing.resolvedAtMs ?: updatedAtMs
                }
            val nextDetail =
                if (effectiveStatus != existing.status) {
                    val activityEntry =
                        CanonicalIssueActivity(
                            id = "tracker-status-$nextGeneration-${effectiveStatus.wireValue}-$updatedAtMs",
                            kind = "status_change",
                            audience = "reporter",
                            authorRole = "system",
                            authorName = "Silo",
                            body = "",
                            statusFrom = existing.status.wireValue,
                            statusTo = effectiveStatus.wireValue,
                            createdAtMs = updatedAtMs,
                        )
                    existing.detail.copy(activity = existing.detail.activity + activityEntry)
                } else {
                    existing.detail
                }

            ReportedIssuesCacheTable.update({
                val base =
                    (ReportedIssuesCacheTable.id eq issueId) and
                        (ReportedIssuesCacheTable.sourceType eq normType) and
                        (ReportedIssuesCacheTable.sourceInstanceId eq sourceInstanceId)
                if (generation > 0L) {
                    base and (ReportedIssuesCacheTable.statusGeneration less generation)
                } else {
                    base and (ReportedIssuesCacheTable.statusGeneration eq 0L)
                }
            }) {
                it[ReportedIssuesCacheTable.status] = effectiveStatus.wireValue
                it[ReportedIssuesCacheTable.statusGeneration] = nextGeneration
                it[ReportedIssuesCacheTable.updatedAtMs] = maxOf(existing.updatedAtMs, updatedAtMs)
                it[ReportedIssuesCacheTable.resolvedAtMs] = nextResolvedAtMs
                it[ReportedIssuesCacheTable.resolutionNote] = nextResolutionNote
                it[ReportedIssuesCacheTable.detailJson] = ReportedIssueJsonCodec.encodeDetail(nextDetail)
                it[ReportedIssuesCacheTable.syncedAtMs] = updatedAtMs
                it[ReportedIssuesCacheTable.trackerManaged] = true
            }

            ReportedIssuesCacheTable
                .selectAll()
                .where { ReportedIssuesCacheTable.id eq issueId }
                .singleOrNull()
                ?.toReportedIssueCacheRecord()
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
                }.limit(1)
                .firstOrNull()
                ?.toTrackerMessageRecord()
        }

    suspend fun insertTrackerMessage(
        message: ReportedIssueTrackerMessageRecord,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerMessageRecord> =
        database.exposedQuery("reported_issue_tracker_message_insert") {
            insertMessageRow(message)
        }

    suspend fun insertOrGetTrackerMessage(
        message: ReportedIssueTrackerMessageRecord,
    ): Either<MiruError.PersistenceError, Pair<ReportedIssueTrackerMessageRecord, Boolean>> =
        database.exposedQuery("reported_issue_tracker_message_insert_or_get") {
            val siloMsgId = message.siloMessageId?.trim()?.takeIf(String::isNotEmpty)
            if (siloMsgId == null) {
                return@exposedQuery insertMessageRow(message) to true
            }
            val dialect = SqlDialectOps.forTransaction(this)
            val normType = message.sourceType.trim().lowercase(Locale.ROOT)
            val inserted =
                buildSql(dialect) {
                    val cols =
                        "external_message_id, issue_id, source_type, source_instance_id, direction, " +
                            "silo_message_id, silo_seq, author_role, author_label, body, reporter_visible, created_at_ms"
                    if (dialect.isPostgres) {
                        append("INSERT INTO reported_issue_tracker_messages ($cols) VALUES (")
                    } else {
                        append("INSERT OR IGNORE INTO reported_issue_tracker_messages ($cols) VALUES (")
                    }
                    param(message.externalMessageId)
                    append(", ")
                    param(message.issueId)
                    append(", ")
                    param(normType)
                    append(", ")
                    param(message.sourceInstanceId)
                    append(", ")
                    param(message.direction.wireValue)
                    append(", ")
                    param(siloMsgId)
                    append(", ")
                    nullableLongParam(message.siloSeq)
                    append(", ")
                    param(message.authorRole)
                    append(", ")
                    nullableStringParam(message.authorLabel)
                    append(", ")
                    param(message.body)
                    append(", ")
                    param(message.reporterVisible)
                    append(", ")
                    param(message.createdAtMs)
                    append(")")
                    if (dialect.isPostgres) {
                        append(" ON CONFLICT (issue_id, silo_message_id) WHERE silo_message_id IS NOT NULL DO NOTHING")
                    }
                }.executeUpdate(this, dialect)

            if (inserted > 0) {
                val created =
                    ReportedIssueTrackerMessagesTable
                        .selectAll()
                        .where { ReportedIssueTrackerMessagesTable.externalMessageId eq message.externalMessageId }
                        .single()
                        .toTrackerMessageRecord()
                created to true
            } else {
                val existing =
                    ReportedIssueTrackerMessagesTable
                        .selectAll()
                        .where {
                            (ReportedIssueTrackerMessagesTable.issueId eq message.issueId) and
                                (ReportedIssueTrackerMessagesTable.siloMessageId eq siloMsgId)
                        }.single()
                        .toTrackerMessageRecord()
                existing to false
            }
        }

    suspend fun getMaxTrackerMessageCursorId(): Either<MiruError.PersistenceError, Long?> =
        readDatabase.exposedReadQuery("reported_issue_tracker_message_max_cursor") {
            val dialect = SqlDialectOps.forDatabase(readDatabase)
            buildSql(dialect) {
                append("SELECT MAX(cursor_id) AS max_id FROM reported_issue_tracker_messages")
            }.query(this, dialect) { rs ->
                if (rs.next()) (rs.getObject("max_id") as? Number)?.toLong() else null
            }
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

    private fun JdbcTransaction.insertMessageRow(
        message: ReportedIssueTrackerMessageRecord,
    ): ReportedIssueTrackerMessageRecord {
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
        return message.copy(cursorId = generatedCursorId, sourceType = normType)
    }

    private fun JdbcTransaction.insertTrackerFilingIfAbsent(
        dialect: SqlDialectOps,
        filing: ReportedIssueTrackerFilingRecord,
    ): Int =
        buildSql(dialect) {
            val cols =
                "source_type, source_instance_id, server_id, filing_ref, " +
                    "issue_id, silo_issue_id, state, settled_at_ms, created_at_ms"
            if (dialect.isPostgres) {
                append("INSERT INTO reported_issue_tracker_filings ($cols) VALUES (")
            } else {
                append("INSERT OR IGNORE INTO reported_issue_tracker_filings ($cols) VALUES (")
            }
            param(filing.sourceType)
            append(", ")
            param(filing.sourceInstanceId)
            append(", ")
            nullableStringParam(filing.serverId)
            append(", ")
            param(filing.filingRef)
            append(", ")
            nullableStringParam(filing.issueId)
            append(", ")
            nullableStringParam(filing.siloIssueId)
            append(", ")
            param(filing.state.wireValue)
            append(", ")
            nullableLongParam(filing.settledAtMs)
            append(", ")
            param(filing.createdAtMs)
            append(")")
            if (dialect.isPostgres) {
                append(" ON CONFLICT (source_type, source_instance_id, filing_ref) DO NOTHING")
            }
        }.executeUpdate(this, dialect)

    private fun JdbcTransaction.lockTrackerFiling(
        dialect: SqlDialectOps,
        normType: String,
        sourceInstanceId: String,
        filingRef: String,
    ): ReportedIssueTrackerFilingRecord =
        dialect
            .applyForUpdate(
                ReportedIssueTrackerFilingsTable
                    .selectAll()
                    .where {
                        (ReportedIssueTrackerFilingsTable.sourceType eq normType) and
                            (ReportedIssueTrackerFilingsTable.sourceInstanceId eq sourceInstanceId) and
                            (ReportedIssueTrackerFilingsTable.filingRef eq filingRef)
                    },
            ).single()
            .toTrackerFilingRecord()

    private fun JdbcTransaction.resolveExistingFilingForCreate(
        dialect: SqlDialectOps,
        normType: String,
        filing: ReportedIssueTrackerFilingRecord,
        candidateIssue: ReportedIssueCacheRecord,
    ): TrackerFilingAttemptResult {
        val existingFiling = lockTrackerFiling(dialect, normType, filing.sourceInstanceId, filing.filingRef)
        if (existingFiling.state == ReportedIssueTrackerFilingState.SETTLED) {
            return TrackerFilingAttemptResult.Settled(existingFiling)
        }
        val existingIssue =
            resolveFiledIssueInTx(
                normType = normType,
                sourceInstanceId = filing.sourceInstanceId,
                filingRef = filing.filingRef,
                issueId = existingFiling.issueId,
                siloIssueId = candidateIssue.externalIssueId,
            )
        if (existingIssue != null) {
            if (existingFiling.issueId != existingIssue.id) {
                updateFilingIssueLink(normType, filing.sourceInstanceId, filing.filingRef, existingIssue.id, existingIssue.externalIssueId)
            }
            return TrackerFilingAttemptResult.Existing(existingIssue, existingFiling.copy(issueId = existingIssue.id))
        }
        val created = insertIssueInTx(candidateIssue)
        updateFilingIssueLink(normType, filing.sourceInstanceId, filing.filingRef, created.id, created.externalIssueId)
        return TrackerFilingAttemptResult.Created(created, existingFiling.copy(issueId = created.id))
    }

    private fun JdbcTransaction.completeWonFilingClaim(
        dialect: SqlDialectOps,
        normType: String,
        filing: ReportedIssueTrackerFilingRecord,
        candidateIssue: ReportedIssueCacheRecord,
    ): TrackerFilingAttemptResult {
        val existingByExternal =
            dialect
                .applyForUpdate(
                    ReportedIssuesCacheTable
                        .selectAll()
                        .where {
                            (ReportedIssuesCacheTable.sourceType eq normType) and
                                (ReportedIssuesCacheTable.sourceInstanceId eq filing.sourceInstanceId) and
                                (ReportedIssuesCacheTable.externalIssueId eq candidateIssue.externalIssueId)
                        },
                ).singleOrNull()
                ?.toReportedIssueCacheRecord()

        if (existingByExternal != null) {
            val effectiveFilingRef = existingByExternal.filingRef ?: filing.filingRef
            ReportedIssuesCacheTable.update({ ReportedIssuesCacheTable.id eq existingByExternal.id }) {
                it[ReportedIssuesCacheTable.filingRef] = effectiveFilingRef
                it[ReportedIssuesCacheTable.trackerManaged] = true
                it[ReportedIssuesCacheTable.syncedAtMs] = candidateIssue.syncedAtMs
            }
            val refreshed =
                ReportedIssuesCacheTable
                    .selectAll()
                    .where { ReportedIssuesCacheTable.id eq existingByExternal.id }
                    .single()
                    .toReportedIssueCacheRecord()
            updateFilingIssueLink(normType, filing.sourceInstanceId, filing.filingRef, refreshed.id, refreshed.externalIssueId)
            return TrackerFilingAttemptResult.Existing(
                issue = refreshed,
                filing = filing.copy(sourceType = normType, issueId = refreshed.id, state = ReportedIssueTrackerFilingState.FILED),
            )
        }

        val created = insertIssueInTx(candidateIssue)
        updateFilingIssueLink(normType, filing.sourceInstanceId, filing.filingRef, created.id, created.externalIssueId)
        return TrackerFilingAttemptResult.Created(
            issue = created,
            filing = filing.copy(sourceType = normType, issueId = created.id, state = ReportedIssueTrackerFilingState.FILED),
        )
    }

    private fun JdbcTransaction.updateFilingIssueLink(
        normType: String,
        sourceInstanceId: String,
        filingRef: String,
        issueId: String,
        siloIssueId: String,
    ) {
        ReportedIssueTrackerFilingsTable.update({
            (ReportedIssueTrackerFilingsTable.sourceType eq normType) and
                (ReportedIssueTrackerFilingsTable.sourceInstanceId eq sourceInstanceId) and
                (ReportedIssueTrackerFilingsTable.filingRef eq filingRef)
        }) {
            it[ReportedIssueTrackerFilingsTable.issueId] = issueId
            it[ReportedIssueTrackerFilingsTable.siloIssueId] = siloIssueId
        }
    }

    private fun JdbcTransaction.resolveFiledIssueInTx(
        normType: String,
        sourceInstanceId: String,
        filingRef: String,
        issueId: String?,
        siloIssueId: String?,
    ): ReportedIssueCacheRecord? {
        if (!issueId.isNullOrBlank()) {
            val byId =
                ReportedIssuesCacheTable
                    .selectAll()
                    .where {
                        (ReportedIssuesCacheTable.id eq issueId) and
                            (ReportedIssuesCacheTable.sourceType eq normType) and
                            (ReportedIssuesCacheTable.sourceInstanceId eq sourceInstanceId)
                    }.singleOrNull()
                    ?.toReportedIssueCacheRecord()
            if (byId != null) return byId
        }
        val byRef = findIssueByFilingRefInTx(normType, sourceInstanceId, filingRef)
        if (byRef != null) return byRef
        val cleanSiloId = siloIssueId?.trim()?.takeIf(String::isNotEmpty) ?: return null
        return ReportedIssuesCacheTable
            .selectAll()
            .where {
                (ReportedIssuesCacheTable.sourceType eq normType) and
                    (ReportedIssuesCacheTable.sourceInstanceId eq sourceInstanceId) and
                    (ReportedIssuesCacheTable.externalIssueId eq cleanSiloId)
            }.singleOrNull()
            ?.toReportedIssueCacheRecord()
    }

    private fun JdbcTransaction.findIssueByFilingRefInTx(
        normType: String,
        sourceInstanceId: String,
        filingRef: String,
    ): ReportedIssueCacheRecord? =
        ReportedIssuesCacheTable
            .selectAll()
            .where {
                (ReportedIssuesCacheTable.sourceType eq normType) and
                    (ReportedIssuesCacheTable.sourceInstanceId eq sourceInstanceId) and
                    (ReportedIssuesCacheTable.filingRef eq filingRef)
            }.limit(1)
            .firstOrNull()
            ?.toReportedIssueCacheRecord()
}

private fun ResultRow.toTrackerFilingRecord(): ReportedIssueTrackerFilingRecord =
    ReportedIssueTrackerFilingRecord(
        sourceType = this[ReportedIssueTrackerFilingsTable.sourceType],
        sourceInstanceId = this[ReportedIssueTrackerFilingsTable.sourceInstanceId],
        serverId = this[ReportedIssueTrackerFilingsTable.serverId],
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
