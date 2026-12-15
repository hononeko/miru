package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.PersonalRequestFunnelFilter
import app.hononeko.miru.persistence.model.PersonalRequestFunnelReportRecord
import app.hononeko.miru.persistence.model.PersonalWaitingRequestRecord
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelReportRecord
import app.hononeko.miru.persistence.model.RequestFunnelRequesterRecord
import app.hononeko.miru.persistence.model.RequestFunnelStagesRecord
import app.hononeko.miru.persistence.model.TimeToFirstPlayBucketKey
import app.hononeko.miru.persistence.model.TimeToFirstPlayBucketRecord
import arrow.core.Either
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.sql.Connection
import java.sql.ResultSet
import kotlin.math.ceil
import kotlin.math.roundToLong

private const val MILLIS_PER_SECOND = 1_000L
private const val MILLIS_PER_DAY = 86_400_000L
private const val ONE_TO_7D_UPPER_EXCLUSIVE_MS = 8L * MILLIS_PER_DAY
private const val EIGHT_TO_30D_UPPER_INCLUSIVE_MS = 30L * MILLIS_PER_DAY
private const val PERCENT_SCALE = 100.0
private const val ONE_DECIMAL_FACTOR = 10.0
private const val P90_QUANTILE = 0.90

/**
 * Dual-DB (SQLite + PostgreSQL) indexed query engine for Seerr Request-to-Play Funnel analytics (MRU-167).
 *
 * Cross-references `seerr_requests_cache`, `media_entities`, `media_entity_keys`,
 * `media_items_cache`, `server_excluded_libraries`, `auth_account_media_users`,
 * `history_media_dim`, and `playback_history` using existing indexes and pure Kotlin
 * percentile/bucket aggregation so SQLite and PostgreSQL produce 100% identical outputs.
 */
@Suppress("TooManyFunctions")
internal class ExposedRequestFunnelQueries(
    private val readDatabase: Database,
) {
    suspend fun analyzeRequestFunnel(filter: RequestFunnelFilter): Either<MiruError.PersistenceError, RequestFunnelReportRecord> =
        readDatabase.exposedReadQuery("seerr_analyze_request_funnel") {
            val jdbc = TransactionManager.current().connection.connection as Connection
            val isPostgres = isPostgresJdbc(jdbc)
            val normalizedServerId = filter.serverId?.trim()?.takeIf(String::isNotEmpty)
            val rawRequests = loadFunnelRequests(filter)
            if (rawRequests.isEmpty()) return@exposedReadQuery RequestFunnelReportRecord.EMPTY

            val entityRequests = rawRequests.filter { it.mediaEntityId != null }
            val movieEntityIds =
                entityRequests
                    .asSequence()
                    .filter { it.mediaType == ExternalMediaType.MOVIE }
                    .mapNotNull { it.mediaEntityId }
                    .distinct()
                    .toList()
            val showEntityIds =
                entityRequests
                    .asSequence()
                    .filter { it.mediaType == ExternalMediaType.TV }
                    .mapNotNull { it.mediaEntityId }
                    .distinct()
                    .toList()
            val footprintsByEntity = loadSeerrLiveFootprints(movieEntityIds, showEntityIds, normalizedServerId, isPostgres)
            val serverLinkedEntities =
                if (normalizedServerId != null) {
                    loadServerLinkedEntityIds(entityRequests.mapNotNullTo(LinkedHashSet()) { it.mediaEntityId }, normalizedServerId)
                } else {
                    emptySet()
                }

            val scopedRequests = scopeRequestsByServer(rawRequests, footprintsByEntity, serverLinkedEntities, normalizedServerId)
            if (scopedRequests.isEmpty()) return@exposedReadQuery RequestFunnelReportRecord.EMPTY

            val evaluated = evaluateRequests(scopedRequests, footprintsByEntity, normalizedServerId, isPostgres)
            aggregateFunnelReport(evaluated)
        }

    suspend fun analyzePersonalRequestFunnel(
        filter: PersonalRequestFunnelFilter,
    ): Either<MiruError.PersistenceError, PersonalRequestFunnelReportRecord> =
        readDatabase.exposedReadQuery("seerr_analyze_personal_request_funnel") {
            val accountId = filter.accountId.trim()
            val linkedUserIds =
                filter.linkedMediaUserIds
                    .mapNotNullTo(LinkedHashSet()) { it.trim().takeIf(String::isNotEmpty) }
            if (accountId.isEmpty() && linkedUserIds.isEmpty()) {
                return@exposedReadQuery PersonalRequestFunnelReportRecord.EMPTY
            }

            val jdbc = TransactionManager.current().connection.connection as Connection
            val isPostgres = isPostgresJdbc(jdbc)
            val allPersonalRequests = loadPersonalFunnelRequests(accountId, linkedUserIds)
            if (allPersonalRequests.isEmpty()) {
                return@exposedReadQuery PersonalRequestFunnelReportRecord.EMPTY
            }

            val inRange =
                filter.fromMs?.let { fromMs ->
                    allPersonalRequests.filter { it.requestedAtMs >= fromMs }
                } ?: allPersonalRequests
            if (inRange.isEmpty()) {
                return@exposedReadQuery PersonalRequestFunnelReportRecord.EMPTY.copy(hasAnyRequests = true)
            }

            val movieEntityIds =
                inRange
                    .asSequence()
                    .filter { it.mediaType == ExternalMediaType.MOVIE }
                    .mapNotNull { it.mediaEntityId }
                    .distinct()
                    .toList()
            val showEntityIds =
                inRange
                    .asSequence()
                    .filter { it.mediaType == ExternalMediaType.TV }
                    .mapNotNull { it.mediaEntityId }
                    .distinct()
                    .toList()
            val footprintsByEntity = loadSeerrLiveFootprints(movieEntityIds, showEntityIds, serverId = null, isPostgres = isPostgres)

            val availableCandidates = ArrayList<PersonalAvailableRequestContext>()
            for (req in inRange) {
                val fp =
                    req.mediaEntityId?.let { entityId ->
                        selectSeerrFootprintForRequest(req, footprintsByEntity[entityId].orEmpty())
                    }
                if (isRequestAvailable(req.mediaStatus, fp)) {
                    val effectiveAvailableAtMs = req.availableAtMs ?: fp?.minAddedAtMs ?: req.requestedAtMs
                    val floorMs = minOf(req.requestedAtMs, effectiveAvailableAtMs)
                    availableCandidates +=
                        PersonalAvailableRequestContext(
                            request = req,
                            footprint = fp,
                            effectiveAvailableAtMs = effectiveAvailableAtMs,
                            playWindowFloorMs = floorMs,
                        )
                }
            }

            val outcomesByRequestId =
                if (linkedUserIds.isEmpty() || availableCandidates.isEmpty()) {
                    emptyMap()
                } else {
                    loadPersonalPlayOutcomes(availableCandidates, linkedUserIds, isPostgres)
                }

            aggregatePersonalFunnelReport(
                requestedCount = inRange.size,
                availableCandidates = availableCandidates,
                outcomesByRequestId = outcomesByRequestId,
            )
        }

    private fun JdbcTransaction.loadFunnelRequests(filter: RequestFunnelFilter): List<FunnelRequestRow> {
        val args = mutableListOf<Pair<IColumnType<*>, Any?>>()
        val whereClauses = mutableListOf("r.request_status NOT IN ('declined', 'failed')")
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
                r.request_id,
                r.media_status,
                r.media_type,
                r.is_4k,
                r.rating_key,
                r.rating_key_4k,
                r.jellyfin_media_id,
                r.jellyfin_media_id_4k,
                r.media_entity_id,
                r.seerr_user_id,
                r.requester_display_name,
                r.miru_user_id,
                COALESCE(r.miru_account_id, req_link.account_id) AS effective_account_id,
                r.requested_at_ms,
                r.available_at_ms,
                me.live_server_id AS entity_live_server_id
            FROM seerr_requests_cache r
            LEFT JOIN media_entities me ON me.id = r.media_entity_id
            LEFT JOIN auth_account_media_users req_link ON req_link.media_user_id = r.miru_user_id
            WHERE ${whereClauses.joinToString("\n              AND ")}
            ORDER BY r.request_id ASC
            """.trimIndent()

        return exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            val rows = mutableListOf<FunnelRequestRow>()
            while (rs.next()) {
                val mediaType = ExternalMediaType.parse(rs.getString("media_type")) ?: continue
                rows += rs.toFunnelRequestRow(mediaType)
            }
            rows
        }.orEmpty()
    }

    private fun ResultSet.toFunnelRequestRow(mediaType: ExternalMediaType): FunnelRequestRow =
        FunnelRequestRow(
            requestId = getLong("request_id"),
            mediaStatus = ExternalMediaAvailabilityStatus.parse(getString("media_status")),
            mediaType = mediaType,
            is4k = getBoolean("is_4k"),
            ratingKey = getString("rating_key")?.trim()?.takeIf(String::isNotEmpty),
            ratingKey4k = getString("rating_key_4k")?.trim()?.takeIf(String::isNotEmpty),
            jellyfinMediaId = getString("jellyfin_media_id")?.trim()?.takeIf(String::isNotEmpty),
            jellyfinMediaId4k = getString("jellyfin_media_id_4k")?.trim()?.takeIf(String::isNotEmpty),
            mediaEntityId = (getObject("media_entity_id") as? Number)?.toLong(),
            seerrUserId = (getObject("seerr_user_id") as? Number)?.toLong(),
            requesterDisplayName = getString("requester_display_name")?.trim()?.takeIf(String::isNotEmpty),
            miruUserId = getString("miru_user_id")?.trim()?.takeIf(String::isNotEmpty),
            effectiveAccountId = getString("effective_account_id")?.trim()?.takeIf(String::isNotEmpty),
            requestedAtMs = getLong("requested_at_ms"),
            availableAtMs = (getObject("available_at_ms") as? Number)?.toLong(),
            entityLiveServerId = getString("entity_live_server_id")?.trim()?.takeIf(String::isNotEmpty),
        )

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

    private fun scopeRequestsByServer(
        requests: List<FunnelRequestRow>,
        footprintsByEntity: Map<Long, List<SeerrLiveMediaFootprint>>,
        serverLinkedEntities: Set<Long>,
        normalizedServerId: String?,
    ): List<FunnelRequestRow> {
        if (normalizedServerId == null) return requests
        return requests.filter { req ->
            val entityId = req.mediaEntityId ?: return@filter false
            footprintsByEntity[entityId]?.isNotEmpty() == true || entityId in serverLinkedEntities
        }
    }

    private fun JdbcTransaction.evaluateRequests(
        requests: List<FunnelRequestRow>,
        footprintsByEntity: Map<Long, List<SeerrLiveMediaFootprint>>,
        normalizedServerId: String?,
        isPostgres: Boolean,
    ): List<EvaluatedFunnelRequest> {
        val availableCandidates = ArrayList<AvailableRequestContext>()
        val selectedFootprints = HashMap<Long, SeerrLiveMediaFootprint?>(requests.size)

        for (req in requests) {
            val fp =
                req.mediaEntityId?.let { entityId ->
                    selectSeerrFootprintForRequest(req, footprintsByEntity[entityId].orEmpty())
                }
            selectedFootprints[req.requestId] = fp
            val isAvailable = isRequestAvailable(req.mediaStatus, fp)
            if (isAvailable) {
                val effectiveAvailableAtMs = req.availableAtMs ?: fp?.minAddedAtMs ?: req.requestedAtMs
                val floorMs = minOf(req.requestedAtMs, effectiveAvailableAtMs)
                availableCandidates +=
                    AvailableRequestContext(
                        request = req,
                        effectiveAvailableAtMs = effectiveAvailableAtMs,
                        playWindowFloorMs = floorMs,
                    )
            }
        }

        val outcomesByRequestId = loadPlayOutcomes(availableCandidates, normalizedServerId, isPostgres)
        val availableByRequestId = availableCandidates.associateBy { it.request.requestId }

        return requests.map { req ->
            val fp = selectedFootprints[req.requestId]
            val avail = availableByRequestId[req.requestId]
            val outcome = outcomesByRequestId[req.requestId]
            val requesterMatched = req.miruUserId != null || req.effectiveAccountId != null
            EvaluatedFunnelRequest(
                request = req,
                requesterKey = canonicalSeerrRequesterKey(req.effectiveAccountId, req.miruUserId, req.seerrUserId),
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
        mediaStatus: ExternalMediaAvailabilityStatus,
        footprint: SeerrLiveMediaFootprint?,
    ): Boolean =
        footprint != null ||
            mediaStatus == ExternalMediaAvailabilityStatus.AVAILABLE ||
            mediaStatus == ExternalMediaAvailabilityStatus.PARTIALLY_AVAILABLE

    private fun JdbcTransaction.loadPlayOutcomes(
        available: List<AvailableRequestContext>,
        normalizedServerId: String?,
        isPostgres: Boolean,
    ): Map<Long, RequestPlayOutcome> {
        val withEntity = available.filter { it.request.mediaEntityId != null }
        if (withEntity.isEmpty()) return emptyMap()

        val rootEntityIds = withEntity.mapNotNullTo(LinkedHashSet()) { it.request.mediaEntityId }
        val childToRoot = loadSeerrChildEntityToRootMap(rootEntityIds)
        val rootToAllEntities = HashMap<Long, MutableSet<Long>>(rootEntityIds.size)
        for (rootId in rootEntityIds) {
            rootToAllEntities[rootId] = linkedSetOf(rootId)
        }
        for ((childId, rootId) in childToRoot) {
            rootToAllEntities.getOrPut(rootId) { linkedSetOf(rootId) } += childId
        }

        val accountIds = withEntity.mapNotNullTo(LinkedHashSet()) { it.request.effectiveAccountId }
        val mediaUserIdsByAccount = loadSeerrLinkedMediaUserIdsByAccount(accountIds)
        val minFloorByRoot = HashMap<Long, Long>(rootEntityIds.size)
        for (ctx in withEntity) {
            val rootId = ctx.request.mediaEntityId ?: continue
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
                isPostgres = isPostgres,
            )
        val exactCache = HashMap<Triple<Long, String, Long>, UserWindowPlaySummary?>()

        val result = HashMap<Long, RequestPlayOutcome>(withEntity.size)
        for (ctx in withEntity) {
            val rootId = ctx.request.mediaEntityId ?: continue
            val userStats = statsByRootAndUser[rootId].orEmpty()
            if (userStats.isEmpty()) continue
            val requesterUserIds =
                resolveSeerrRequesterMediaUserIds(
                    miruUserId = ctx.request.miruUserId,
                    effectiveAccountId = ctx.request.effectiveAccountId,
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
                        isPostgres = isPostgres,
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
                result[ctx.request.requestId] =
                    RequestPlayOutcome(
                        firstAnyPlayStartMs = firstAnyStart,
                        anyCompleted = anyCompleted,
                        firstRequesterPlayStartMs = firstReqStart,
                        requesterCompleted = reqCompleted,
                    )
            }
        }
        return result
    }

    private fun JdbcTransaction.loadPersonalFunnelRequests(
        accountId: String,
        linkedUserIds: Set<String>,
    ): List<PersonalFunnelRequestRow> {
        val byRequestId = LinkedHashMap<Long, PersonalFunnelRequestRow>()
        val userChunks: List<List<String>> =
            if (linkedUserIds.isEmpty()) {
                listOf(emptyList())
            } else {
                linkedUserIds.toList().chunked(SEERR_QUERY_CHUNK_SIZE)
            }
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
                    r.request_id,
                    r.media_status,
                    r.media_type,
                    r.is_4k,
                    r.rating_key,
                    r.rating_key_4k,
                    r.jellyfin_media_id,
                    r.jellyfin_media_id_4k,
                    r.media_entity_id,
                    r.requested_at_ms,
                    r.available_at_ms,
                    me.live_server_id AS entity_live_server_id,
                    me.title AS entity_title,
                    me.year AS entity_year,
                    me.thumb_path AS entity_thumb_path
                FROM seerr_requests_cache r
                LEFT JOIN media_entities me ON me.id = r.media_entity_id
                WHERE r.request_status NOT IN ('declined', 'failed')
                  AND (${ownerConditions.joinToString(" OR ")})
                ORDER BY r.request_id ASC
                """.trimIndent()
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    val mediaType = ExternalMediaType.parse(rs.getString("media_type")) ?: continue
                    val row = rs.toPersonalFunnelRequestRow(mediaType)
                    byRequestId.putIfAbsent(row.requestId, row)
                }
            }
        }
        return byRequestId.values.sortedBy { it.requestId }
    }

    private fun ResultSet.toPersonalFunnelRequestRow(mediaType: ExternalMediaType): PersonalFunnelRequestRow =
        PersonalFunnelRequestRow(
            requestId = getLong("request_id"),
            mediaStatus = ExternalMediaAvailabilityStatus.parse(getString("media_status")),
            mediaType = mediaType,
            is4k = getBoolean("is_4k"),
            ratingKey = getString("rating_key")?.trim()?.takeIf(String::isNotEmpty),
            ratingKey4k = getString("rating_key_4k")?.trim()?.takeIf(String::isNotEmpty),
            jellyfinMediaId = getString("jellyfin_media_id")?.trim()?.takeIf(String::isNotEmpty),
            jellyfinMediaId4k = getString("jellyfin_media_id_4k")?.trim()?.takeIf(String::isNotEmpty),
            mediaEntityId = (getObject("media_entity_id") as? Number)?.toLong(),
            requestedAtMs = getLong("requested_at_ms"),
            availableAtMs = (getObject("available_at_ms") as? Number)?.toLong(),
            entityLiveServerId = getString("entity_live_server_id")?.trim()?.takeIf(String::isNotEmpty),
            entityTitle = getString("entity_title")?.trim()?.takeIf(String::isNotEmpty),
            entityYear = (getObject("entity_year") as? Number)?.toInt()?.takeIf { it > 0 },
            entityThumbPath = getString("entity_thumb_path")?.trim()?.takeIf(String::isNotEmpty),
        )

    private fun JdbcTransaction.loadPersonalPlayOutcomes(
        available: List<PersonalAvailableRequestContext>,
        linkedUserIds: Set<String>,
        isPostgres: Boolean,
    ): Map<Long, PersonalPlayOutcome> {
        val withEntity = available.filter { it.request.mediaEntityId != null }
        if (withEntity.isEmpty() || linkedUserIds.isEmpty()) return emptyMap()

        val rootEntityIds = withEntity.mapNotNullTo(LinkedHashSet()) { it.request.mediaEntityId }
        val childToRoot = loadSeerrChildEntityToRootMap(rootEntityIds)
        val rootToAllEntities = HashMap<Long, MutableSet<Long>>(rootEntityIds.size)
        for (rootId in rootEntityIds) {
            rootToAllEntities[rootId] = linkedSetOf(rootId)
        }
        for ((childId, rootId) in childToRoot) {
            rootToAllEntities.getOrPut(rootId) { linkedSetOf(rootId) } += childId
        }

        val minFloorByRoot = HashMap<Long, Long>(rootEntityIds.size)
        for (ctx in withEntity) {
            val rootId = ctx.request.mediaEntityId ?: continue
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
                isPostgres = isPostgres,
                restrictedUserIds = linkedUserIds,
            )
        val exactCache = HashMap<Triple<Long, String, Long>, UserWindowPlaySummary?>()

        val result = HashMap<Long, PersonalPlayOutcome>(withEntity.size)
        for (ctx in withEntity) {
            val rootId = ctx.request.mediaEntityId ?: continue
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
                        isPostgres = isPostgres,
                        exactCache = exactCache,
                    ) ?: continue
                firstStart = if (firstStart == null) summary.firstStartedAtMs else minOf(firstStart, summary.firstStartedAtMs)
                if (summary.anyCompleted) completed = true
            }
            if (firstStart != null) {
                result[ctx.request.requestId] = PersonalPlayOutcome(firstPlayStartMs = firstStart, completed = completed)
            }
        }
        return result
    }

    private fun aggregatePersonalFunnelReport(
        requestedCount: Int,
        availableCandidates: List<PersonalAvailableRequestContext>,
        outcomesByRequestId: Map<Long, PersonalPlayOutcome>,
    ): PersonalRequestFunnelReportRecord {
        var watchedByYouCount = 0
        var completedByYouCount = 0
        val deltasSec = ArrayList<Long>()
        val waitingCandidates = ArrayList<PersonalWaitingRequestRecord>()

        for (ctx in availableCandidates) {
            val outcome = outcomesByRequestId[ctx.request.requestId]
            if (outcome != null) {
                watchedByYouCount += 1
                if (outcome.completed) completedByYouCount += 1
                deltasSec += (outcome.firstPlayStartMs - ctx.effectiveAvailableAtMs).coerceAtLeast(0L) / MILLIS_PER_SECOND
            } else {
                val fp = ctx.footprint ?: continue
                val req = ctx.request
                waitingCandidates +=
                    PersonalWaitingRequestRecord(
                        requestId = req.requestId,
                        mediaType = req.mediaType,
                        is4k = req.is4k,
                        serverId = fp.serverId,
                        ratingKey = fp.ratingKey,
                        sectionKey = fp.sectionKey,
                        title = req.entityTitle?.takeIf(String::isNotBlank) ?: fp.title ?: fp.ratingKey,
                        year = req.entityYear ?: fp.year,
                        thumbPath = fp.thumbPath ?: req.entityThumbPath,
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

    private fun JdbcTransaction.loadGroupedPlayOutcomeStats(
        allQueryEntityIds: List<Long>,
        childToRoot: Map<Long, Long>,
        minFloorByRoot: Map<Long, Long>,
        normalizedServerId: String?,
        isPostgres: Boolean,
        restrictedUserIds: Set<String>? = null,
    ): Map<Long, Map<String, UserPlayOutcomeBucket>> {
        if (restrictedUserIds != null && restrictedUserIds.isEmpty()) return emptyMap()
        val trueLiteral = if (isPostgres) "TRUE" else "1"
        val userChunks: List<List<String>?> =
            restrictedUserIds?.toList()?.chunked(SEERR_QUERY_CHUNK_SIZE) ?: listOf(null)
        val result = HashMap<Long, MutableMap<String, UserPlayOutcomeBucket>>()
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
                            UserPlayOutcomeBucket(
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
                                UserPlayOutcomeBucket(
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

    @Suppress("LongParameterList")
    private fun JdbcTransaction.resolveWindowPlaySummary(
        rootId: Long,
        entityIds: Set<Long>,
        userId: String,
        floorMs: Long,
        bucket: UserPlayOutcomeBucket,
        normalizedServerId: String?,
        isPostgres: Boolean,
        exactCache: MutableMap<Triple<Long, String, Long>, UserWindowPlaySummary?>,
    ): UserWindowPlaySummary? =
        when {
            floorMs <= bucket.minStoppedAtMs ->
                UserWindowPlaySummary(
                    firstStartedAtMs = bucket.minStartedAtMs,
                    anyCompleted = bucket.anyCompleted,
                )
            floorMs > bucket.maxStoppedAtMs -> null
            else ->
                exactCache.getOrPut(Triple(rootId, userId, floorMs)) {
                    loadExactPlaySummarySince(entityIds, userId, floorMs, normalizedServerId, isPostgres)
                }
        }

    private fun JdbcTransaction.loadExactPlaySummarySince(
        entityIds: Set<Long>,
        userId: String,
        floorMs: Long,
        normalizedServerId: String?,
        isPostgres: Boolean,
    ): UserWindowPlaySummary? {
        if (entityIds.isEmpty()) return null
        val trueLiteral = if (isPostgres) "TRUE" else "1"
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
        return minStarted?.let { UserWindowPlaySummary(firstStartedAtMs = it, anyCompleted = anyCompleted) }
    }

    private fun aggregateFunnelReport(evaluated: List<EvaluatedFunnelRequest>): RequestFunnelReportRecord {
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
            anyBucketCounts[classifyTimeToFirstPlayBucket(anyDelta).ordinal] += 1
            if (anyDelta != null) anyDeltasSec += anyDelta / MILLIS_PER_SECOND

            val reqDelta = ev.timeToFirstPlayRequesterMs
            reqBucketCounts[classifyTimeToFirstPlayBucket(reqDelta).ordinal] += 1
            if (reqDelta != null) reqDeltasSec += reqDelta / MILLIS_PER_SECOND
        }

        anyDeltasSec.sort()
        reqDeltasSec.sort()

        val stages =
            RequestFunnelStagesRecord(
                requestedCount = evaluated.size,
                availableCount = availableCount,
                startedByAnyoneCount = startedByAnyoneCount,
                completedByAnyoneCount = completedByAnyoneCount,
                startedByRequesterCount = startedByRequesterCount,
                completedByRequesterCount = completedByRequesterCount,
            )

        val requesters = buildRequesterRecords(evaluated)

        return RequestFunnelReportRecord(
            stages = stages,
            totalRequestedBytes = sumDeduplicatedRequestedBytes(evaluated),
            medianTimeToFirstPlaySec = computeMedian(anyDeltasSec),
            p90TimeToFirstPlaySec = computeP90(anyDeltasSec),
            requesterMedianTimeToFirstPlaySec = computeMedian(reqDeltasSec),
            requesterP90TimeToFirstPlaySec = computeP90(reqDeltasSec),
            timeToFirstPlayBuckets = buildBuckets(anyBucketCounts, availableCount),
            requesterTimeToFirstPlayBuckets = buildBuckets(reqBucketCounts, availableCount),
            requesters = requesters,
        )
    }

    private fun buildRequesterRecords(evaluated: List<EvaluatedFunnelRequest>): List<RequestFunnelRequesterRecord> =
        evaluated
            .groupBy { it.requesterKey }
            .map { (key, group) ->
                val sample = group.first()
                val available = group.filter { it.available }
                val watchedByAnyone = available.count { it.startedByAnyone }
                val completedByAnyone = available.count { it.completedByAnyone }
                val watchedByRequester = available.count { it.startedByRequester }
                val completedByRequester = available.count { it.completedByRequester }
                val anyDeltas = available.mapNotNull { it.timeToFirstPlayAnyMs?.div(MILLIS_PER_SECOND) }.sorted()
                val reqDeltas = available.mapNotNull { it.timeToFirstPlayRequesterMs?.div(MILLIS_PER_SECOND) }.sorted()
                RequestFunnelRequesterRecord(
                    requesterKey = key,
                    requesterDisplayName = group.firstNotNullOfOrNull { it.request.requesterDisplayName },
                    miruUserId = group.firstNotNullOfOrNull { it.request.miruUserId },
                    miruAccountId = group.firstNotNullOfOrNull { it.request.effectiveAccountId },
                    requesterMatched = sample.requesterMatched,
                    totalRequests = group.size,
                    availableCount = available.size,
                    watchedByRequesterCount = watchedByRequester,
                    completedByRequesterCount = completedByRequester,
                    watchedByAnyoneCount = watchedByAnyone,
                    completedByAnyoneCount = completedByAnyone,
                    unwatchedCount = available.size - watchedByAnyone,
                    medianTimeToFirstPlaySec = computeMedian(anyDeltas),
                    requesterMedianTimeToFirstPlaySec = computeMedian(reqDeltas),
                    totalRequestedBytes = sumDeduplicatedRequestedBytes(group),
                )
            }

    private fun sumDeduplicatedRequestedBytes(evaluated: List<EvaluatedFunnelRequest>): Long {
        val maxBytesByTarget = HashMap<Triple<Long, String, String>, Long>(evaluated.size)
        for (ev in evaluated) {
            val fp = ev.footprint ?: continue
            val bytes = fp.fileSizeBytes?.takeIf { it > 0L } ?: continue
            val key = Triple(fp.entityId, fp.serverId, fp.ratingKey)
            val prev = maxBytesByTarget[key]
            if (prev == null || bytes > prev) {
                maxBytesByTarget[key] = bytes
            }
        }
        return maxBytesByTarget.values.sum()
    }

    private fun classifyTimeToFirstPlayBucket(deltaMs: Long?): TimeToFirstPlayBucketKey =
        when {
            deltaMs == null -> TimeToFirstPlayBucketKey.NEVER_WATCHED
            deltaMs < MILLIS_PER_DAY -> TimeToFirstPlayBucketKey.UNDER_24H
            deltaMs < ONE_TO_7D_UPPER_EXCLUSIVE_MS -> TimeToFirstPlayBucketKey.ONE_TO_7D
            deltaMs <= EIGHT_TO_30D_UPPER_INCLUSIVE_MS -> TimeToFirstPlayBucketKey.EIGHT_TO_30D
            else -> TimeToFirstPlayBucketKey.OVER_30D
        }

    private fun buildBuckets(
        counts: IntArray,
        availableCount: Int,
    ): List<TimeToFirstPlayBucketRecord> =
        TimeToFirstPlayBucketKey.entries.map { key ->
            val count = counts[key.ordinal]
            val share =
                if (availableCount <= 0) {
                    null
                } else {
                    roundOneDecimal(count.toDouble() * PERCENT_SCALE / availableCount.toDouble())
                }
            TimeToFirstPlayBucketRecord(key = key, count = count, sharePercent = share)
        }

    private fun computeMedian(sorted: List<Long>): Long? {
        val n = sorted.size
        if (n == 0) return null
        return if (n % 2 == 1) {
            sorted[n / 2]
        } else {
            (sorted[n / 2 - 1] + sorted[n / 2]) / 2L
        }
    }

    private fun computeP90(sorted: List<Long>): Long? {
        val n = sorted.size
        if (n == 0) return null
        val rankIndex = ceil(P90_QUANTILE * n).toInt().coerceIn(1, n) - 1
        return sorted[rankIndex]
    }

    private fun roundOneDecimal(value: Double): Double = (value * ONE_DECIMAL_FACTOR).roundToLong() / ONE_DECIMAL_FACTOR

    private data class FunnelRequestRow(
        val requestId: Long,
        val mediaStatus: ExternalMediaAvailabilityStatus,
        override val mediaType: ExternalMediaType,
        override val is4k: Boolean,
        override val ratingKey: String?,
        override val ratingKey4k: String?,
        override val jellyfinMediaId: String?,
        override val jellyfinMediaId4k: String?,
        val mediaEntityId: Long?,
        val seerrUserId: Long?,
        val requesterDisplayName: String?,
        val miruUserId: String?,
        val effectiveAccountId: String?,
        val requestedAtMs: Long,
        val availableAtMs: Long?,
        override val entityLiveServerId: String?,
    ) : SeerrMediaRequestDescriptor

    private data class AvailableRequestContext(
        val request: FunnelRequestRow,
        val effectiveAvailableAtMs: Long,
        val playWindowFloorMs: Long,
    )

    private data class UserPlayOutcomeBucket(
        val minStoppedAtMs: Long,
        val maxStoppedAtMs: Long,
        val minStartedAtMs: Long,
        val anyCompleted: Boolean,
    )

    private data class UserWindowPlaySummary(
        val firstStartedAtMs: Long,
        val anyCompleted: Boolean,
    )

    private data class RequestPlayOutcome(
        val firstAnyPlayStartMs: Long,
        val anyCompleted: Boolean,
        val firstRequesterPlayStartMs: Long?,
        val requesterCompleted: Boolean,
    )

    private data class EvaluatedFunnelRequest(
        val request: FunnelRequestRow,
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

    private data class PersonalFunnelRequestRow(
        val requestId: Long,
        val mediaStatus: ExternalMediaAvailabilityStatus,
        override val mediaType: ExternalMediaType,
        override val is4k: Boolean,
        override val ratingKey: String?,
        override val ratingKey4k: String?,
        override val jellyfinMediaId: String?,
        override val jellyfinMediaId4k: String?,
        val mediaEntityId: Long?,
        val requestedAtMs: Long,
        val availableAtMs: Long?,
        override val entityLiveServerId: String?,
        val entityTitle: String?,
        val entityYear: Int?,
        val entityThumbPath: String?,
    ) : SeerrMediaRequestDescriptor

    private data class PersonalAvailableRequestContext(
        val request: PersonalFunnelRequestRow,
        val footprint: SeerrLiveMediaFootprint?,
        val effectiveAvailableAtMs: Long,
        val playWindowFloorMs: Long,
    )

    private data class PersonalPlayOutcome(
        val firstPlayStartMs: Long,
        val completed: Boolean,
    )
}
