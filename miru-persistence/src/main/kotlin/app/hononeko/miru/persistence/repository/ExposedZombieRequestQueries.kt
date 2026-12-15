package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalMediaType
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

private const val ZOMBIE_QUERY_CHUNK_SIZE = 400
private const val RES_RANK_4K = 2160
private const val RES_RANK_1440 = 1440
private const val RES_RANK_1080 = 1080
private const val RES_RANK_720 = 720
private const val RES_RANK_480 = 480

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

            val footprintsByEntity = loadLiveFootprints(candidates, filter.serverId, isPostgres)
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

    private fun ResultSet.toCandidateRequestRow(mediaType: ExternalMediaType): CandidateRequestRow =
        CandidateRequestRow(
            requestId = getLong("request_id"),
            mediaType = mediaType,
            is4k = getBoolean("is_4k"),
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

    private fun JdbcTransaction.loadLiveFootprints(
        candidates: List<CandidateRequestRow>,
        serverId: String?,
        isPostgres: Boolean,
    ): Map<Long, List<LiveMediaFootprint>> {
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

        val result = HashMap<Long, MutableList<LiveMediaFootprint>>()
        if (movieEntityIds.isNotEmpty()) {
            loadLiveMovieFootprints(movieEntityIds, serverId, isPostgres, result)
        }
        if (showEntityIds.isNotEmpty()) {
            loadLiveShowFootprints(showEntityIds, serverId, isPostgres, result)
        }
        return result
    }

    private fun JdbcTransaction.loadLiveMovieFootprints(
        entityIds: List<Long>,
        serverId: String?,
        isPostgres: Boolean,
        out: MutableMap<Long, MutableList<LiveMediaFootprint>>,
    ) {
        val trueLiteral = if (isPostgres) "TRUE" else "1"
        val normalizedServerId = serverId?.trim()?.takeIf(String::isNotEmpty)
        for (chunk in entityIds.chunked(ZOMBIE_QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size + 1)
            chunk.forEach { args += LongColumnType() to it }
            val serverClause =
                normalizedServerId?.let {
                    args += TextColumnType() to it
                    "AND m.server_id = ?"
                }.orEmpty()
            val sql =
                """
                SELECT
                    mek.entity_id,
                    m.server_id,
                    m.rating_key,
                    m.title,
                    m.year,
                    m.thumb_path,
                    mek.thumb_path AS key_thumb_path,
                    m.file_size_bytes,
                    m.video_resolution,
                    ${resolutionRankSql("m.video_resolution")} AS res_rank,
                    m.added_at_ms
                FROM media_entity_keys mek
                JOIN media_items_cache m
                    ON m.server_id = mek.server_id AND m.rating_key = mek.rating_key
                WHERE mek.entity_id IN ($placeholders)
                  AND mek.is_live = $trueLiteral
                  $serverClause
                  AND NOT EXISTS (
                      SELECT 1 FROM server_excluded_libraries ex
                      WHERE ex.server_id = m.server_id AND ex.section_key = m.section_key
                  )
                """.trimIndent()
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    val entityId = rs.getLong("entity_id")
                    val rawSize = (rs.getObject("file_size_bytes") as? Number)?.toLong()?.takeIf { it > 0L }
                    val resRank = (rs.getObject("res_rank") as? Number)?.toInt()
                    val rawResolution = rs.getString("video_resolution")?.trim()?.takeIf(String::isNotEmpty)
                    out.getOrPut(entityId) { mutableListOf() } +=
                        LiveMediaFootprint(
                            entityId = entityId,
                            serverId = rs.getString("server_id"),
                            ratingKey = rs.getString("rating_key"),
                            title = rs.getString("title")?.trim()?.takeIf(String::isNotEmpty),
                            year = (rs.getObject("year") as? Number)?.toInt()?.takeIf { it > 0 },
                            thumbPath =
                                rs.getString("thumb_path")?.trim()?.takeIf(String::isNotEmpty)
                                    ?: rs.getString("key_thumb_path")?.trim()?.takeIf(String::isNotEmpty),
                            fileSizeBytes = rawSize,
                            videoResolution = rawResolution ?: rankToResolutionLabel(resRank),
                            resolutionRank = resRank,
                            minAddedAtMs = rs.getLong("added_at_ms"),
                            episodeCount = null,
                        )
                }
            }
        }
    }

    private fun JdbcTransaction.loadLiveShowFootprints(
        entityIds: List<Long>,
        serverId: String?,
        isPostgres: Boolean,
        out: MutableMap<Long, MutableList<LiveMediaFootprint>>,
    ) {
        val trueLiteral = if (isPostgres) "TRUE" else "1"
        val normalizedServerId = serverId?.trim()?.takeIf(String::isNotEmpty)
        for (chunk in entityIds.chunked(ZOMBIE_QUERY_CHUNK_SIZE)) {
            loadShowEpisodeFootprintsChunk(chunk, normalizedServerId, trueLiteral, out)
            val missing = chunk.filter { it !in out }
            if (missing.isNotEmpty()) {
                loadDirectShowFootprintsChunk(missing, normalizedServerId, trueLiteral, out)
            }
        }
    }

    private fun JdbcTransaction.loadShowEpisodeFootprintsChunk(
        chunk: List<Long>,
        normalizedServerId: String?,
        trueLiteral: String,
        out: MutableMap<Long, MutableList<LiveMediaFootprint>>,
    ) {
        val placeholders = chunk.joinToString(",") { "?" }
        val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size + 1)
        chunk.forEach { args += LongColumnType() to it }
        val serverClause =
            normalizedServerId?.let {
                args += TextColumnType() to it
                "AND mek.server_id = ?"
            }.orEmpty()
        val sql =
            """
            SELECT
                mek.entity_id,
                mek.server_id,
                mek.rating_key AS show_rating_key,
                mek.thumb_path AS key_thumb_path,
                SUM(CASE WHEN m.file_size_bytes > 0 THEN m.file_size_bytes ELSE 0 END) AS sum_size_bytes,
                MAX(CASE WHEN m.file_size_bytes > 0 THEN 1 ELSE 0 END) AS has_size,
                MIN(m.added_at_ms) AS min_added_at_ms,
                MIN(CASE WHEN m.year > 0 THEN m.year ELSE NULL END) AS min_year,
                MAX(${resolutionRankSql("m.video_resolution")}) AS max_res_rank,
                MAX(m.grandparent_title) AS show_title,
                MAX(m.thumb_path) AS item_thumb_path,
                COUNT(*) AS episode_count
            FROM media_entity_keys mek
            JOIN media_items_cache m
                ON m.server_id = mek.server_id AND m.grandparent_rating_key = mek.rating_key
            WHERE mek.entity_id IN ($placeholders)
              AND mek.is_live = $trueLiteral
              $serverClause
              AND NOT EXISTS (
                  SELECT 1 FROM server_excluded_libraries ex
                  WHERE ex.server_id = m.server_id AND ex.section_key = m.section_key
              )
            GROUP BY mek.entity_id, mek.server_id, mek.rating_key, mek.thumb_path
            """.trimIndent()
        exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val entityId = rs.getLong("entity_id")
                val hasSize = rs.getInt("has_size") > 0
                val sizeBytes = if (hasSize) rs.getLong("sum_size_bytes") else null
                val resRank = (rs.getObject("max_res_rank") as? Number)?.toInt()
                out.getOrPut(entityId) { mutableListOf() } +=
                    LiveMediaFootprint(
                        entityId = entityId,
                        serverId = rs.getString("server_id"),
                        ratingKey = rs.getString("show_rating_key"),
                        title = rs.getString("show_title")?.trim()?.takeIf(String::isNotEmpty),
                        year = (rs.getObject("min_year") as? Number)?.toInt(),
                        thumbPath =
                            rs.getString("key_thumb_path")?.trim()?.takeIf(String::isNotEmpty)
                                ?: rs.getString("item_thumb_path")?.trim()?.takeIf(String::isNotEmpty),
                        fileSizeBytes = sizeBytes,
                        videoResolution = rankToResolutionLabel(resRank),
                        resolutionRank = resRank,
                        minAddedAtMs = rs.getLong("min_added_at_ms"),
                        episodeCount = rs.getInt("episode_count"),
                    )
            }
        }
    }

    private fun JdbcTransaction.loadDirectShowFootprintsChunk(
        chunk: List<Long>,
        normalizedServerId: String?,
        trueLiteral: String,
        out: MutableMap<Long, MutableList<LiveMediaFootprint>>,
    ) {
        val placeholders = chunk.joinToString(",") { "?" }
        val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size + 1)
        chunk.forEach { args += LongColumnType() to it }
        val serverClause =
            normalizedServerId?.let {
                args += TextColumnType() to it
                "AND m.server_id = ?"
            }.orEmpty()
        val sql =
            """
            SELECT
                mek.entity_id,
                m.server_id,
                m.rating_key,
                m.title,
                m.year,
                m.thumb_path,
                mek.thumb_path AS key_thumb_path,
                m.file_size_bytes,
                m.video_resolution,
                ${resolutionRankSql("m.video_resolution")} AS res_rank,
                m.added_at_ms
            FROM media_entity_keys mek
            JOIN media_items_cache m
                ON m.server_id = mek.server_id AND m.rating_key = mek.rating_key
            WHERE mek.entity_id IN ($placeholders)
              AND mek.is_live = $trueLiteral
              $serverClause
              AND NOT EXISTS (
                  SELECT 1 FROM server_excluded_libraries ex
                  WHERE ex.server_id = m.server_id AND ex.section_key = m.section_key
              )
            """.trimIndent()
        exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val entityId = rs.getLong("entity_id")
                val rawSize = (rs.getObject("file_size_bytes") as? Number)?.toLong()?.takeIf { it > 0L }
                val resRank = (rs.getObject("res_rank") as? Number)?.toInt()
                val rawResolution = rs.getString("video_resolution")?.trim()?.takeIf(String::isNotEmpty)
                out.getOrPut(entityId) { mutableListOf() } +=
                    LiveMediaFootprint(
                        entityId = entityId,
                        serverId = rs.getString("server_id"),
                        ratingKey = rs.getString("rating_key"),
                        title = rs.getString("title")?.trim()?.takeIf(String::isNotEmpty),
                        year = (rs.getObject("year") as? Number)?.toInt()?.takeIf { it > 0 },
                        thumbPath =
                            rs.getString("key_thumb_path")?.trim()?.takeIf(String::isNotEmpty)
                                ?: rs.getString("thumb_path")?.trim()?.takeIf(String::isNotEmpty),
                        fileSizeBytes = rawSize,
                        videoResolution = rawResolution ?: rankToResolutionLabel(resRank),
                        resolutionRank = resRank,
                        minAddedAtMs = rs.getLong("added_at_ms"),
                        episodeCount = null,
                    )
            }
        }
    }

    private fun resolveAvailableCandidates(
        candidates: List<CandidateRequestRow>,
        footprintsByEntity: Map<Long, List<LiveMediaFootprint>>,
        unwatchedCutoffMs: Long,
    ): List<ResolvedCandidate> {
        val resolved = ArrayList<ResolvedCandidate>(candidates.size)
        for (candidate in candidates) {
            val footprints = footprintsByEntity[candidate.mediaEntityId].orEmpty()
            val selected = selectFootprintForRequest(candidate, footprints) ?: continue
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

    private fun selectFootprintForRequest(
        request: CandidateRequestRow,
        footprints: List<LiveMediaFootprint>,
    ): LiveMediaFootprint? {
        if (footprints.isEmpty()) return null
        val preferredKeys = request.preferredRatingKeys()
        val keyMatches =
            if (preferredKeys.isNotEmpty()) {
                footprints.filter { it.ratingKey in preferredKeys }
            } else {
                emptyList()
            }
        val pool =
            when {
                keyMatches.isNotEmpty() -> keyMatches
                request.mediaType == ExternalMediaType.MOVIE -> filterBy4kPreference(footprints, request.is4k)
                else -> footprints
            }
        return pool.minWithOrNull(footprintPreferenceComparator(request.entityLiveServerId))
    }

    private fun filterBy4kPreference(
        footprints: List<LiveMediaFootprint>,
        is4k: Boolean,
    ): List<LiveMediaFootprint> {
        val preferred =
            if (is4k) {
                footprints.filter { (it.resolutionRank ?: 0) >= RES_RANK_4K }
            } else {
                footprints.filter { (it.resolutionRank ?: 0) < RES_RANK_4K }
            }
        return preferred.ifEmpty { footprints }
    }

    private fun footprintPreferenceComparator(liveServerId: String?): Comparator<LiveMediaFootprint> =
        compareByDescending<LiveMediaFootprint> { it.fileSizeBytes ?: -1L }
            .thenByDescending { liveServerId != null && it.serverId == liveServerId }
            .thenByDescending { it.thumbPath != null }
            .thenBy { it.serverId }
            .thenBy { it.ratingKey }

    private fun JdbcTransaction.loadPlayCounts(candidates: List<ResolvedCandidate>): Map<Long, Pair<Long, Long>> {
        val rootEntityIds = candidates.mapTo(LinkedHashSet()) { it.request.mediaEntityId }
        val childToRoot = loadChildEntityToRootMap(rootEntityIds)
        val rootToAllEntities = HashMap<Long, MutableSet<Long>>(rootEntityIds.size)
        for (rootId in rootEntityIds) {
            rootToAllEntities[rootId] = linkedSetOf(rootId)
        }
        for ((childId, rootId) in childToRoot) {
            rootToAllEntities.getOrPut(rootId) { linkedSetOf(rootId) } += childId
        }

        val accountIds = candidates.mapNotNullTo(LinkedHashSet()) { it.request.effectiveAccountId }
        val mediaUserIdsByAccount = loadLinkedMediaUserIdsByAccount(accountIds)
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
            val requesterUserIds = resolveRequesterMediaUserIds(candidate.request, mediaUserIdsByAccount)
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

    private fun JdbcTransaction.loadChildEntityToRootMap(rootEntityIds: Set<Long>): Map<Long, Long> {
        val result = HashMap<Long, Long>()
        for (chunk in rootEntityIds.chunked(ZOMBIE_QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = chunk.map { LongColumnType() to it }
            val sql = "SELECT id, parent_entity_id FROM media_entities WHERE parent_entity_id IN ($placeholders)"
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    result[rs.getLong("id")] = rs.getLong("parent_entity_id")
                }
            }
        }
        return result
    }

    private fun JdbcTransaction.loadLinkedMediaUserIdsByAccount(accountIds: Set<String>): Map<String, Set<String>> {
        if (accountIds.isEmpty()) return emptyMap()
        val result = HashMap<String, MutableSet<String>>(accountIds.size)
        for (chunk in accountIds.chunked(ZOMBIE_QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = chunk.map { TextColumnType() to it }
            val sql =
                "SELECT account_id, media_user_id FROM auth_account_media_users " +
                    "WHERE account_id IN ($placeholders)"
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    result.getOrPut(rs.getString("account_id")) { LinkedHashSet() } += rs.getString("media_user_id")
                }
            }
        }
        return result
    }

    private fun JdbcTransaction.loadGroupedPlayStats(
        allQueryEntityIds: List<Long>,
        childToRoot: Map<Long, Long>,
        minFloorByRoot: Map<Long, Long>,
    ): Map<Long, Map<String, UserPlayBucket>> {
        val result = HashMap<Long, MutableMap<String, UserPlayBucket>>()
        for (chunk in allQueryEntityIds.chunked(ZOMBIE_QUERY_CHUNK_SIZE)) {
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
        for (chunk in entityIds.chunked(ZOMBIE_QUERY_CHUNK_SIZE)) {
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

    private fun resolveRequesterMediaUserIds(
        request: CandidateRequestRow,
        mediaUserIdsByAccount: Map<String, Set<String>>,
    ): Set<String> {
        val ids = LinkedHashSet<String>()
        request.miruUserId?.let { ids += it }
        request.effectiveAccountId?.let { accountId ->
            mediaUserIdsByAccount[accountId]?.let { ids.addAll(it) }
        }
        return ids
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
                    title = req.entityTitle.ifBlank { fp.title ?: fp.ratingKey },
                    year = req.entityYear ?: fp.year,
                    serverId = fp.serverId,
                    ratingKey = fp.ratingKey,
                    thumbPath = fp.thumbPath ?: req.entityThumbPath,
                    fileSizeBytes = fp.fileSizeBytes,
                    videoResolution = fp.videoResolution,
                    episodeCount = fp.episodeCount,
                    requesterKey = req.canonicalRequesterKey(),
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

    private fun resolutionRankSql(column: String): String =
        """
        CASE LOWER(TRIM(COALESCE($column, '')))
            WHEN '8k' THEN 4320
            WHEN '4320' THEN 4320
            WHEN '4320p' THEN 4320
            WHEN '4k' THEN $RES_RANK_4K
            WHEN 'uhd' THEN $RES_RANK_4K
            WHEN '2160' THEN $RES_RANK_4K
            WHEN '2160p' THEN $RES_RANK_4K
            WHEN '1440' THEN $RES_RANK_1440
            WHEN '1440p' THEN $RES_RANK_1440
            WHEN '2k' THEN $RES_RANK_1440
            WHEN '1080' THEN $RES_RANK_1080
            WHEN '1080p' THEN $RES_RANK_1080
            WHEN '1080i' THEN $RES_RANK_1080
            WHEN '720' THEN $RES_RANK_720
            WHEN '720p' THEN $RES_RANK_720
            WHEN '720i' THEN $RES_RANK_720
            WHEN '576' THEN 576
            WHEN '576p' THEN 576
            WHEN '576i' THEN 576
            WHEN '540' THEN 540
            WHEN '540p' THEN 540
            WHEN '480' THEN $RES_RANK_480
            WHEN '480p' THEN $RES_RANK_480
            WHEN '480i' THEN $RES_RANK_480
            WHEN 'sd' THEN $RES_RANK_480
            WHEN '360' THEN 360
            WHEN '360p' THEN 360
            WHEN '240' THEN 240
            WHEN '240p' THEN 240
            ELSE NULL
        END
        """.trimIndent()

    private fun rankToResolutionLabel(rank: Int?): String? =
        when {
            rank == null -> null
            rank >= RES_RANK_4K -> "4k"
            rank >= RES_RANK_1440 -> "1440"
            rank >= RES_RANK_1080 -> "1080"
            rank >= RES_RANK_720 -> "720"
            else -> "480"
        }

    private data class CandidateRequestRow(
        val requestId: Long,
        val mediaType: ExternalMediaType,
        val is4k: Boolean,
        val ratingKey: String?,
        val ratingKey4k: String?,
        val jellyfinMediaId: String?,
        val jellyfinMediaId4k: String?,
        val mediaEntityId: Long,
        val seerrUserId: Long?,
        val requesterDisplayName: String?,
        val miruUserId: String?,
        val effectiveAccountId: String?,
        val requestedAtMs: Long,
        val availableAtMs: Long?,
        val entityTitle: String,
        val entityYear: Int?,
        val entityLiveServerId: String?,
        val entityThumbPath: String?,
    ) {
        fun preferredRatingKeys(): Set<String> {
            val raw =
                if (is4k) {
                    listOfNotNull(ratingKey4k, jellyfinMediaId4k)
                } else {
                    listOfNotNull(ratingKey, jellyfinMediaId)
                }
            return raw.toSet()
        }

        fun canonicalRequesterKey(): String =
            when {
                effectiveAccountId != null -> "account:$effectiveAccountId"
                miruUserId != null -> "user:$miruUserId"
                seerrUserId != null -> "seerr:$seerrUserId"
                else -> "unknown"
            }
    }

    private data class LiveMediaFootprint(
        val entityId: Long,
        val serverId: String,
        val ratingKey: String,
        val title: String?,
        val year: Int?,
        val thumbPath: String?,
        val fileSizeBytes: Long?,
        val videoResolution: String?,
        val resolutionRank: Int?,
        val minAddedAtMs: Long,
        val episodeCount: Int?,
    )

    private data class ResolvedCandidate(
        val request: CandidateRequestRow,
        val footprint: LiveMediaFootprint,
        val effectiveAvailableAtMs: Long,
        val playWindowFloorMs: Long,
    )

    private data class UserPlayBucket(
        val playCount: Long,
        val minStoppedAtMs: Long,
        val maxStoppedAtMs: Long,
    )
}
