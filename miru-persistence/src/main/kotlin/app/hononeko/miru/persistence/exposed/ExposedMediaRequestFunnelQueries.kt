package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaRequestDeduplicator
import app.hononeko.miru.persistence.model.PersonalRequestFunnelFilter
import app.hononeko.miru.persistence.model.PersonalRequestFunnelReportRecord
import app.hononeko.miru.persistence.model.PersonalWaitingRequestRecord
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelReportRecord
import app.hononeko.miru.persistence.model.RequestFunnelRequesterRecord
import app.hononeko.miru.persistence.model.RequestFunnelStagesRecord
import app.hononeko.miru.persistence.model.TimeToFirstPlayBucketKey
import app.hononeko.miru.persistence.model.TimeToFirstPlayBucketRecord
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import arrow.core.Either
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.sql.Connection
import kotlin.math.ceil
import kotlin.math.roundToLong

private const val FUNNEL_MILLIS_PER_SECOND = 1_000L
private const val FUNNEL_MILLIS_PER_DAY = 86_400_000L
private const val FUNNEL_ONE_TO_7D_UPPER_EXCLUSIVE_MS = 8L * FUNNEL_MILLIS_PER_DAY
private const val FUNNEL_EIGHT_TO_30D_UPPER_INCLUSIVE_MS = 30L * FUNNEL_MILLIS_PER_DAY
private const val FUNNEL_PERCENT_SCALE = 100.0
private const val FUNNEL_ONE_DECIMAL_FACTOR = 10.0
private const val FUNNEL_P90_QUANTILE = 0.90

/**
 * Unified dual-DB (SQLite + PostgreSQL) Request-to-Play Funnel query engine over
 * `media_requests_cache` with cross-source mirror deduplication (MRU-324).
 */
internal class ExposedMediaRequestFunnelQueries(
    private val readDatabase: Database,
) {
    suspend fun analyzeRequestFunnel(
        filter: RequestFunnelFilter,
    ): Either<MiruError.PersistenceError, RequestFunnelReportRecord> =
        readDatabase.exposedReadQuery("media_requests_analyze_funnel") {
            val jdbc = TransactionManager.current().connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val normalizedServerId = filter.serverId?.trim()?.takeIf(String::isNotEmpty)
            val rawRows = loadFunnelRows(filter)
            if (rawRows.isEmpty()) return@exposedReadQuery RequestFunnelReportRecord.EMPTY

            val liveServerById = rawRows.associateBy({ it.record.id }, { it.entityLiveServerId })
            val deduplicated =
                MediaRequestDeduplicator.deduplicate(rawRows.map { it.record }).map { dedup ->
                    FunnelRow(
                        record = dedup.merged,
                        entityLiveServerId = liveServerById[dedup.primary.id],
                    )
                }

            val entityRequests = deduplicated.filter { it.record.mediaEntityId != null }
            val movieEntityIds =
                entityRequests
                    .asSequence()
                    .filter { it.record.mediaType == CanonicalRequestMediaType.MOVIE }
                    .mapNotNull { it.record.mediaEntityId }
                    .distinct()
                    .toList()
            val showEntityIds =
                entityRequests
                    .asSequence()
                    .filter { it.record.mediaType == CanonicalRequestMediaType.TV }
                    .mapNotNull { it.record.mediaEntityId }
                    .distinct()
                    .toList()
            val footprintsByEntity = loadSeerrLiveFootprints(movieEntityIds, showEntityIds, normalizedServerId, dialect)
            val serverLinkedEntities =
                if (normalizedServerId != null) {
                    loadServerLinkedEntityIds(entityRequests.mapNotNullTo(LinkedHashSet()) { it.record.mediaEntityId }, normalizedServerId)
                } else {
                    emptySet()
                }

            val scoped = scopeByServer(deduplicated, footprintsByEntity, serverLinkedEntities, normalizedServerId)
            if (scoped.isEmpty()) return@exposedReadQuery RequestFunnelReportRecord.EMPTY

            val evaluated = evaluateRequests(scoped, footprintsByEntity, normalizedServerId, dialect)
            aggregateFunnelReport(evaluated)
        }

    suspend fun analyzePersonalRequestFunnel(
        filter: PersonalRequestFunnelFilter,
    ): Either<MiruError.PersistenceError, PersonalRequestFunnelReportRecord> =
        readDatabase.exposedReadQuery("media_requests_analyze_personal_funnel") {
            val accountId = filter.accountId.trim()
            val linkedUserIds =
                filter.linkedMediaUserIds
                    .mapNotNullTo(LinkedHashSet()) { it.trim().takeIf(String::isNotEmpty) }
            if (accountId.isEmpty() && linkedUserIds.isEmpty()) {
                return@exposedReadQuery PersonalRequestFunnelReportRecord.EMPTY
            }

            val jdbc = TransactionManager.current().connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val rawRows = loadPersonalFunnelRows(accountId, linkedUserIds)
            if (rawRows.isEmpty()) return@exposedReadQuery PersonalRequestFunnelReportRecord.EMPTY

            val metaById = rawRows.associateBy({ it.record.id }, { it.entityMeta })
            val allPersonal =
                MediaRequestDeduplicator.deduplicate(rawRows.map { it.record }).map { dedup ->
                    PersonalFunnelRow(
                        record = dedup.merged,
                        entityMeta = metaById[dedup.primary.id] ?: PersonalEntityMeta(),
                    )
                }

            val inRange =
                filter.fromMs?.let { fromMs ->
                    allPersonal.filter { it.record.requestedAtMs >= fromMs }
                } ?: allPersonal
            if (inRange.isEmpty()) {
                return@exposedReadQuery PersonalRequestFunnelReportRecord.EMPTY.copy(hasAnyRequests = true)
            }

            val movieEntityIds =
                inRange
                    .asSequence()
                    .filter { it.record.mediaType == CanonicalRequestMediaType.MOVIE }
                    .mapNotNull { it.record.mediaEntityId }
                    .distinct()
                    .toList()
            val showEntityIds =
                inRange
                    .asSequence()
                    .filter { it.record.mediaType == CanonicalRequestMediaType.TV }
                    .mapNotNull { it.record.mediaEntityId }
                    .distinct()
                    .toList()
            val footprintsByEntity = loadSeerrLiveFootprints(movieEntityIds, showEntityIds, serverId = null, dialect = dialect)

            val availableCandidates = ArrayList<PersonalAvailableContext>()
            for (row in inRange) {
                val fp =
                    row.record.mediaEntityId?.let { entityId ->
                        selectSeerrFootprintForRequest(row.toDescriptor(), footprintsByEntity[entityId].orEmpty())
                    }
                if (isRequestAvailable(row.record.mediaStatus, fp)) {
                    val effectiveAvailableAtMs = row.record.availableAtMs ?: fp?.minAddedAtMs ?: row.record.requestedAtMs
                    val floorMs = minOf(row.record.requestedAtMs, effectiveAvailableAtMs)
                    availableCandidates +=
                        PersonalAvailableContext(
                            row = row,
                            footprint = fp,
                            effectiveAvailableAtMs = effectiveAvailableAtMs,
                            playWindowFloorMs = floorMs,
                        )
                }
            }

            val outcomesById =
                if (linkedUserIds.isEmpty() || availableCandidates.isEmpty()) {
                    emptyMap()
                } else {
                    loadPersonalPlayOutcomes(availableCandidates, linkedUserIds, dialect)
                }

            aggregatePersonalFunnelReport(
                requestedCount = inRange.size,
                availableCandidates = availableCandidates,
                outcomesById = outcomesById,
            )
        }

    private fun JdbcTransaction.loadFunnelRows(filter: RequestFunnelFilter): List<FunnelRow> {
        val args = mutableListOf<Pair<IColumnType<*>, Any?>>()
        val whereClauses = mutableListOf("r.request_status NOT IN ('declined', 'failed', 'cancelled')")
        filter.fromMs?.let { fromMs ->
            args += LongColumnType() to fromMs
            whereClauses += "r.requested_at_ms >= ?"
        }
        filter.mediaType?.let { mt ->
            args += TextColumnType() to mt.wireValue
            whereClauses += "r.media_type = ?"
        }

        val sql =
            """
            SELECT
                r.id,
                r.source_type,
                r.source_instance_id,
                r.server_id,
                r.external_request_id,
                r.request_status,
                r.media_status,
                r.is_4k,
                r.media_type,
                r.title,
                r.year,
                r.seasons_json,
                r.tmdb_id,
                r.tvdb_id,
                r.rating_key,
                r.rating_key_4k,
                r.jellyfin_media_id,
                r.jellyfin_media_id_4k,
                r.media_entity_id,
                r.external_requester_id,
                r.miru_user_id,
                COALESCE(r.miru_account_id, req_link.account_id) AS effective_account_id,
                r.requester_display_name,
                r.source_origin,
                r.mirrored_provider_hint,
                r.mirrored_external_id,
                r.detail_json,
                r.requested_at_ms,
                r.approved_at_ms,
                r.available_at_ms,
                r.updated_at_ms,
                r.synced_at_ms,
                me.live_server_id AS entity_live_server_id
            FROM media_requests_cache r
            LEFT JOIN media_entities me ON me.id = r.media_entity_id
            LEFT JOIN auth_account_media_users req_link ON req_link.media_user_id = r.miru_user_id
            WHERE ${whereClauses.joinToString("\n              AND ")}
            ORDER BY r.requested_at_ms ASC, r.id ASC
            """.trimIndent()

        return exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            val rows = mutableListOf<FunnelRow>()
            while (rs.next()) {
                val record = rs.toJoinedMediaRequestCacheRecord() ?: continue
                rows +=
                    FunnelRow(
                        record = record,
                        entityLiveServerId = rs.getString("entity_live_server_id")?.trim()?.takeIf(String::isNotEmpty),
                    )
            }
            rows
        }.orEmpty()
    }

    private fun JdbcTransaction.loadPersonalFunnelRows(
        accountId: String,
        linkedUserIds: Set<String>,
    ): List<PersonalFunnelRow> {
        val byId = LinkedHashMap<String, PersonalFunnelRow>()
        val userChunks: List<List<String>> =
            if (linkedUserIds.isEmpty()) listOf(emptyList()) else linkedUserIds.toList().chunked(SEERR_QUERY_CHUNK_SIZE)
        for (userChunk in userChunks) {
            val args = ArrayList<Pair<IColumnType<*>, Any?>>(userChunk.size + 1)
            val ownerConditions = ArrayList<String>(2)
            if (accountId.isNotEmpty()) {
                args += TextColumnType() to accountId
                ownerConditions += "r.miru_account_id = ?"
            }
            if (userChunk.isNotEmpty()) {
                val placeholders = userChunk.joinToString(",") { "?" }
                userChunk.forEach { args += TextColumnType() to it }
                ownerConditions += "r.miru_user_id IN ($placeholders)"
            }
            if (ownerConditions.isEmpty()) continue
            val sql =
                """
                SELECT
                    r.id,
                    r.source_type,
                    r.source_instance_id,
                    r.server_id,
                    r.external_request_id,
                    r.request_status,
                    r.media_status,
                    r.is_4k,
                    r.media_type,
                    r.title,
                    r.year,
                    r.seasons_json,
                    r.tmdb_id,
                    r.tvdb_id,
                    r.rating_key,
                    r.rating_key_4k,
                    r.jellyfin_media_id,
                    r.jellyfin_media_id_4k,
                    r.media_entity_id,
                    r.external_requester_id,
                    r.miru_user_id,
                    COALESCE(r.miru_account_id, req_link.account_id) AS effective_account_id,
                    r.requester_display_name,
                    r.source_origin,
                    r.mirrored_provider_hint,
                    r.mirrored_external_id,
                    r.detail_json,
                    r.requested_at_ms,
                    r.approved_at_ms,
                    r.available_at_ms,
                    r.updated_at_ms,
                    r.synced_at_ms,
                    me.live_server_id AS entity_live_server_id,
                    me.title AS entity_title,
                    me.year AS entity_year,
                    me.thumb_path AS entity_thumb_path
                FROM media_requests_cache r
                LEFT JOIN media_entities me ON me.id = r.media_entity_id
                LEFT JOIN auth_account_media_users req_link ON req_link.media_user_id = r.miru_user_id
                WHERE r.request_status NOT IN ('declined', 'failed', 'cancelled')
                  AND (${ownerConditions.joinToString(" OR ")})
                ORDER BY r.requested_at_ms ASC, r.id ASC
                """.trimIndent()
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    val record = rs.toJoinedMediaRequestCacheRecord() ?: continue
                    byId.putIfAbsent(
                        record.id,
                        PersonalFunnelRow(
                            record = record,
                            entityMeta =
                                PersonalEntityMeta(
                                    liveServerId = rs.getString("entity_live_server_id")?.trim()?.takeIf(String::isNotEmpty),
                                    title = rs.getString("entity_title")?.trim()?.takeIf(String::isNotEmpty),
                                    year = (rs.getObject("entity_year") as? Number)?.toInt()?.takeIf { it > 0 },
                                    thumbPath = rs.getString("entity_thumb_path")?.trim()?.takeIf(String::isNotEmpty),
                                ),
                        ),
                    )
                }
            }
        }
        return byId.values.toList()
    }

    private fun JdbcTransaction.loadServerLinkedEntityIds(
        entityIds: Set<Long>,
        serverId: String,
    ): Set<Long> {
        if (entityIds.isEmpty()) return emptySet()
        val linked = HashSet<Long>()
        for (chunk in entityIds.chunked(SEERR_QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size + 1)
            chunk.forEach { args += LongColumnType() to it }
            args += TextColumnType() to serverId
            val sql =
                "SELECT DISTINCT entity_id FROM media_entity_keys " +
                    "WHERE entity_id IN ($placeholders) AND server_id = ?"
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    linked += rs.getLong("entity_id")
                }
            }
        }
        return linked
    }

    private fun scopeByServer(
        rows: List<FunnelRow>,
        footprintsByEntity: Map<Long, List<SeerrLiveMediaFootprint>>,
        serverLinkedEntities: Set<Long>,
        normalizedServerId: String?,
    ): List<FunnelRow> {
        if (normalizedServerId == null) return rows
        return rows.filter { row ->
            if (row.record.serverId == normalizedServerId) return@filter true
            val entityId = row.record.mediaEntityId ?: return@filter false
            footprintsByEntity[entityId]?.isNotEmpty() == true || entityId in serverLinkedEntities
        }
    }

    private fun JdbcTransaction.evaluateRequests(
        rows: List<FunnelRow>,
        footprintsByEntity: Map<Long, List<SeerrLiveMediaFootprint>>,
        normalizedServerId: String?,
        dialect: SqlDialectOps,
    ): List<EvaluatedRow> {
        val availableCandidates = ArrayList<AvailableContext>()
        val selectedFootprints = HashMap<String, SeerrLiveMediaFootprint?>(rows.size)

        for (row in rows) {
            val fp =
                row.record.mediaEntityId?.let { entityId ->
                    selectSeerrFootprintForRequest(row.toDescriptor(), footprintsByEntity[entityId].orEmpty())
                }
            selectedFootprints[row.record.id] = fp
            if (isRequestAvailable(row.record.mediaStatus, fp)) {
                val effectiveAvailableAtMs = row.record.availableAtMs ?: fp?.minAddedAtMs ?: row.record.requestedAtMs
                val floorMs = minOf(row.record.requestedAtMs, effectiveAvailableAtMs)
                availableCandidates +=
                    AvailableContext(
                        row = row,
                        effectiveAvailableAtMs = effectiveAvailableAtMs,
                        playWindowFloorMs = floorMs,
                    )
            }
        }

        val outcomesById = loadPlayOutcomes(availableCandidates, normalizedServerId, dialect)
        val availableById = availableCandidates.associateBy { it.row.record.id }

        return rows.map { row ->
            val req = row.record
            val fp = selectedFootprints[req.id]
            val avail = availableById[req.id]
            val outcome = outcomesById[req.id]
            val requesterMatched = req.miruUserId != null || req.miruAccountId != null
            EvaluatedRow(
                record = req,
                requesterKey =
                    canonicalMediaRequesterKey(
                        effectiveAccountId = req.miruAccountId,
                        miruUserId = req.miruUserId,
                        sourceType = req.sourceType,
                        externalRequesterId = req.externalRequesterId,
                    ),
                requesterMatched = requesterMatched,
                footprint = fp,
                available = avail != null,
                startedByAnyone = outcome?.firstAnyPlayStartMs != null,
                completedByAnyone = outcome?.anyCompleted == true,
                timeToFirstPlayAnyMs =
                    if (avail != null && outcome?.firstAnyPlayStartMs != null) {
                        (outcome.firstAnyPlayStartMs - avail.effectiveAvailableAtMs).coerceAtLeast(0L)
                    } else {
                        null
                    },
                startedByRequester = requesterMatched && outcome?.firstRequesterPlayStartMs != null,
                completedByRequester = requesterMatched && outcome?.requesterCompleted == true,
                timeToFirstPlayRequesterMs =
                    if (avail != null && requesterMatched && outcome?.firstRequesterPlayStartMs != null) {
                        (outcome.firstRequesterPlayStartMs - avail.effectiveAvailableAtMs).coerceAtLeast(0L)
                    } else {
                        null
                    },
            )
        }
    }

    private fun isRequestAvailable(
        mediaStatus: CanonicalMediaAvailabilityStatus,
        footprint: SeerrLiveMediaFootprint?,
    ): Boolean =
        footprint != null ||
            mediaStatus == CanonicalMediaAvailabilityStatus.AVAILABLE ||
            mediaStatus == CanonicalMediaAvailabilityStatus.PARTIALLY_AVAILABLE

    private fun JdbcTransaction.loadPlayOutcomes(
        available: List<AvailableContext>,
        normalizedServerId: String?,
        dialect: SqlDialectOps,
    ): Map<String, PlayOutcome> {
        val withEntity = available.filter { it.row.record.mediaEntityId != null }
        if (withEntity.isEmpty()) return emptyMap()

        val rootEntityIds = withEntity.mapNotNullTo(LinkedHashSet()) { it.row.record.mediaEntityId }
        val childToRoot = loadSeerrChildEntityToRootMap(rootEntityIds)
        val rootToAllEntities = buildRootToEntitiesMap(rootEntityIds, childToRoot)

        val accountIds = withEntity.mapNotNullTo(LinkedHashSet()) { it.row.record.miruAccountId }
        val mediaUserIdsByAccount = loadSeerrLinkedMediaUserIdsByAccount(accountIds)
        val minFloorByRoot = HashMap<Long, Long>(rootEntityIds.size)
        for (ctx in withEntity) {
            val rootId = ctx.row.record.mediaEntityId ?: continue
            val prev = minFloorByRoot[rootId]
            minFloorByRoot[rootId] = if (prev == null) ctx.playWindowFloorMs else minOf(prev, ctx.playWindowFloorMs)
        }

        val allQueryEntityIds = rootToAllEntities.values.flatten().distinct()
        val statsByRootAndUser =
            loadGroupedPlayOutcomeStats(
                allQueryEntityIds = allQueryEntityIds,
                childToRoot = childToRoot,
                minFloorByRoot = minFloorByRoot,
                normalizedServerId = normalizedServerId,
                dialect = dialect,
            )
        val exactCache = HashMap<Triple<Long, String, Long>, WindowPlaySummary?>()

        val result = HashMap<String, PlayOutcome>(withEntity.size)
        for (ctx in withEntity) {
            val rootId = ctx.row.record.mediaEntityId ?: continue
            val userStats = statsByRootAndUser[rootId].orEmpty()
            if (userStats.isEmpty()) continue
            val req = ctx.row.record
            val requesterUserIds =
                resolveSeerrRequesterMediaUserIds(
                    miruUserId = req.miruUserId,
                    effectiveAccountId = req.miruAccountId,
                    mediaUserIdsByAccount = mediaUserIdsByAccount,
                )
            var firstAnyStart: Long? = null
            var anyCompleted = false
            var firstReqStart: Long? = null
            var reqCompleted = false

            for ((userId, bucket) in userStats) {
                val summary =
                    resolveWindowPlaySummary(
                        rootId = rootId,
                        entityIds = rootToAllEntities[rootId].orEmpty(),
                        userId = userId,
                        floorMs = ctx.playWindowFloorMs,
                        bucket = bucket,
                        normalizedServerId = normalizedServerId,
                        dialect = dialect,
                        exactCache = exactCache,
                    ) ?: continue
                firstAnyStart = if (firstAnyStart == null) summary.firstStartedAtMs else minOf(firstAnyStart, summary.firstStartedAtMs)
                if (summary.anyCompleted) anyCompleted = true
                if (userId in requesterUserIds) {
                    firstReqStart =
                        if (firstReqStart == null) summary.firstStartedAtMs else minOf(firstReqStart, summary.firstStartedAtMs)
                    if (summary.anyCompleted) reqCompleted = true
                }
            }
            if (firstAnyStart != null) {
                result[req.id] =
                    PlayOutcome(
                        firstAnyPlayStartMs = firstAnyStart,
                        anyCompleted = anyCompleted,
                        firstRequesterPlayStartMs = firstReqStart,
                        requesterCompleted = reqCompleted,
                    )
            }
        }
        return result
    }

    private fun JdbcTransaction.loadPersonalPlayOutcomes(
        available: List<PersonalAvailableContext>,
        linkedUserIds: Set<String>,
        dialect: SqlDialectOps,
    ): Map<String, PersonalOutcome> {
        val withEntity = available.filter { it.row.record.mediaEntityId != null }
        if (withEntity.isEmpty() || linkedUserIds.isEmpty()) return emptyMap()

        val rootEntityIds = withEntity.mapNotNullTo(LinkedHashSet()) { it.row.record.mediaEntityId }
        val childToRoot = loadSeerrChildEntityToRootMap(rootEntityIds)
        val rootToAllEntities = buildRootToEntitiesMap(rootEntityIds, childToRoot)

        val minFloorByRoot = HashMap<Long, Long>(rootEntityIds.size)
        for (ctx in withEntity) {
            val rootId = ctx.row.record.mediaEntityId ?: continue
            val prev = minFloorByRoot[rootId]
            minFloorByRoot[rootId] = if (prev == null) ctx.playWindowFloorMs else minOf(prev, ctx.playWindowFloorMs)
        }

        val allQueryEntityIds = rootToAllEntities.values.flatten().distinct()
        val statsByRootAndUser =
            loadGroupedPlayOutcomeStats(
                allQueryEntityIds = allQueryEntityIds,
                childToRoot = childToRoot,
                minFloorByRoot = minFloorByRoot,
                normalizedServerId = null,
                dialect = dialect,
                restrictedUserIds = linkedUserIds,
            )
        val exactCache = HashMap<Triple<Long, String, Long>, WindowPlaySummary?>()

        val result = HashMap<String, PersonalOutcome>(withEntity.size)
        for (ctx in withEntity) {
            val rootId = ctx.row.record.mediaEntityId ?: continue
            val userStats = statsByRootAndUser[rootId].orEmpty()
            if (userStats.isEmpty()) continue
            var firstStart: Long? = null
            var completed = false
            for ((userId, bucket) in userStats) {
                if (userId !in linkedUserIds) continue
                val summary =
                    resolveWindowPlaySummary(
                        rootId = rootId,
                        entityIds = rootToAllEntities[rootId].orEmpty(),
                        userId = userId,
                        floorMs = ctx.playWindowFloorMs,
                        bucket = bucket,
                        normalizedServerId = null,
                        dialect = dialect,
                        exactCache = exactCache,
                    ) ?: continue
                firstStart = if (firstStart == null) summary.firstStartedAtMs else minOf(firstStart, summary.firstStartedAtMs)
                if (summary.anyCompleted) completed = true
            }
            if (firstStart != null) {
                result[ctx.row.record.id] = PersonalOutcome(firstPlayStartMs = firstStart, completed = completed)
            }
        }
        return result
    }

    private fun buildRootToEntitiesMap(
        rootEntityIds: Set<Long>,
        childToRoot: Map<Long, Long>,
    ): Map<Long, Set<Long>> {
        val map = HashMap<Long, MutableSet<Long>>(rootEntityIds.size)
        for (rootId in rootEntityIds) {
            map[rootId] = linkedSetOf(rootId)
        }
        for ((childId, rootId) in childToRoot) {
            map.getOrPut(rootId) { linkedSetOf(rootId) } += childId
        }
        return map
    }

    private fun JdbcTransaction.loadGroupedPlayOutcomeStats(
        allQueryEntityIds: List<Long>,
        childToRoot: Map<Long, Long>,
        minFloorByRoot: Map<Long, Long>,
        normalizedServerId: String?,
        dialect: SqlDialectOps,
        restrictedUserIds: Set<String>? = null,
    ): Map<Long, Map<String, OutcomeBucket>> {
        if (restrictedUserIds != null && restrictedUserIds.isEmpty()) return emptyMap()
        val trueLiteral = dialect.trueLiteral
        val userChunks: List<List<String>?> =
            restrictedUserIds?.toList()?.chunked(SEERR_QUERY_CHUNK_SIZE) ?: listOf(null)
        val result = HashMap<Long, MutableMap<String, OutcomeBucket>>()
        for (chunk in allQueryEntityIds.chunked(SEERR_QUERY_CHUNK_SIZE)) {
            val chunkMinFloor =
                chunk.minOfOrNull { entityId ->
                    val rootId = childToRoot[entityId] ?: entityId
                    minFloorByRoot[rootId] ?: 0L
                } ?: 0L
            val placeholders = chunk.joinToString(",") { "?" }
            for (userChunk in userChunks) {
                val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size + (userChunk?.size ?: 0) + 2)
                chunk.forEach { args += LongColumnType() to it }
                args += LongColumnType() to chunkMinFloor
                val userClause =
                    userChunk?.let { users ->
                        val userPlaceholders = users.joinToString(",") { "?" }
                        users.forEach { args += TextColumnType() to it }
                        "AND ph.user_id IN ($userPlaceholders)"
                    }.orEmpty()
                val serverClause =
                    normalizedServerId?.let {
                        args += TextColumnType() to it
                        "AND ph.server_id = ?"
                    }.orEmpty()
                val sql =
                    """
                    SELECT
                        hmd.media_entity_id,
                        ph.user_id,
                        MIN(ph.stopped_at_ms) AS min_stopped_at_ms,
                        MAX(ph.stopped_at_ms) AS max_stopped_at_ms,
                        MIN(ph.started_at_ms) AS min_started_at_ms,
                        MAX(CASE WHEN ph.is_watched = $trueLiteral THEN 1 ELSE 0 END) AS any_completed
                    FROM history_media_dim hmd
                    JOIN playback_history ph ON ph.media_dim_id = hmd.id
                    WHERE hmd.media_entity_id IN ($placeholders)
                      AND ph.stopped_at_ms >= ?
                      $userClause
                      $serverClause
                    GROUP BY hmd.media_entity_id, ph.user_id
                    """.trimIndent()
                exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                    while (rs.next()) {
                        val rawEntityId = rs.getLong("media_entity_id")
                        val rootId = childToRoot[rawEntityId] ?: rawEntityId
                        val userId = rs.getString("user_id")
                        val incoming =
                            OutcomeBucket(
                                minStoppedAtMs = rs.getLong("min_stopped_at_ms"),
                                maxStoppedAtMs = rs.getLong("max_stopped_at_ms"),
                                minStartedAtMs = rs.getLong("min_started_at_ms"),
                                anyCompleted = rs.getInt("any_completed") > 0,
                            )
                        val userMap = result.getOrPut(rootId) { HashMap() }
                        val existing = userMap[userId]
                        userMap[userId] =
                            if (existing == null) {
                                incoming
                            } else {
                                OutcomeBucket(
                                    minStoppedAtMs = minOf(existing.minStoppedAtMs, incoming.minStoppedAtMs),
                                    maxStoppedAtMs = maxOf(existing.maxStoppedAtMs, incoming.maxStoppedAtMs),
                                    minStartedAtMs = minOf(existing.minStartedAtMs, incoming.minStartedAtMs),
                                    anyCompleted = existing.anyCompleted || incoming.anyCompleted,
                                )
                            }
                    }
                }
            }
        }
        return result
    }

    private fun JdbcTransaction.resolveWindowPlaySummary(
        rootId: Long,
        entityIds: Set<Long>,
        userId: String,
        floorMs: Long,
        bucket: OutcomeBucket,
        normalizedServerId: String?,
        dialect: SqlDialectOps,
        exactCache: MutableMap<Triple<Long, String, Long>, WindowPlaySummary?>,
    ): WindowPlaySummary? =
        when {
            floorMs <= bucket.minStoppedAtMs ->
                WindowPlaySummary(firstStartedAtMs = bucket.minStartedAtMs, anyCompleted = bucket.anyCompleted)
            floorMs > bucket.maxStoppedAtMs -> null
            else ->
                exactCache.getOrPut(Triple(rootId, userId, floorMs)) {
                    loadExactPlaySummarySince(entityIds, userId, floorMs, normalizedServerId, dialect)
                }
        }

    private fun JdbcTransaction.loadExactPlaySummarySince(
        entityIds: Set<Long>,
        userId: String,
        floorMs: Long,
        normalizedServerId: String?,
        dialect: SqlDialectOps,
    ): WindowPlaySummary? {
        if (entityIds.isEmpty()) return null
        val trueLiteral = dialect.trueLiteral
        var minStarted: Long? = null
        var anyCompleted = false
        for (chunk in entityIds.chunked(SEERR_QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size + 3)
            chunk.forEach { args += LongColumnType() to it }
            args += TextColumnType() to userId
            args += LongColumnType() to floorMs
            val serverClause =
                normalizedServerId?.let {
                    args += TextColumnType() to it
                    "AND ph.server_id = ?"
                }.orEmpty()
            val sql =
                """
                SELECT
                    MIN(ph.started_at_ms) AS min_started_at_ms,
                    MAX(CASE WHEN ph.is_watched = $trueLiteral THEN 1 ELSE 0 END) AS any_completed
                FROM history_media_dim hmd
                JOIN playback_history ph ON ph.media_dim_id = hmd.id
                WHERE hmd.media_entity_id IN ($placeholders)
                  AND ph.user_id = ?
                  AND ph.stopped_at_ms >= ?
                  $serverClause
                """.trimIndent()
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                if (rs.next()) {
                    val started = (rs.getObject("min_started_at_ms") as? Number)?.toLong()
                    if (started != null) {
                        val currentMin = minStarted
                        minStarted = if (currentMin == null) started else minOf(currentMin, started)
                        if (rs.getInt("any_completed") > 0) anyCompleted = true
                    }
                }
            }
        }
        return minStarted?.let { WindowPlaySummary(firstStartedAtMs = it, anyCompleted = anyCompleted) }
    }

    private fun aggregateFunnelReport(evaluated: List<EvaluatedRow>): RequestFunnelReportRecord {
        var availableCount = 0
        var startedByAnyoneCount = 0
        var completedByAnyoneCount = 0
        var startedByRequesterCount = 0
        var completedByRequesterCount = 0
        val anyDeltasSec = ArrayList<Long>()
        val reqDeltasSec = ArrayList<Long>()
        val anyBucketCounts = IntArray(TimeToFirstPlayBucketKey.entries.size)
        val reqBucketCounts = IntArray(TimeToFirstPlayBucketKey.entries.size)

        for (ev in evaluated) {
            if (!ev.available) continue
            availableCount += 1
            if (ev.startedByAnyone) startedByAnyoneCount += 1
            if (ev.completedByAnyone) completedByAnyoneCount += 1
            if (ev.startedByRequester) startedByRequesterCount += 1
            if (ev.completedByRequester) completedByRequesterCount += 1

            val anyDelta = ev.timeToFirstPlayAnyMs
            anyBucketCounts[classifyBucket(anyDelta).ordinal] += 1
            if (anyDelta != null) anyDeltasSec += anyDelta / FUNNEL_MILLIS_PER_SECOND

            val reqDelta = ev.timeToFirstPlayRequesterMs
            reqBucketCounts[classifyBucket(reqDelta).ordinal] += 1
            if (reqDelta != null) reqDeltasSec += reqDelta / FUNNEL_MILLIS_PER_SECOND
        }

        anyDeltasSec.sort()
        reqDeltasSec.sort()

        val requesters =
            evaluated
                .groupBy { it.requesterKey }
                .map { (key, group) -> buildRequesterAggregate(key, group) }
                .sortedWith(
                    compareByDescending<RequestFunnelRequesterRecord> { it.totalRequests }
                        .thenByDescending { it.totalRequestedBytes }
                        .thenBy { it.requesterKey },
                )

        return RequestFunnelReportRecord(
            stages =
                RequestFunnelStagesRecord(
                    requestedCount = evaluated.size,
                    availableCount = availableCount,
                    startedByAnyoneCount = startedByAnyoneCount,
                    completedByAnyoneCount = completedByAnyoneCount,
                    startedByRequesterCount = startedByRequesterCount,
                    completedByRequesterCount = completedByRequesterCount,
                ),
            totalRequestedBytes = sumDeduplicatedBytes(evaluated),
            medianTimeToFirstPlaySec = computeMedian(anyDeltasSec),
            p90TimeToFirstPlaySec = computePercentile(anyDeltasSec, FUNNEL_P90_QUANTILE),
            requesterMedianTimeToFirstPlaySec = computeMedian(reqDeltasSec),
            requesterP90TimeToFirstPlaySec = computePercentile(reqDeltasSec, FUNNEL_P90_QUANTILE),
            timeToFirstPlayBuckets = buildBuckets(anyBucketCounts, availableCount),
            requesterTimeToFirstPlayBuckets = buildBuckets(reqBucketCounts, availableCount),
            requesters = requesters,
        )
    }

    private fun buildRequesterAggregate(
        requesterKey: String,
        group: List<EvaluatedRow>,
    ): RequestFunnelRequesterRecord {
        val sample = group.first()
        var availableCount = 0
        var watchedByRequester = 0
        var completedByRequester = 0
        var watchedByAnyone = 0
        var completedByAnyone = 0
        val anyDeltasSec = ArrayList<Long>()
        val reqDeltasSec = ArrayList<Long>()

        for (ev in group) {
            if (!ev.available) continue
            availableCount += 1
            if (ev.startedByAnyone) watchedByAnyone += 1
            if (ev.completedByAnyone) completedByAnyone += 1
            if (ev.startedByRequester) watchedByRequester += 1
            if (ev.completedByRequester) completedByRequester += 1
            ev.timeToFirstPlayAnyMs?.let { anyDeltasSec += it / FUNNEL_MILLIS_PER_SECOND }
            ev.timeToFirstPlayRequesterMs?.let { reqDeltasSec += it / FUNNEL_MILLIS_PER_SECOND }
        }
        anyDeltasSec.sort()
        reqDeltasSec.sort()

        return RequestFunnelRequesterRecord(
            requesterKey = requesterKey,
            requesterDisplayName = group.firstNotNullOfOrNull { it.record.requesterDisplayName },
            miruUserId = group.firstNotNullOfOrNull { it.record.miruUserId },
            miruAccountId = group.firstNotNullOfOrNull { it.record.miruAccountId },
            requesterMatched = sample.requesterMatched,
            totalRequests = group.size,
            availableCount = availableCount,
            watchedByRequesterCount = watchedByRequester,
            completedByRequesterCount = completedByRequester,
            watchedByAnyoneCount = watchedByAnyone,
            completedByAnyoneCount = completedByAnyone,
            unwatchedCount = availableCount - watchedByAnyone,
            medianTimeToFirstPlaySec = computeMedian(anyDeltasSec),
            requesterMedianTimeToFirstPlaySec = computeMedian(reqDeltasSec),
            totalRequestedBytes = sumDeduplicatedBytes(group),
        )
    }

    private fun aggregatePersonalFunnelReport(
        requestedCount: Int,
        availableCandidates: List<PersonalAvailableContext>,
        outcomesById: Map<String, PersonalOutcome>,
    ): PersonalRequestFunnelReportRecord {
        var watchedByYouCount = 0
        var completedByYouCount = 0
        val deltasSec = ArrayList<Long>()
        val waitingCandidates = ArrayList<PersonalWaitingRequestRecord>()

        for (ctx in availableCandidates) {
            val outcome = outcomesById[ctx.row.record.id]
            if (outcome != null) {
                watchedByYouCount += 1
                if (outcome.completed) completedByYouCount += 1
                deltasSec += (outcome.firstPlayStartMs - ctx.effectiveAvailableAtMs).coerceAtLeast(0L) / FUNNEL_MILLIS_PER_SECOND
            } else {
                val fp = ctx.footprint ?: continue
                val req = ctx.row.record
                val meta = ctx.row.entityMeta
                waitingCandidates +=
                    PersonalWaitingRequestRecord(
                        requestId = req.legacyNumericRequestId(),
                        canonicalId = req.id,
                        sourceType = req.sourceType,
                        sourceInstanceId = req.sourceInstanceId,
                        externalRequestId = req.externalRequestId,
                        mediaType = req.mediaType.toExternalMediaType(),
                        is4k = req.is4k,
                        serverId = fp.serverId,
                        ratingKey = fp.ratingKey,
                        sectionKey = fp.sectionKey,
                        title = meta.title?.takeIf(String::isNotBlank) ?: req.title ?: fp.title ?: fp.ratingKey,
                        year = meta.year ?: req.year ?: fp.year,
                        thumbPath = fp.thumbPath ?: meta.thumbPath,
                        requestedAtMs = req.requestedAtMs,
                        availableAtMs = ctx.effectiveAvailableAtMs,
                    )
            }
        }

        deltasSec.sort()
        waitingCandidates.sortWith(
            compareByDescending<PersonalWaitingRequestRecord> { it.availableAtMs }
                .thenByDescending { it.requestedAtMs }
                .thenByDescending { it.requestId },
        )

        return PersonalRequestFunnelReportRecord(
            hasAnyRequests = true,
            requestedCount = requestedCount,
            availableCount = availableCandidates.size,
            watchedByYouCount = watchedByYouCount,
            completedByYouCount = completedByYouCount,
            unwatchedAvailableCount = availableCandidates.size - watchedByYouCount,
            medianTimeToFirstPlaySec = computeMedian(deltasSec),
            waitingCandidates = waitingCandidates,
        )
    }

    private fun sumDeduplicatedBytes(items: List<EvaluatedRow>): Long {
        val maxBytesByTarget = HashMap<Triple<Long, String, String>, Long>(items.size)
        for (ev in items) {
            val fp = ev.footprint ?: continue
            val bytes = fp.fileSizeBytes?.takeIf { it > 0L } ?: continue
            val key = Triple(fp.entityId, fp.serverId, fp.ratingKey)
            val prev = maxBytesByTarget[key]
            if (prev == null || bytes > prev) maxBytesByTarget[key] = bytes
        }
        return maxBytesByTarget.values.sum()
    }

    private fun classifyBucket(deltaMs: Long?): TimeToFirstPlayBucketKey =
        when {
            deltaMs == null -> TimeToFirstPlayBucketKey.NEVER_WATCHED
            deltaMs < FUNNEL_MILLIS_PER_DAY -> TimeToFirstPlayBucketKey.UNDER_24H
            deltaMs < FUNNEL_ONE_TO_7D_UPPER_EXCLUSIVE_MS -> TimeToFirstPlayBucketKey.ONE_TO_7D
            deltaMs <= FUNNEL_EIGHT_TO_30D_UPPER_INCLUSIVE_MS -> TimeToFirstPlayBucketKey.EIGHT_TO_30D
            else -> TimeToFirstPlayBucketKey.OVER_30D
        }

    private fun buildBuckets(
        counts: IntArray,
        availableCount: Int,
    ): List<TimeToFirstPlayBucketRecord> =
        TimeToFirstPlayBucketKey.entries.map { key ->
            val count = counts[key.ordinal]
            val share =
                if (availableCount > 0) {
                    ((count.toDouble() / availableCount.toDouble()) * FUNNEL_PERCENT_SCALE * FUNNEL_ONE_DECIMAL_FACTOR)
                        .roundToLong() / FUNNEL_ONE_DECIMAL_FACTOR
                } else {
                    null
                }
            TimeToFirstPlayBucketRecord(key = key, count = count, sharePercent = share)
        }

    private fun computeMedian(sorted: List<Long>): Long? {
        if (sorted.isEmpty()) return null
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            (sorted[mid - 1] + sorted[mid]) / 2L
        }
    }

    private fun computePercentile(
        sorted: List<Long>,
        quantile: Double,
    ): Long? {
        if (sorted.isEmpty()) return null
        val rank = ceil(quantile * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    private data class FunnelRow(
        val record: MediaRequestCacheRecord,
        val entityLiveServerId: String?,
    ) {
        fun toDescriptor(): SeerrMediaRequestDescriptor =
            object : SeerrMediaRequestDescriptor {
                override val mediaType: ExternalMediaType = record.mediaType.toExternalMediaType()
                override val is4k: Boolean = record.is4k
                override val ratingKey: String? = record.ratingKey
                override val ratingKey4k: String? = record.ratingKey4k
                override val jellyfinMediaId: String? = record.jellyfinMediaId
                override val jellyfinMediaId4k: String? = record.jellyfinMediaId4k
                override val entityLiveServerId: String? = this@FunnelRow.entityLiveServerId
            }
    }

    private data class PersonalEntityMeta(
        val liveServerId: String? = null,
        val title: String? = null,
        val year: Int? = null,
        val thumbPath: String? = null,
    )

    private data class PersonalFunnelRow(
        val record: MediaRequestCacheRecord,
        val entityMeta: PersonalEntityMeta,
    ) {
        fun toDescriptor(): SeerrMediaRequestDescriptor =
            object : SeerrMediaRequestDescriptor {
                override val mediaType: ExternalMediaType = record.mediaType.toExternalMediaType()
                override val is4k: Boolean = record.is4k
                override val ratingKey: String? = record.ratingKey
                override val ratingKey4k: String? = record.ratingKey4k
                override val jellyfinMediaId: String? = record.jellyfinMediaId
                override val jellyfinMediaId4k: String? = record.jellyfinMediaId4k
                override val entityLiveServerId: String? = entityMeta.liveServerId
            }
    }

    private data class AvailableContext(
        val row: FunnelRow,
        val effectiveAvailableAtMs: Long,
        val playWindowFloorMs: Long,
    )

    private data class PersonalAvailableContext(
        val row: PersonalFunnelRow,
        val footprint: SeerrLiveMediaFootprint?,
        val effectiveAvailableAtMs: Long,
        val playWindowFloorMs: Long,
    )

    private data class EvaluatedRow(
        val record: MediaRequestCacheRecord,
        val requesterKey: String,
        val requesterMatched: Boolean,
        val footprint: SeerrLiveMediaFootprint?,
        val available: Boolean,
        val startedByAnyone: Boolean,
        val completedByAnyone: Boolean,
        val timeToFirstPlayAnyMs: Long?,
        val startedByRequester: Boolean,
        val completedByRequester: Boolean,
        val timeToFirstPlayRequesterMs: Long?,
    )

    private data class OutcomeBucket(
        val minStoppedAtMs: Long,
        val maxStoppedAtMs: Long,
        val minStartedAtMs: Long,
        val anyCompleted: Boolean,
    )

    private data class WindowPlaySummary(
        val firstStartedAtMs: Long,
        val anyCompleted: Boolean,
    )

    private data class PlayOutcome(
        val firstAnyPlayStartMs: Long,
        val anyCompleted: Boolean,
        val firstRequesterPlayStartMs: Long?,
        val requesterCompleted: Boolean,
    )

    private data class PersonalOutcome(
        val firstPlayStartMs: Long,
        val completed: Boolean,
    )
}
