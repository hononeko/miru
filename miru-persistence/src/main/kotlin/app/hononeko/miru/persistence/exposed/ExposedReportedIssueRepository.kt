package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalExternalUrl
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.AdminTrackerStatusDecisionOutcome
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueCorrelatedPlayRecord
import app.hononeko.miru.persistence.model.ReportedIssueEntityMetadata
import app.hononeko.miru.persistence.model.ReportedIssueJsonCodec
import app.hononeko.miru.persistence.model.ReportedIssueMediaLookupInput
import app.hononeko.miru.persistence.model.ReportedIssueSourceSettingsRecord
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerFilingRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageDirection
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageRecord
import app.hononeko.miru.persistence.model.TrackerFilingAttemptResult
import app.hononeko.miru.persistence.model.TrackerFindAttemptResult
import app.hononeko.miru.persistence.model.TrackerStatusMutationResult
import app.hononeko.miru.persistence.repository.ReportedIssueRepository
import app.hononeko.miru.persistence.table.ReportedIssueSourceSettingsTable
import app.hononeko.miru.persistence.table.ReportedIssueSourceStatusTable
import app.hononeko.miru.persistence.table.ReportedIssueTrackerFilingsTable
import app.hononeko.miru.persistence.table.ReportedIssuesCacheTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.util.Locale

private const val REPORTED_ISSUE_DELETE_CHUNK_SIZE = 500
private const val REPORTED_ISSUE_UPSERT_CHUNK_SIZE = 200
private val TV_FAMILY_ISSUE_MEDIA_TYPES =
    setOf(
        CanonicalMediaType.SHOW,
        CanonicalMediaType.SEASON,
        CanonicalMediaType.EPISODE,
    )
private val TV_FAMILY_ISSUE_MEDIA_TYPE_WIRES = TV_FAMILY_ISSUE_MEDIA_TYPES.map { it.wireValue }

@Suppress("TooManyFunctions")
class ExposedReportedIssueRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : ReportedIssueRepository {
    private val contextQueries = ExposedReportedIssueContextQueries(readDatabase)
    private val trackerStore =
        ExposedReportedIssueTrackerStore(
            database = database,
            readDatabase = readDatabase,
        )

    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<ReportedIssueCacheRecord>> =
        readDatabase.exposedReadQuery("reported_issues_find_all") {
            ReportedIssuesCacheTable
                .selectAll()
                .orderBy(ReportedIssuesCacheTable.reportedAtMs to SortOrder.DESC, ReportedIssuesCacheTable.id to SortOrder.DESC)
                .map { it.toReportedIssueCacheRecord() }
        }

    override suspend fun findMirrorCandidates(
        record: ReportedIssueCacheRecord,
    ): Either<MiruError.PersistenceError, List<ReportedIssueCacheRecord>> =
        readDatabase.exposedReadQuery("reported_issues_find_mirror_candidates") {
            val compatibleTypes =
                if (record.mediaType in TV_FAMILY_ISSUE_MEDIA_TYPES) {
                    TV_FAMILY_ISSUE_MEDIA_TYPE_WIRES
                } else {
                    listOf(record.mediaType.wireValue)
                }
            val entityIds = linkedSetOf<Long>()
            val tmdbIds = linkedSetOf<Long>()
            val tvdbIds = linkedSetOf<Long>()
            val imdbIds = linkedSetOf<String>()
            val targetExternalIds = linkedSetOf<String>()
            val refExternalIds = linkedSetOf<String>()

            fun absorbKeys(item: ReportedIssueCacheRecord): Boolean {
                var added = false
                item.mediaEntityId?.let { if (entityIds.add(it)) added = true }
                item.tmdbId?.let { if (tmdbIds.add(it)) added = true }
                item.tvdbId?.let { if (tvdbIds.add(it)) added = true }
                item.imdbId?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)?.let {
                    if (imdbIds.add(it)) added = true
                }
                item.externalIssueId.trim().takeIf(String::isNotEmpty)?.let {
                    if (targetExternalIds.add(it)) added = true
                }
                for (ref in item.allMirrorRefs()) {
                    ref.externalId.trim().takeIf(String::isNotEmpty)?.let {
                        if (refExternalIds.add(it)) added = true
                    }
                }
                return added
            }

            absorbKeys(record)
            val firstPass =
                queryIssueMirrorCandidatesInTx(
                    recordId = record.id,
                    compatibleTypes = compatibleTypes,
                    entityIds = entityIds,
                    tmdbIds = tmdbIds,
                    tvdbIds = tvdbIds,
                    imdbIds = imdbIds,
                    targetExternalIds = targetExternalIds,
                    refExternalIds = refExternalIds,
                )
            var expanded = false
            for (candidate in firstPass) {
                if (absorbKeys(candidate)) expanded = true
            }
            if (!expanded) {
                firstPass
            } else {
                queryIssueMirrorCandidatesInTx(
                    recordId = record.id,
                    compatibleTypes = compatibleTypes,
                    entityIds = entityIds,
                    tmdbIds = tmdbIds,
                    tvdbIds = tvdbIds,
                    imdbIds = imdbIds,
                    targetExternalIds = targetExternalIds,
                    refExternalIds = refExternalIds,
                )
            }
        }

    @Suppress("LongParameterList")
    private fun queryIssueMirrorCandidatesInTx(
        recordId: String,
        compatibleTypes: List<String>,
        entityIds: Set<Long>,
        tmdbIds: Set<Long>,
        tvdbIds: Set<Long>,
        imdbIds: Set<String>,
        targetExternalIds: Set<String>,
        refExternalIds: Set<String>,
    ): List<ReportedIssueCacheRecord> {
        val matchClauses =
            buildList<Op<Boolean>> {
                if (entityIds.isNotEmpty()) add(ReportedIssuesCacheTable.mediaEntityId inList entityIds)
                if (tmdbIds.isNotEmpty()) add(ReportedIssuesCacheTable.tmdbId inList tmdbIds)
                if (tvdbIds.isNotEmpty()) add(ReportedIssuesCacheTable.tvdbId inList tvdbIds)
                if (imdbIds.isNotEmpty()) add(ReportedIssuesCacheTable.imdbId.lowerCase() inList imdbIds)
                if (targetExternalIds.isNotEmpty()) add(ReportedIssuesCacheTable.mirroredExternalId inList targetExternalIds)
                if (refExternalIds.isNotEmpty()) add(ReportedIssuesCacheTable.externalIssueId inList refExternalIds)
            }
        return if (matchClauses.isEmpty()) {
            ReportedIssuesCacheTable
                .selectAll()
                .where { ReportedIssuesCacheTable.id eq recordId }
                .map { it.toReportedIssueCacheRecord() }
        } else {
            val candidateMatch = matchClauses.reduce { acc, op -> acc or op }
            ReportedIssuesCacheTable
                .selectAll()
                .where {
                    (ReportedIssuesCacheTable.id eq recordId) or
                        ((ReportedIssuesCacheTable.mediaType inList compatibleTypes) and candidateMatch)
                }.orderBy(ReportedIssuesCacheTable.reportedAtMs to SortOrder.DESC, ReportedIssuesCacheTable.id to SortOrder.DESC)
                .map { it.toReportedIssueCacheRecord() }
        }
    }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, ReportedIssueCacheRecord?> =
        readDatabase.exposedReadQuery("reported_issues_find_by_id") {
            ReportedIssuesCacheTable
                .selectAll()
                .where { ReportedIssuesCacheTable.id eq id }
                .singleOrNull()
                ?.toReportedIssueCacheRecord()
        }

    override suspend fun findByExternalKey(
        sourceType: String,
        sourceInstanceId: String,
        externalIssueId: String,
    ): Either<MiruError.PersistenceError, ReportedIssueCacheRecord?> =
        readDatabase.exposedReadQuery("reported_issues_find_by_external_key") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            ReportedIssuesCacheTable
                .selectAll()
                .where {
                    (ReportedIssuesCacheTable.sourceType eq normType) and
                        (ReportedIssuesCacheTable.sourceInstanceId eq sourceInstanceId) and
                        (ReportedIssuesCacheTable.externalIssueId eq externalIssueId)
                }.singleOrNull()
                ?.toReportedIssueCacheRecord()
        }

    override suspend fun upsertBatch(records: Collection<ReportedIssueCacheRecord>): Either<MiruError.PersistenceError, Int> {
        if (records.isEmpty()) return Either.Right(0)
        return database.exposedQuery("reported_issues_upsert_batch") {
            upsertBatchInTx(records)
        }
    }

    override suspend fun upsertOne(record: ReportedIssueCacheRecord): Either<MiruError.PersistenceError, ReportedIssueCacheRecord> =
        database.exposedQuery("reported_issues_upsert_one") {
            val normType = record.sourceType.trim().lowercase(Locale.ROOT)
            upsertBatchInTx(listOf(record.copy(sourceType = normType)))
            ReportedIssuesCacheTable
                .selectAll()
                .where {
                    (ReportedIssuesCacheTable.sourceType eq normType) and
                        (ReportedIssuesCacheTable.sourceInstanceId eq record.sourceInstanceId) and
                        (ReportedIssuesCacheTable.externalIssueId eq record.externalIssueId)
                }.single()
                .toReportedIssueCacheRecord()
        }

    override suspend fun deleteById(id: String): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("reported_issues_delete_by_id") {
            // Unlink tracker filings before deleting the issue row so lock acquisition matches
            // fileTrackerIssue/settleOrFindTrackerFiling's (filings -> issues) order on PostgreSQL.
            ReportedIssueTrackerFilingsTable.update({ ReportedIssueTrackerFilingsTable.issueId eq id }) {
                it[ReportedIssueTrackerFilingsTable.issueId] = null
            }
            ReportedIssuesCacheTable.deleteWhere { ReportedIssuesCacheTable.id eq id } > 0
        }

    override suspend fun pruneNotInForSource(
        sourceType: String,
        sourceInstanceId: String,
        activeExternalIds: Set<String>,
    ): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("reported_issues_prune_source") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            // Never prune tracker_managed rows during REST sync; they are owned by native issue_tracker.v1
            // and carry cascaded reported_issue_tracker_messages / filing_ref linkage.
            if (activeExternalIds.isEmpty()) {
                ReportedIssuesCacheTable.deleteWhere {
                    (ReportedIssuesCacheTable.sourceType eq normType) and
                        (ReportedIssuesCacheTable.sourceInstanceId eq sourceInstanceId) and
                        (ReportedIssuesCacheTable.trackerManaged eq false)
                }
            } else {
                val staleIds =
                    ReportedIssuesCacheTable
                        .select(ReportedIssuesCacheTable.id, ReportedIssuesCacheTable.externalIssueId)
                        .where {
                            (ReportedIssuesCacheTable.sourceType eq normType) and
                                (ReportedIssuesCacheTable.sourceInstanceId eq sourceInstanceId) and
                                (ReportedIssuesCacheTable.trackerManaged eq false)
                        }.mapNotNull { row ->
                            val extId = row[ReportedIssuesCacheTable.externalIssueId]
                            if (extId !in activeExternalIds) row[ReportedIssuesCacheTable.id] else null
                        }
                var deleted = 0
                for (chunk in staleIds.chunked(REPORTED_ISSUE_DELETE_CHUNK_SIZE)) {
                    deleted += ReportedIssuesCacheTable.deleteWhere { ReportedIssuesCacheTable.id inList chunk }
                }
                deleted
            }
        }

    override suspend fun deleteBySourceType(sourceType: String): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("reported_issues_delete_source_type") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            ReportedIssueTrackerFilingsTable.deleteWhere { ReportedIssueTrackerFilingsTable.sourceType eq normType }
            ReportedIssuesCacheTable.deleteWhere { ReportedIssuesCacheTable.sourceType eq normType }
        }

    override suspend fun count(): Either<MiruError.PersistenceError, Long> =
        readDatabase.exposedReadQuery("reported_issues_count") {
            ReportedIssuesCacheTable.selectAll().count()
        }

    override suspend fun countBySourceType(sourceType: String): Either<MiruError.PersistenceError, Long> =
        readDatabase.exposedReadQuery("reported_issues_count_source_type") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            ReportedIssuesCacheTable
                .selectAll()
                .where { ReportedIssuesCacheTable.sourceType eq normType }
                .count()
        }

    override suspend fun countBySource(): Either<MiruError.PersistenceError, Map<Pair<String, String>, Long>> =
        readDatabase.exposedReadQuery("reported_issues_count_by_source") {
            val countExpr = ReportedIssuesCacheTable.id.count()
            val out = LinkedHashMap<Pair<String, String>, Long>()
            ReportedIssuesCacheTable
                .select(
                    ReportedIssuesCacheTable.sourceType,
                    ReportedIssuesCacheTable.sourceInstanceId,
                    countExpr,
                ).groupBy(
                    ReportedIssuesCacheTable.sourceType,
                    ReportedIssuesCacheTable.sourceInstanceId,
                ).forEach { row ->
                    val key =
                        row[ReportedIssuesCacheTable.sourceType].lowercase(Locale.ROOT) to
                            row[ReportedIssuesCacheTable.sourceInstanceId]
                    out[key] = row[countExpr]
                }
            out
        }

    override suspend fun findAllSourceStatuses(): Either<MiruError.PersistenceError, List<ReportedIssueSourceStatusRecord>> =
        readDatabase.exposedReadQuery("reported_issue_source_status_find_all") {
            ReportedIssueSourceStatusTable
                .selectAll()
                .orderBy(
                    ReportedIssueSourceStatusTable.sourceType to SortOrder.ASC,
                    ReportedIssueSourceStatusTable.sourceInstanceId to SortOrder.ASC,
                ).map { it.toReportedIssueSourceStatusRecord() }
        }

    override suspend fun findSourceStatus(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, ReportedIssueSourceStatusRecord?> =
        readDatabase.exposedReadQuery("reported_issue_source_status_find_one") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            ReportedIssueSourceStatusTable
                .selectAll()
                .where {
                    (ReportedIssueSourceStatusTable.sourceType eq normType) and
                        (ReportedIssueSourceStatusTable.sourceInstanceId eq sourceInstanceId)
                }.singleOrNull()
                ?.toReportedIssueSourceStatusRecord()
        }

    override suspend fun upsertSourceStatus(
        status: ReportedIssueSourceStatusRecord,
    ): Either<MiruError.PersistenceError, ReportedIssueSourceStatusRecord> =
        database.exposedQuery("reported_issue_source_status_upsert") {
            val normType = status.sourceType.trim().lowercase(Locale.ROOT)
            ReportedIssueSourceStatusTable.upsert(
                ReportedIssueSourceStatusTable.sourceType,
                ReportedIssueSourceStatusTable.sourceInstanceId,
            ) {
                it[sourceType] = normType
                it[sourceInstanceId] = status.sourceInstanceId
                it[serverId] = status.serverId
                it[reportingEnabled] = status.reportingEnabled
                it[accessMode] = status.accessMode.name
                it[effectiveDecisionsJson] = ReportedIssueJsonCodec.encodeDecisions(status.effectiveDecisions)
                it[openCount] = status.openCount
                it[resolvedCount] = status.resolvedCount
                it[dismissedCount] = status.dismissedCount
                it[lastSyncedAtMs] = status.lastSyncedAtMs
                it[lastError] = status.lastError
            }
            status.copy(sourceType = normType)
        }

    override suspend fun deleteSourceStatus(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("reported_issue_source_status_delete") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            ReportedIssueSourceStatusTable.deleteWhere {
                (ReportedIssueSourceStatusTable.sourceType eq normType) and
                    (ReportedIssueSourceStatusTable.sourceInstanceId eq sourceInstanceId)
            } > 0
        }

    override suspend fun deleteSourceStatusesByType(sourceType: String): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("reported_issue_source_status_delete_type") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            ReportedIssueSourceStatusTable.deleteWhere { ReportedIssueSourceStatusTable.sourceType eq normType }
        }

    override suspend fun findAllSourceSettings(): Either<MiruError.PersistenceError, List<ReportedIssueSourceSettingsRecord>> =
        readDatabase.exposedReadQuery("reported_issue_source_settings_find_all") {
            ReportedIssueSourceSettingsTable
                .selectAll()
                .orderBy(
                    ReportedIssueSourceSettingsTable.sourceType to SortOrder.ASC,
                    ReportedIssueSourceSettingsTable.sourceInstanceId to SortOrder.ASC,
                ).map { it.toReportedIssueSourceSettingsRecord() }
        }

    override suspend fun findSourceSettings(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, ReportedIssueSourceSettingsRecord?> =
        readDatabase.exposedReadQuery("reported_issue_source_settings_find_one") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            ReportedIssueSourceSettingsTable
                .selectAll()
                .where {
                    (ReportedIssueSourceSettingsTable.sourceType eq normType) and
                        (ReportedIssueSourceSettingsTable.sourceInstanceId eq sourceInstanceId)
                }.singleOrNull()
                ?.toReportedIssueSourceSettingsRecord()
        }

    override suspend fun upsertSourceSettings(
        settings: ReportedIssueSourceSettingsRecord,
    ): Either<MiruError.PersistenceError, ReportedIssueSourceSettingsRecord> =
        database.exposedQuery("reported_issue_source_settings_upsert") {
            val normType = settings.sourceType.trim().lowercase(Locale.ROOT)
            ReportedIssueSourceSettingsTable.upsert(
                ReportedIssueSourceSettingsTable.sourceType,
                ReportedIssueSourceSettingsTable.sourceInstanceId,
            ) {
                it[sourceType] = normType
                it[sourceInstanceId] = settings.sourceInstanceId
                it[serverId] = settings.serverId
                it[enabled] = settings.enabled
                it[baselineRequired] = settings.baselineRequired
                it[updatedAtMs] = settings.updatedAtMs
            }
            settings.copy(sourceType = normType)
        }

    override suspend fun deleteSourceSettings(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("reported_issue_source_settings_delete") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            ReportedIssueSourceSettingsTable.deleteWhere {
                (ReportedIssueSourceSettingsTable.sourceType eq normType) and
                    (ReportedIssueSourceSettingsTable.sourceInstanceId eq sourceInstanceId)
            } > 0
        }

    override suspend fun clearBaselineRequired(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("reported_issue_source_settings_clear_baseline") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            ReportedIssueSourceSettingsTable.update({
                (ReportedIssueSourceSettingsTable.sourceType eq normType) and
                    (ReportedIssueSourceSettingsTable.sourceInstanceId eq sourceInstanceId) and
                    (ReportedIssueSourceSettingsTable.baselineRequired eq true)
            }) {
                it[baselineRequired] = false
            } > 0
        }

    override suspend fun resolveMediaMetadataForEntities(
        entityIds: Collection<Long>,
    ): Either<MiruError.PersistenceError, Map<Long, ReportedIssueEntityMetadata>> =
        contextQueries.resolveMediaMetadataForEntities(entityIds)

    override suspend fun findCorrelatedPlays(
        issue: ReportedIssueCacheRecord,
        linkedMediaUserIds: Set<String>,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<ReportedIssueCorrelatedPlayRecord>> =
        contextQueries.findCorrelatedPlays(issue, linkedMediaUserIds, limit)

    override suspend fun findOpenIssuesForMedia(
        input: ReportedIssueMediaLookupInput,
    ): Either<MiruError.PersistenceError, List<ReportedIssueCacheRecord>> =
        contextQueries.findOpenIssuesForMedia(input)

    override suspend fun findByIdsForSource(
        sourceType: String,
        sourceInstanceId: String,
        ids: Collection<String>,
    ): Either<MiruError.PersistenceError, List<ReportedIssueCacheRecord>> =
        trackerStore.findByIdsForSource(sourceType, sourceInstanceId, ids)

    override suspend fun findByFilingRef(
        sourceType: String,
        sourceInstanceId: String,
        filingRef: String,
    ): Either<MiruError.PersistenceError, ReportedIssueCacheRecord?> =
        trackerStore.findByFilingRef(sourceType, sourceInstanceId, filingRef)

    override suspend fun findTrackerFiling(
        sourceType: String,
        sourceInstanceId: String,
        filingRef: String,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerFilingRecord?> =
        trackerStore.findTrackerFiling(sourceType, sourceInstanceId, filingRef)

    override suspend fun upsertTrackerFiling(
        filing: ReportedIssueTrackerFilingRecord,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerFilingRecord> =
        trackerStore.upsertTrackerFiling(filing)

    override suspend fun fileTrackerIssue(
        filing: ReportedIssueTrackerFilingRecord,
        candidateIssue: ReportedIssueCacheRecord,
    ): Either<MiruError.PersistenceError, TrackerFilingAttemptResult> =
        trackerStore.fileTrackerIssue(filing, candidateIssue)

    override suspend fun settleOrFindTrackerFiling(
        sourceType: String,
        sourceInstanceId: String,
        serverId: String?,
        filingRef: String,
        siloIssueId: String?,
        nowMs: Long,
    ): Either<MiruError.PersistenceError, TrackerFindAttemptResult> =
        trackerStore.settleOrFindTrackerFiling(
            sourceType = sourceType,
            sourceInstanceId = sourceInstanceId,
            serverId = serverId,
            filingRef = filingRef,
            siloIssueId = siloIssueId,
            nowMs = nowMs,
        )

    override suspend fun touchIssueUpdatedAt(
        issueId: String,
        updatedAtMs: Long,
        syncedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        trackerStore.touchIssueUpdatedAt(issueId, updatedAtMs, syncedAtMs)

    override suspend fun applyAdminTrackerStatusDecision(
        issueId: String,
        nextStatus: CanonicalIssueStatus,
        resolutionNote: String?,
        authorLabel: String,
        activityId: String,
        nowMs: Long,
    ): Either<MiruError.PersistenceError, AdminTrackerStatusDecisionOutcome> =
        trackerStore.applyAdminTrackerStatusDecision(
            issueId = issueId,
            nextStatus = nextStatus,
            resolutionNote = resolutionNote,
            authorLabel = authorLabel,
            activityId = activityId,
            nowMs = nowMs,
        )

    override suspend fun applyTrackerStatusGeneration(
        sourceType: String,
        sourceInstanceId: String,
        issueId: String,
        status: CanonicalIssueStatus,
        generation: Long,
        updatedAtMs: Long,
        resolvedAtMs: Long?,
    ): Either<MiruError.PersistenceError, TrackerStatusMutationResult?> =
        trackerStore.applyTrackerStatusGeneration(
            sourceType = sourceType,
            sourceInstanceId = sourceInstanceId,
            issueId = issueId,
            status = status,
            generation = generation,
            updatedAtMs = updatedAtMs,
            resolvedAtMs = resolvedAtMs,
        )

    override suspend fun findTrackerMessageBySiloId(
        issueId: String,
        siloMessageId: String,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerMessageRecord?> =
        trackerStore.findTrackerMessageBySiloId(issueId, siloMessageId)

    override suspend fun insertTrackerMessage(
        message: ReportedIssueTrackerMessageRecord,
    ): Either<MiruError.PersistenceError, ReportedIssueTrackerMessageRecord> =
        trackerStore.insertTrackerMessage(message)

    override suspend fun insertOrGetTrackerMessage(
        message: ReportedIssueTrackerMessageRecord,
    ): Either<MiruError.PersistenceError, Pair<ReportedIssueTrackerMessageRecord, Boolean>> =
        trackerStore.insertOrGetTrackerMessage(message)

    override suspend fun getMaxTrackerMessageCursorId(issueId: String): Either<MiruError.PersistenceError, Long?> =
        trackerStore.getMaxTrackerMessageCursorId(issueId)

    override suspend fun findTrackerMessagesAfterCursor(
        issueId: String,
        afterCursorId: Long,
        limit: Int,
        direction: ReportedIssueTrackerMessageDirection?,
    ): Either<MiruError.PersistenceError, List<ReportedIssueTrackerMessageRecord>> =
        trackerStore.findTrackerMessagesAfterCursor(issueId, afterCursorId, limit, direction)

    override suspend fun findTrackerMessagesForIssue(
        issueId: String,
    ): Either<MiruError.PersistenceError, List<ReportedIssueTrackerMessageRecord>> =
        trackerStore.findTrackerMessagesForIssue(issueId)

    private fun JdbcTransaction.upsertBatchInTx(records: Collection<ReportedIssueCacheRecord>): Int {
        // Manual last-write-wins dedup by natural key, primary key, and non-null filingRef (V93
        // partial unique index), then deterministic sort so PostgreSQL row locks never deadlock.
        val byExternalKey = LinkedHashMap<Triple<String, String, String>, ReportedIssueCacheRecord>(records.size)
        for (record in records) {
            val normType = record.sourceType.trim().lowercase(Locale.ROOT)
            val normFilingRef = record.filingRef?.trim()?.takeIf(String::isNotEmpty)
            val normalized = record.copy(sourceType = normType, filingRef = normFilingRef)
            byExternalKey[Triple(normType, normalized.sourceInstanceId, normalized.externalIssueId)] = normalized
        }
        val byFilingRef = LinkedHashMap<Triple<String, String, String>, ReportedIssueCacheRecord>(byExternalKey.size)
        val withoutFilingRef = ArrayList<ReportedIssueCacheRecord>(byExternalKey.size)
        for (record in byExternalKey.values) {
            val ref = record.filingRef
            if (ref != null) {
                byFilingRef[Triple(record.sourceType, record.sourceInstanceId, ref)] = record
            } else {
                withoutFilingRef += record
            }
        }
        val byPrimaryKey = LinkedHashMap<String, ReportedIssueCacheRecord>(byFilingRef.size + withoutFilingRef.size)
        for (record in withoutFilingRef) {
            byPrimaryKey[record.id] = record
        }
        for (record in byFilingRef.values) {
            byPrimaryKey[record.id] = record
        }
        val deduped =
            byPrimaryKey.values.sortedWith(
                compareBy<ReportedIssueCacheRecord>({ it.sourceType }, { it.sourceInstanceId }, { it.externalIssueId }),
            )
        if (deduped.isEmpty()) return 0

        // Lock and merge existing rows monotonically inside the write transaction so REST sync
        // snapshots never clobber tracker_managed status/resolutionNote/statusGeneration/filingRef.
        val existingByKey = loadAndLockExistingByKeyInTx(deduped)
        val mergedRecords =
            deduped.map { incoming ->
                val key = Triple(incoming.sourceType, incoming.sourceInstanceId, incoming.externalIssueId)
                val existing = existingByKey[key] ?: return@map incoming
                mergePreservingTrackerState(existing = existing, incoming = incoming)
            }

        val excludedOnUpdate =
            listOf(
                ReportedIssuesCacheTable.id,
                ReportedIssuesCacheTable.firstSeenAtMs,
            )

        for (chunk in mergedRecords.chunked(REPORTED_ISSUE_UPSERT_CHUNK_SIZE)) {
            ReportedIssuesCacheTable.batchUpsert(
                data = chunk,
                ReportedIssuesCacheTable.sourceType,
                ReportedIssuesCacheTable.sourceInstanceId,
                ReportedIssuesCacheTable.externalIssueId,
                onUpdateExclude = excludedOnUpdate,
                shouldReturnGeneratedValues = false,
            ) { record ->
                this[ReportedIssuesCacheTable.id] = record.id
                this[ReportedIssuesCacheTable.sourceType] = record.sourceType
                this[ReportedIssuesCacheTable.sourceInstanceId] = record.sourceInstanceId
                this[ReportedIssuesCacheTable.serverId] = record.serverId
                this[ReportedIssuesCacheTable.externalIssueId] = record.externalIssueId
                this[ReportedIssuesCacheTable.revision] = record.revision?.trim()?.takeIf(String::isNotEmpty)
                this[ReportedIssuesCacheTable.status] = record.status.wireValue
                this[ReportedIssuesCacheTable.category] = record.category.wireValue
                this[ReportedIssuesCacheTable.mediaType] = record.mediaType.wireValue
                this[ReportedIssuesCacheTable.title] = record.title
                this[ReportedIssuesCacheTable.episodeTitle] = record.episodeTitle
                this[ReportedIssuesCacheTable.year] = record.year
                this[ReportedIssuesCacheTable.seasonNumber] = record.seasonNumber
                this[ReportedIssuesCacheTable.episodeNumber] = record.episodeNumber
                this[ReportedIssuesCacheTable.tmdbId] = record.tmdbId
                this[ReportedIssuesCacheTable.tvdbId] = record.tvdbId
                this[ReportedIssuesCacheTable.imdbId] = record.imdbId?.trim()?.takeIf(String::isNotEmpty)
                this[ReportedIssuesCacheTable.sourceContentId] = record.sourceContentId?.trim()?.takeIf(String::isNotEmpty)
                this[ReportedIssuesCacheTable.sourceSeriesId] = record.sourceSeriesId?.trim()?.takeIf(String::isNotEmpty)
                this[ReportedIssuesCacheTable.mediaEntityId] = record.mediaEntityId
                this[ReportedIssuesCacheTable.miruUserId] = record.miruUserId
                this[ReportedIssuesCacheTable.miruAccountId] = record.miruAccountId
                this[ReportedIssuesCacheTable.reporterDisplayName] = record.reporterDisplayName
                this[ReportedIssuesCacheTable.reportCount] = record.reportCount.coerceAtLeast(0)
                this[ReportedIssuesCacheTable.summaryText] = record.summaryText
                this[ReportedIssuesCacheTable.resolutionNote] = record.resolutionNote
                this[ReportedIssuesCacheTable.mirroredProviderHint] =
                    record.mirroredProviderHint?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
                this[ReportedIssuesCacheTable.mirroredExternalId] =
                    record.mirroredExternalId?.trim()?.takeIf(String::isNotEmpty)
                this[ReportedIssuesCacheTable.mirroredExternalUrl] =
                    CanonicalExternalUrl.normalizeDeepLinkUrl(record.mirroredExternalUrl)
                this[ReportedIssuesCacheTable.playbackSessionId] =
                    record.playbackSessionId?.trim()?.takeIf(String::isNotEmpty)
                this[ReportedIssuesCacheTable.detailJson] = ReportedIssueJsonCodec.encodeDetail(record.detail)
                this[ReportedIssuesCacheTable.reportedAtMs] = record.reportedAtMs
                this[ReportedIssuesCacheTable.updatedAtMs] = record.updatedAtMs
                this[ReportedIssuesCacheTable.resolvedAtMs] = record.resolvedAtMs
                this[ReportedIssuesCacheTable.firstSeenAtMs] = record.firstSeenAtMs
                this[ReportedIssuesCacheTable.syncedAtMs] = record.syncedAtMs
                this[ReportedIssuesCacheTable.filingRef] = record.filingRef?.trim()?.takeIf(String::isNotEmpty)
                this[ReportedIssuesCacheTable.statusGeneration] = record.statusGeneration.coerceAtLeast(0L)
                this[ReportedIssuesCacheTable.trackerManaged] = record.trackerManaged
            }
        }
        return mergedRecords.size
    }

    private fun JdbcTransaction.loadAndLockExistingByKeyInTx(
        records: List<ReportedIssueCacheRecord>,
    ): Map<Triple<String, String, String>, ReportedIssueCacheRecord> {
        val dialect = SqlDialectOps.forTransaction(this)
        val out = HashMap<Triple<String, String, String>, ReportedIssueCacheRecord>(records.size)
        val grouped =
            records
                .groupBy { it.sourceType to it.sourceInstanceId }
                .entries
                .sortedWith(compareBy({ it.key.first }, { it.key.second }))
        for ((sourceKey, groupRecords) in grouped) {
            val (srcType, srcInstanceId) = sourceKey
            val sortedExtIds = groupRecords.map { it.externalIssueId }.distinct().sorted()
            for (extChunk in sortedExtIds.chunked(REPORTED_ISSUE_UPSERT_CHUNK_SIZE)) {
                dialect
                    .applyForUpdate(
                        ReportedIssuesCacheTable
                            .selectAll()
                            .where {
                                (ReportedIssuesCacheTable.sourceType eq srcType) and
                                    (ReportedIssuesCacheTable.sourceInstanceId eq srcInstanceId) and
                                    (ReportedIssuesCacheTable.externalIssueId inList extChunk)
                            }.orderBy(ReportedIssuesCacheTable.id to SortOrder.ASC),
                    ).forEach { row ->
                        val rec = row.toReportedIssueCacheRecord()
                        out[Triple(rec.sourceType, rec.sourceInstanceId, rec.externalIssueId)] = rec
                    }
            }
        }
        return out
    }

    private fun mergePreservingTrackerState(
        existing: ReportedIssueCacheRecord,
        incoming: ReportedIssueCacheRecord,
    ): ReportedIssueCacheRecord {
        // For tracker_managed rows, REST sync is metadata-enrichment only (never status-authoritative):
        // admin triage decisions and SetIssueStatus generations use dedicated locked store methods.
        val preserveTrackerStatus = existing.trackerManaged
        val existingLocalTrackerActivity =
            existing.detail.activity.filter { it.id.startsWith("tracker-status-") }
        val mergedDetail =
            if (existingLocalTrackerActivity.isEmpty()) {
                incoming.detail
            } else {
                val incomingIds = incoming.detail.activity.mapTo(HashSet()) { it.id }
                val missing = existingLocalTrackerActivity.filter { it.id !in incomingIds }
                if (missing.isEmpty()) {
                    incoming.detail
                } else {
                    incoming.detail.copy(activity = incoming.detail.activity + missing)
                }
            }
        return incoming.copy(
            trackerManaged = existing.trackerManaged || incoming.trackerManaged,
            filingRef = existing.filingRef ?: incoming.filingRef,
            statusGeneration = maxOf(existing.statusGeneration, incoming.statusGeneration),
            updatedAtMs = maxOf(existing.updatedAtMs, incoming.updatedAtMs),
            status = if (preserveTrackerStatus) existing.status else incoming.status,
            resolvedAtMs = if (preserveTrackerStatus) existing.resolvedAtMs else incoming.resolvedAtMs,
            resolutionNote = if (preserveTrackerStatus) existing.resolutionNote else incoming.resolutionNote,
            detail = mergedDetail,
        )
    }
}

internal fun ResultRow.toReportedIssueCacheRecord(): ReportedIssueCacheRecord =
    ReportedIssueCacheRecord(
        id = this[ReportedIssuesCacheTable.id],
        sourceType = this[ReportedIssuesCacheTable.sourceType],
        sourceInstanceId = this[ReportedIssuesCacheTable.sourceInstanceId],
        serverId = this[ReportedIssuesCacheTable.serverId],
        externalIssueId = this[ReportedIssuesCacheTable.externalIssueId],
        revision = this[ReportedIssuesCacheTable.revision],
        status = CanonicalIssueStatus.parse(this[ReportedIssuesCacheTable.status]),
        category = CanonicalIssueCategory.parse(this[ReportedIssuesCacheTable.category]),
        mediaType = CanonicalMediaType.parse(this[ReportedIssuesCacheTable.mediaType]),
        title = this[ReportedIssuesCacheTable.title],
        episodeTitle = this[ReportedIssuesCacheTable.episodeTitle],
        year = this[ReportedIssuesCacheTable.year],
        seasonNumber = this[ReportedIssuesCacheTable.seasonNumber],
        episodeNumber = this[ReportedIssuesCacheTable.episodeNumber],
        tmdbId = this[ReportedIssuesCacheTable.tmdbId],
        tvdbId = this[ReportedIssuesCacheTable.tvdbId],
        imdbId = this[ReportedIssuesCacheTable.imdbId],
        sourceContentId = this[ReportedIssuesCacheTable.sourceContentId],
        sourceSeriesId = this[ReportedIssuesCacheTable.sourceSeriesId],
        mediaEntityId = this[ReportedIssuesCacheTable.mediaEntityId],
        miruUserId = this[ReportedIssuesCacheTable.miruUserId],
        miruAccountId = this[ReportedIssuesCacheTable.miruAccountId],
        reporterDisplayName = this[ReportedIssuesCacheTable.reporterDisplayName],
        reportCount = this[ReportedIssuesCacheTable.reportCount],
        summaryText = this[ReportedIssuesCacheTable.summaryText],
        resolutionNote = this[ReportedIssuesCacheTable.resolutionNote],
        mirroredProviderHint = this[ReportedIssuesCacheTable.mirroredProviderHint],
        mirroredExternalId = this[ReportedIssuesCacheTable.mirroredExternalId],
        mirroredExternalUrl = this[ReportedIssuesCacheTable.mirroredExternalUrl],
        playbackSessionId = this[ReportedIssuesCacheTable.playbackSessionId],
        detail = ReportedIssueJsonCodec.decodeDetail(this[ReportedIssuesCacheTable.detailJson]),
        reportedAtMs = this[ReportedIssuesCacheTable.reportedAtMs],
        updatedAtMs = this[ReportedIssuesCacheTable.updatedAtMs],
        resolvedAtMs = this[ReportedIssuesCacheTable.resolvedAtMs],
        firstSeenAtMs = this[ReportedIssuesCacheTable.firstSeenAtMs],
        syncedAtMs = this[ReportedIssuesCacheTable.syncedAtMs],
        filingRef = this[ReportedIssuesCacheTable.filingRef],
        statusGeneration = this[ReportedIssuesCacheTable.statusGeneration],
        trackerManaged = this[ReportedIssuesCacheTable.trackerManaged],
    )

internal fun ResultRow.toReportedIssueSourceStatusRecord(): ReportedIssueSourceStatusRecord {
    val rawMode = this[ReportedIssueSourceStatusTable.accessMode]
    val mode =
        CanonicalAccessMode.entries.firstOrNull { it.name.equals(rawMode.trim(), ignoreCase = true) }
            ?: CanonicalAccessMode.UNAVAILABLE
    return ReportedIssueSourceStatusRecord(
        sourceType = this[ReportedIssueSourceStatusTable.sourceType],
        sourceInstanceId = this[ReportedIssueSourceStatusTable.sourceInstanceId],
        serverId = this[ReportedIssueSourceStatusTable.serverId],
        reportingEnabled = this[ReportedIssueSourceStatusTable.reportingEnabled],
        accessMode = mode,
        effectiveDecisions = ReportedIssueJsonCodec.decodeDecisions(this[ReportedIssueSourceStatusTable.effectiveDecisionsJson]),
        openCount = this[ReportedIssueSourceStatusTable.openCount],
        resolvedCount = this[ReportedIssueSourceStatusTable.resolvedCount],
        dismissedCount = this[ReportedIssueSourceStatusTable.dismissedCount],
        lastSyncedAtMs = this[ReportedIssueSourceStatusTable.lastSyncedAtMs],
        lastError = this[ReportedIssueSourceStatusTable.lastError],
    )
}

internal fun ResultRow.toReportedIssueSourceSettingsRecord(): ReportedIssueSourceSettingsRecord =
    ReportedIssueSourceSettingsRecord(
        sourceType = this[ReportedIssueSourceSettingsTable.sourceType],
        sourceInstanceId = this[ReportedIssueSourceSettingsTable.sourceInstanceId],
        serverId = this[ReportedIssueSourceSettingsTable.serverId],
        enabled = this[ReportedIssueSourceSettingsTable.enabled],
        baselineRequired = this[ReportedIssueSourceSettingsTable.baselineRequired],
        updatedAtMs = this[ReportedIssueSourceSettingsTable.updatedAtMs],
    )
