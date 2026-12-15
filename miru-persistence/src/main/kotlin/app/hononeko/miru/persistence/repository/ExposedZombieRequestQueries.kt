package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.SeerrDeepLinkUrl
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestItemRecord
import app.hononeko.miru.persistence.model.ZombieRequestReportRecord
import app.hononeko.miru.persistence.model.ZombieRequestScope
import app.hononeko.miru.persistence.model.ZombieRequestSort
import app.hononeko.miru.persistence.model.ZombieRequesterBreakdownRecord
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

/**
 * Dual-DB (SQLite + PostgreSQL) indexed query engine for Seerr Zombie Request Detection (MRU-165).
 *
 * Cross-references `seerr_requests_cache`, `media_entities`, `media_entity_keys`,
 * `media_items_cache`, `server_excluded_libraries`, `auth_account_media_users`,
 * `history_media_dim`, and `playback_history` using existing indexes with zero full-table scans.
 */
@Suppress("TooManyFunctions")
internal class ExposedZombieRequestQueries(
    private val readDatabase: Database,
) {
    suspend fun findZombieRequests(filter: ZombieRequestFilter): Either<MiruError.PersistenceError, ZombieRequestReportRecord> =
        readDatabase.exposedReadQuery("seerr_find_zombie_requests") {
            val jdbc = TransactionManager.current().connection.connection as Connection
            val isPostgres = isPostgresJdbc(jdbc)
            val candidates = loadCandidateRequests(filter)
            if (candidates.isEmpty()) return@exposedReadQuery ZombieRequestReportRecord.EMPTY

            val movieEntityIds =
                candidates
                    .asSequence()
                    .filter { it.mediaType == ExternalMediaType.MOVIE }
                    .map { it.mediaEntityId }
                    .distinct()
                    .toList()
            val showEntityIds =
                candidates
                    .asSequence()
                    .filter { it.mediaType == ExternalMediaType.TV }
                    .map { it.mediaEntityId }
                    .distinct()
                    .toList()
            val footprintsByEntity = loadSeerrLiveFootprints(movieEntityIds, showEntityIds, filter.serverId, isPostgres)
            val resolvedCandidates = resolveAvailableCandidates(candidates, footprintsByEntity, filter.unwatchedCutoffMs)
            if (resolvedCandidates.isEmpty()) return@exposedReadQuery ZombieRequestReportRecord.EMPTY

            val playCountsByRequest = loadPlayCounts(resolvedCandidates)
            val allZombies = filterMatchingZombies(resolvedCandidates, playCountsByRequest, filter.scope)
            if (allZombies.isEmpty()) return@exposedReadQuery ZombieRequestReportRecord.EMPTY

            val breakdown = buildRequesterBreakdown(allZombies)
            val filtered = applyRequesterFilter(allZombies, filter.requesterId)
            val sorted = sortZombieItems(filtered, filter.sort)
            val safeOffset = filter.offset.coerceAtLeast(0)
            val safeLimit = filter.limit.coerceAtLeast(0)

            ZombieRequestReportRecord(
                items = if (safeLimit == 0) emptyList() else sorted.drop(safeOffset).take(safeLimit),
                totalZombieCount = filtered.size,
                totalReclaimableBytes = sumDeduplicatedReclaimableBytes(filtered),
                requesterBreakdown = breakdown,
            )
        }

    private fun JdbcTransaction.loadCandidateRequests(filter: ZombieRequestFilter): List<CandidateRequestRow> {
        val args = mutableListOf<Pair<IColumnType<*>, Any?>>(LongColumnType() to filter.unwatchedCutoffMs)
        val mediaTypeClause =
            filter.mediaType?.let { mt ->
                args += TextColumnType() to mt.wireValue
                "AND r.media_type = ?"
            }.orEmpty()

        val sql =
            """
            SELECT
                r.request_id,
                r.media_type,
                r.is_4k,
                r.tmdb_id,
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
                me.title AS entity_title,
                me.year AS entity_year,
                me.provider_guid AS entity_provider_guid,
                me.live_server_id AS entity_live_server_id,
                me.thumb_path AS entity_thumb_path
            FROM seerr_requests_cache r
            JOIN media_entities me ON me.id = r.media_entity_id
            LEFT JOIN auth_account_media_users req_link ON req_link.media_user_id = r.miru_user_id
            WHERE r.media_status IN ('available', 'partially_available')
              AND r.request_status NOT IN ('declined', 'failed')
              AND r.media_entity_id IS NOT NULL
              AND (r.available_at_ms IS NULL OR r.available_at_ms <= ?)
              $mediaTypeClause
            ORDER BY r.request_id ASC
            """.trimIndent()

        return exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            val rows = mutableListOf<CandidateRequestRow>()
            while (rs.next()) {
                val mediaType = ExternalMediaType.parse(rs.getString("media_type")) ?: continue
                rows += rs.toCandidateRequestRow(mediaType)
            }
            rows
        }.orEmpty()
    }

    private fun ResultSet.toCandidateRequestRow(mediaType: ExternalMediaType): CandidateRequestRow {
        val rawTmdbId = (getObject("tmdb_id") as? Number)?.toLong()?.takeIf { it > 0L }
        val fallbackTmdbId = SeerrDeepLinkUrl.extractTmdbIdFromGuid(getString("entity_provider_guid"))
        return CandidateRequestRow(
            requestId = getLong("request_id"),
            mediaType = mediaType,
            is4k = getBoolean("is_4k"),
            tmdbId = rawTmdbId ?: fallbackTmdbId,
            ratingKey = getString("rating_key")?.trim()?.takeIf(String::isNotEmpty),
            ratingKey4k = getString("rating_key_4k")?.trim()?.takeIf(String::isNotEmpty),
            jellyfinMediaId = getString("jellyfin_media_id")?.trim()?.takeIf(String::isNotEmpty),
            jellyfinMediaId4k = getString("jellyfin_media_id_4k")?.trim()?.takeIf(String::isNotEmpty),
            mediaEntityId = getLong("media_entity_id"),
            seerrUserId = (getObject("seerr_user_id") as? Number)?.toLong(),
            requesterDisplayName = getString("requester_display_name")?.trim()?.takeIf(String::isNotEmpty),
            miruUserId = getString("miru_user_id")?.trim()?.takeIf(String::isNotEmpty),
            effectiveAccountId = getString("effective_account_id")?.trim()?.takeIf(String::isNotEmpty),
            requestedAtMs = getLong("requested_at_ms"),
            availableAtMs = (getObject("available_at_ms") as? Number)?.toLong(),
            entityTitle = getString("entity_title")?.trim().orEmpty(),
            entityYear = (getObject("entity_year") as? Number)?.toInt(),
            entityLiveServerId = getString("entity_live_server_id")?.trim()?.takeIf(String::isNotEmpty),
            entityThumbPath = getString("entity_thumb_path")?.trim()?.takeIf(String::isNotEmpty),
        )
    }

    private fun resolveAvailableCandidates(
        candidates: List<CandidateRequestRow>,
        footprintsByEntity: Map<Long, List<SeerrLiveMediaFootprint>>,
        unwatchedCutoffMs: Long,
    ): List<ResolvedCandidate> {
        val resolved = ArrayList<ResolvedCandidate>(candidates.size)
        for (candidate in candidates) {
            val footprints = footprintsByEntity[candidate.mediaEntityId].orEmpty()
            val selected = selectSeerrFootprintForRequest(candidate, footprints) ?: continue
            val effectiveAvailableAtMs = candidate.availableAtMs ?: selected.minAddedAtMs
            if (effectiveAvailableAtMs > unwatchedCutoffMs) continue
            val floorMs = minOf(candidate.requestedAtMs, effectiveAvailableAtMs)
            resolved +=
                ResolvedCandidate(
                    request = candidate,
                    footprint = selected,
                    effectiveAvailableAtMs = effectiveAvailableAtMs,
                    playWindowFloorMs = floorMs,
                )
        }
        return resolved
    }

    private fun JdbcTransaction.loadPlayCounts(candidates: List<ResolvedCandidate>): Map<Long, Pair<Long, Long>> {
        val rootEntityIds = candidates.mapTo(LinkedHashSet()) { it.request.mediaEntityId }
        val childToRoot = loadSeerrChildEntityToRootMap(rootEntityIds)
        val rootToAllEntities = HashMap<Long, MutableSet<Long>>(rootEntityIds.size)
        for (rootId in rootEntityIds) {
            rootToAllEntities[rootId] = linkedSetOf(rootId)
        }
        for ((childId, rootId) in childToRoot) {
            rootToAllEntities.getOrPut(rootId) { linkedSetOf(rootId) } += childId
        }

        val accountIds = candidates.mapNotNullTo(LinkedHashSet()) { it.request.effectiveAccountId }
        val mediaUserIdsByAccount = loadSeerrLinkedMediaUserIdsByAccount(accountIds)
        val minFloorByRoot = HashMap<Long, Long>(rootEntityIds.size)
        for (c in candidates) {
            val rootId = c.request.mediaEntityId
            val prev = minFloorByRoot[rootId]
            minFloorByRoot[rootId] = if (prev == null) c.playWindowFloorMs else minOf(prev, c.playWindowFloorMs)
        }

        val allQueryEntityIds = rootToAllEntities.values.flatten().distinct()
        val statsByRootAndUser = loadGroupedPlayStats(allQueryEntityIds, childToRoot, minFloorByRoot)
        val exactCountCache = HashMap<Triple<Long, String, Long>, Long>()

        val result = HashMap<Long, Pair<Long, Long>>(candidates.size)
        for (candidate in candidates) {
            val rootId = candidate.request.mediaEntityId
            val userStats = statsByRootAndUser[rootId].orEmpty()
            val requesterUserIds =
                resolveSeerrRequesterMediaUserIds(
                    miruUserId = candidate.request.miruUserId,
                    effectiveAccountId = candidate.request.effectiveAccountId,
                    mediaUserIdsByAccount = mediaUserIdsByAccount,
                )
            var totalPlays = 0L
            var requesterPlays = 0L

            for ((userId, bucket) in userStats) {
                val countForWindow =
                    resolveWindowPlayCount(
                        rootId = rootId,
                        entityIds = rootToAllEntities[rootId].orEmpty(),
                        userId = userId,
                        floorMs = candidate.playWindowFloorMs,
                        bucket = bucket,
                        exactCountCache = exactCountCache,
                    )
                totalPlays += countForWindow
                if (userId in requesterUserIds) {
                    requesterPlays += countForWindow
                }
            }
            result[candidate.request.requestId] = totalPlays to requesterPlays
        }
        return result
    }

    private fun JdbcTransaction.loadGroupedPlayStats(
        allQueryEntityIds: List<Long>,
        childToRoot: Map<Long, Long>,
        minFloorByRoot: Map<Long, Long>,
    ): Map<Long, Map<String, UserPlayBucket>> {
        val result = HashMap<Long, MutableMap<String, UserPlayBucket>>()
        for (chunk in allQueryEntityIds.chunked(SEERR_QUERY_CHUNK_SIZE)) {
            val chunkMinFloor =
                chunk.minOfOrNull { entityId ->
                    val rootId = childToRoot[entityId] ?: entityId
                    minFloorByRoot[rootId] ?: 0L
                } ?: 0L
            val placeholders = chunk.joinToString(",") { "?" }
            val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size + 1)
            chunk.forEach { args += LongColumnType() to it }
            args += LongColumnType() to chunkMinFloor
            val sql =
                """
                SELECT
                    hmd.media_entity_id,
                    ph.user_id,
                    COUNT(*) AS play_count,
                    MIN(ph.stopped_at_ms) AS min_stopped_at_ms,
                    MAX(ph.stopped_at_ms) AS max_stopped_at_ms
                FROM history_media_dim hmd
                JOIN playback_history ph ON ph.media_dim_id = hmd.id
                WHERE hmd.media_entity_id IN ($placeholders)
                  AND ph.stopped_at_ms >= ?
                GROUP BY hmd.media_entity_id, ph.user_id
                """.trimIndent()
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    val rawEntityId = rs.getLong("media_entity_id")
                    val rootId = childToRoot[rawEntityId] ?: rawEntityId
                    val userId = rs.getString("user_id")
                    val incoming =
                        UserPlayBucket(
                            playCount = rs.getLong("play_count"),
                            minStoppedAtMs = rs.getLong("min_stopped_at_ms"),
                            maxStoppedAtMs = rs.getLong("max_stopped_at_ms"),
                        )
                    val userMap = result.getOrPut(rootId) { HashMap() }
                    val existing = userMap[userId]
                    userMap[userId] =
                        if (existing == null) {
                            incoming
                        } else {
                            UserPlayBucket(
                                playCount = existing.playCount + incoming.playCount,
                                minStoppedAtMs = minOf(existing.minStoppedAtMs, incoming.minStoppedAtMs),
                                maxStoppedAtMs = maxOf(existing.maxStoppedAtMs, incoming.maxStoppedAtMs),
                            )
                        }
                }
            }
        }
        return result
    }

    @Suppress("LongParameterList")
    private fun JdbcTransaction.resolveWindowPlayCount(
        rootId: Long,
        entityIds: Set<Long>,
        userId: String,
        floorMs: Long,
        bucket: UserPlayBucket,
        exactCountCache: MutableMap<Triple<Long, String, Long>, Long>,
    ): Long =
        when {
            floorMs <= bucket.minStoppedAtMs -> bucket.playCount
            floorMs > bucket.maxStoppedAtMs -> 0L
            else ->
                exactCountCache.getOrPut(Triple(rootId, userId, floorMs)) {
                    countExactPlaysSince(entityIds, userId, floorMs)
                }
        }

    private fun JdbcTransaction.countExactPlaysSince(
        entityIds: Set<Long>,
        userId: String,
        floorMs: Long,
    ): Long {
        if (entityIds.isEmpty()) return 0L
        var total = 0L
        for (chunk in entityIds.chunked(SEERR_QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size + 2)
            chunk.forEach { args += LongColumnType() to it }
            args += TextColumnType() to userId
            args += LongColumnType() to floorMs
            val sql =
                """
                SELECT COUNT(*) AS play_count
                FROM history_media_dim hmd
                JOIN playback_history ph ON ph.media_dim_id = hmd.id
                WHERE hmd.media_entity_id IN ($placeholders)
                  AND ph.user_id = ?
                  AND ph.stopped_at_ms >= ?
                """.trimIndent()
            total +=
                exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                    if (rs.next()) rs.getLong("play_count") else 0L
                } ?: 0L
        }
        return total
    }

    private fun filterMatchingZombies(
        candidates: List<ResolvedCandidate>,
        playCountsByRequest: Map<Long, Pair<Long, Long>>,
        scope: ZombieRequestScope,
    ): List<ZombieRequestItemRecord> {
        val zombies = ArrayList<ZombieRequestItemRecord>()
        for (candidate in candidates) {
            val req = candidate.request
            val (totalPlays, requesterPlays) = playCountsByRequest[req.requestId] ?: (0L to 0L)
            val requesterMatched = req.miruUserId != null || req.effectiveAccountId != null
            val isZombie =
                when (scope) {
                    ZombieRequestScope.ANYONE -> totalPlays == 0L
                    ZombieRequestScope.REQUESTER -> totalPlays == 0L || (requesterMatched && requesterPlays == 0L)
                }
            if (!isZombie) continue

            val fp = candidate.footprint
            zombies +=
                ZombieRequestItemRecord(
                    requestId = req.requestId,
                    mediaEntityId = req.mediaEntityId,
                    mediaType = req.mediaType,
                    is4k = req.is4k,
                    tmdbId = req.tmdbId,
                    title = req.entityTitle.ifBlank { fp.title ?: fp.ratingKey },
                    year = req.entityYear ?: fp.year,
                    serverId = fp.serverId,
                    ratingKey = fp.ratingKey,
                    thumbPath = fp.thumbPath ?: req.entityThumbPath,
                    fileSizeBytes = fp.fileSizeBytes,
                    videoResolution = fp.videoResolution,
                    episodeCount = fp.episodeCount,
                    requesterKey = canonicalSeerrRequesterKey(req.effectiveAccountId, req.miruUserId, req.seerrUserId),
                    requesterDisplayName = req.requesterDisplayName,
                    miruUserId = req.miruUserId,
                    miruAccountId = req.effectiveAccountId,
                    requesterMatched = requesterMatched,
                    requestedAtMs = req.requestedAtMs,
                    availableAtMs = candidate.effectiveAvailableAtMs,
                    totalPlayCount = totalPlays,
                    requesterPlayCount = requesterPlays,
                )
        }
        return zombies
    }

    private fun buildRequesterBreakdown(zombies: List<ZombieRequestItemRecord>): List<ZombieRequesterBreakdownRecord> =
        zombies
            .groupBy { it.requesterKey }
            .map { (key, group) ->
                val sample = group.first()
                ZombieRequesterBreakdownRecord(
                    requesterKey = key,
                    requesterDisplayName = group.firstNotNullOfOrNull { it.requesterDisplayName },
                    miruUserId = group.firstNotNullOfOrNull { it.miruUserId },
                    miruAccountId = group.firstNotNullOfOrNull { it.miruAccountId },
                    requesterMatched = sample.requesterMatched,
                    zombieCount = group.size,
                    totalReclaimableBytes = sumDeduplicatedReclaimableBytes(group),
                )
            }.sortedWith(
                compareByDescending<ZombieRequesterBreakdownRecord> { it.totalReclaimableBytes }
                    .thenByDescending { it.zombieCount }
                    .thenBy { it.requesterKey },
            )

    private fun applyRequesterFilter(
        zombies: List<ZombieRequestItemRecord>,
        requesterId: String?,
    ): List<ZombieRequestItemRecord> {
        val normalized = requesterId?.trim()?.takeIf(String::isNotEmpty) ?: return zombies
        return zombies.filter { item ->
            item.requesterKey == normalized ||
                item.miruAccountId == normalized ||
                item.miruUserId == normalized
        }
    }

    private fun sumDeduplicatedReclaimableBytes(items: List<ZombieRequestItemRecord>): Long {
        val maxBytesByTarget = HashMap<Triple<Long, String, String>, Long>(items.size)
        for (item in items) {
            val bytes = item.fileSizeBytes?.takeIf { it > 0L } ?: continue
            val key = Triple(item.mediaEntityId, item.serverId, item.ratingKey)
            val prev = maxBytesByTarget[key]
            if (prev == null || bytes > prev) {
                maxBytesByTarget[key] = bytes
            }
        }
        return maxBytesByTarget.values.sum()
    }

    private fun sortZombieItems(
        items: List<ZombieRequestItemRecord>,
        sort: ZombieRequestSort,
    ): List<ZombieRequestItemRecord> {
        val comparator =
            when (sort) {
                ZombieRequestSort.SIZE_DESC ->
                    compareByDescending<ZombieRequestItemRecord> { it.fileSizeBytes ?: 0L }
                        .thenBy { it.availableAtMs }
                        .thenBy { it.requestId }
                ZombieRequestSort.SIZE_ASC ->
                    compareBy<ZombieRequestItemRecord> { it.fileSizeBytes ?: 0L }
                        .thenBy { it.availableAtMs }
                        .thenBy { it.requestId }
                ZombieRequestSort.AGE_DESC ->
                    compareBy<ZombieRequestItemRecord> { it.availableAtMs }
                        .thenByDescending { it.fileSizeBytes ?: 0L }
                        .thenBy { it.requestId }
                ZombieRequestSort.AGE_ASC ->
                    compareByDescending<ZombieRequestItemRecord> { it.availableAtMs }
                        .thenByDescending { it.fileSizeBytes ?: 0L }
                        .thenBy { it.requestId }
            }
        return items.sortedWith(comparator)
    }

    private data class CandidateRequestRow(
        val requestId: Long,
        override val mediaType: ExternalMediaType,
        override val is4k: Boolean,
        val tmdbId: Long?,
        override val ratingKey: String?,
        override val ratingKey4k: String?,
        override val jellyfinMediaId: String?,
        override val jellyfinMediaId4k: String?,
        val mediaEntityId: Long,
        val seerrUserId: Long?,
        val requesterDisplayName: String?,
        val miruUserId: String?,
        val effectiveAccountId: String?,
        val requestedAtMs: Long,
        val availableAtMs: Long?,
        val entityTitle: String,
        val entityYear: Int?,
        override val entityLiveServerId: String?,
        val entityThumbPath: String?,
    ) : SeerrMediaRequestDescriptor

    private data class ResolvedCandidate(
        val request: CandidateRequestRow,
        val footprint: SeerrLiveMediaFootprint,
        val effectiveAvailableAtMs: Long,
        val playWindowFloorMs: Long,
    )

    private data class UserPlayBucket(
        val playCount: Long,
        val minStoppedAtMs: Long,
        val maxStoppedAtMs: Long,
    )
}
