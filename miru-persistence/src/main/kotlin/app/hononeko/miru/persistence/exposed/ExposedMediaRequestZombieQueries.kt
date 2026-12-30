package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.SeerrDeepLinkUrl
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaRequestDeduplicator
import app.hononeko.miru.persistence.model.MediaRequestJsonCodec
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestItemRecord
import app.hononeko.miru.persistence.model.ZombieRequestReportRecord
import app.hononeko.miru.persistence.model.ZombieRequestScope
import app.hononeko.miru.persistence.model.ZombieRequestSort
import app.hononeko.miru.persistence.model.ZombieRequesterBreakdownRecord
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalRequestSourceOrigin
import app.hononeko.miru.requests.CanonicalRequestStatus
import arrow.core.Either
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.ResultSet
import java.util.Locale

internal fun canonicalMediaRequesterKey(
    effectiveAccountId: String?,
    miruUserId: String?,
    sourceType: String,
    externalRequesterId: String?,
): String =
    when {
        effectiveAccountId != null -> "account:$effectiveAccountId"
        miruUserId != null -> "user:$miruUserId"
        !externalRequesterId.isNullOrBlank() -> "${sourceType.trim().lowercase(Locale.ROOT)}:${externalRequesterId.trim()}"
        else -> "unknown"
    }

internal fun CanonicalRequestMediaType.toExternalMediaType(): ExternalMediaType =
    when (this) {
        CanonicalRequestMediaType.MOVIE -> ExternalMediaType.MOVIE
        CanonicalRequestMediaType.TV -> ExternalMediaType.TV
    }

/**
 * Unified dual-DB (SQLite + PostgreSQL) Zombie Request query engine over `media_requests_cache`
 * with cross-source mirror deduplication (MRU-324).
 */
internal class ExposedMediaRequestZombieQueries(
    private val readDatabase: Database,
) {
    suspend fun findZombieRequests(
        filter: ZombieRequestFilter,
    ): Either<MiruError.PersistenceError, ZombieRequestReportRecord> =
        readDatabase.exposedReadQuery("media_requests_find_zombie_requests") {
            val activeSources = filter.activeSources
            if (activeSources != null && activeSources.isEmpty()) {
                return@exposedReadQuery ZombieRequestReportRecord.EMPTY
            }
            val dialect = SqlDialectOps.forTransaction(this)
            val loadedCandidates = loadCandidateRows(filter, dialect)
            val rawCandidates =
                if (activeSources == null) {
                    loadedCandidates
                } else {
                    loadedCandidates.filter { row ->
                        (row.record.sourceType.lowercase(Locale.ROOT) to row.record.sourceInstanceId) in activeSources
                    }
                }
            if (rawCandidates.isEmpty()) return@exposedReadQuery ZombieRequestReportRecord.EMPTY

            val entityMetaById = rawCandidates.associateBy({ it.record.id }, { it.entityMeta })
            val deduplicated =
                MediaRequestDeduplicator
                    .deduplicate(rawCandidates.map { it.record })
                    .mapNotNull { dedup ->
                        val merged = dedup.merged
                        val isAvailable =
                            merged.mediaStatus == CanonicalMediaAvailabilityStatus.AVAILABLE ||
                                merged.mediaStatus == CanonicalMediaAvailabilityStatus.PARTIALLY_AVAILABLE
                        if (!isAvailable) return@mapNotNull null
                        val mergedAvailableAtMs = merged.availableAtMs
                        if (mergedAvailableAtMs != null && mergedAvailableAtMs > filter.unwatchedCutoffMs) {
                            return@mapNotNull null
                        }
                        val meta = entityMetaById[dedup.primary.id] ?: EntityMetaRow()
                        DeduplicatedZombieCandidate(
                            record = merged,
                            entityMeta = meta,
                        )
                    }

            val withEntity = deduplicated.filter { it.record.mediaEntityId != null }
            if (withEntity.isEmpty()) return@exposedReadQuery ZombieRequestReportRecord.EMPTY

            val movieEntityIds =
                withEntity
                    .asSequence()
                    .filter { it.record.mediaType == CanonicalRequestMediaType.MOVIE }
                    .mapNotNull { it.record.mediaEntityId }
                    .distinct()
                    .toList()
            val showEntityIds =
                withEntity
                    .asSequence()
                    .filter { it.record.mediaType == CanonicalRequestMediaType.TV }
                    .mapNotNull { it.record.mediaEntityId }
                    .distinct()
                    .toList()

            val footprintsByEntity = loadSeerrLiveFootprints(movieEntityIds, showEntityIds, filter.serverId, dialect)
            val resolvedCandidates = resolveAvailableCandidates(withEntity, footprintsByEntity, filter.unwatchedCutoffMs)
            if (resolvedCandidates.isEmpty()) return@exposedReadQuery ZombieRequestReportRecord.EMPTY

            val playCountsById = loadPlayCounts(resolvedCandidates, dialect)
            val allZombies = filterMatchingZombies(resolvedCandidates, playCountsById, filter.scope)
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

    private fun JdbcTransaction.loadCandidateRows(
        filter: ZombieRequestFilter,
        dialect: SqlDialectOps,
    ): List<RawZombieRow> =
        buildSql(dialect) {
            append(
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
                    me.title AS entity_title,
                    me.year AS entity_year,
                    me.provider_guid AS entity_provider_guid,
                    me.live_server_id AS entity_live_server_id
                FROM media_requests_cache r
                JOIN media_entities me ON me.id = r.media_entity_id
                LEFT JOIN auth_account_media_users req_link ON req_link.media_user_id = r.miru_user_id
                WHERE (r.media_status IN ('available', 'partially_available') OR r.mirrored_external_id IS NOT NULL)
                  AND r.request_status NOT IN ('declined', 'failed', 'cancelled')
                  AND r.media_entity_id IS NOT NULL
                  AND (r.mirrored_external_id IS NOT NULL OR r.available_at_ms IS NULL OR r.available_at_ms <=
                """.trimIndent() + " ",
            )
            param(filter.unwatchedCutoffMs)
            append(")")
            filter.mediaType?.let { mt ->
                append(" AND r.media_type = ")
                param(mt.wireValue)
            }
            append(" ORDER BY r.requested_at_ms ASC, r.id ASC")
        }.query(this, dialect) { rs ->
            val rows = mutableListOf<RawZombieRow>()
            while (rs.next()) {
                val record = rs.toJoinedMediaRequestCacheRecord() ?: continue
                val entityTmdbId = SeerrDeepLinkUrl.extractTmdbIdFromGuid(rs.getString("entity_provider_guid"))
                rows +=
                    RawZombieRow(
                        record = record.copy(tmdbId = record.tmdbId ?: entityTmdbId),
                        entityMeta =
                            EntityMetaRow(
                                entityTitle = rs.getString("entity_title")?.trim().orEmpty(),
                                entityYear = (rs.getObject("entity_year") as? Number)?.toInt()?.takeIf { it > 0 },
                                entityLiveServerId = rs.getString("entity_live_server_id")?.trim()?.takeIf(String::isNotEmpty),
                            ),
                    )
            }
            rows
        }

    private fun resolveAvailableCandidates(
        candidates: List<DeduplicatedZombieCandidate>,
        footprintsByEntity: Map<Long, List<SeerrLiveMediaFootprint>>,
        unwatchedCutoffMs: Long,
    ): List<ResolvedZombieCandidate> {
        val resolved = ArrayList<ResolvedZombieCandidate>(candidates.size)
        for (candidate in candidates) {
            val entityId = candidate.record.mediaEntityId ?: continue
            val footprints = footprintsByEntity[entityId].orEmpty()
            val selected = selectSeerrFootprintForRequest(candidate.toDescriptor(), footprints) ?: continue
            val effectiveAvailableAtMs = candidate.record.availableAtMs ?: selected.minAddedAtMs
            if (effectiveAvailableAtMs > unwatchedCutoffMs) continue
            val floorMs = minOf(candidate.record.requestedAtMs, effectiveAvailableAtMs)
            resolved +=
                ResolvedZombieCandidate(
                    candidate = candidate,
                    mediaEntityId = entityId,
                    footprint = selected,
                    effectiveAvailableAtMs = effectiveAvailableAtMs,
                    playWindowFloorMs = floorMs,
                )
        }
        return resolved
    }

    private fun JdbcTransaction.loadPlayCounts(
        candidates: List<ResolvedZombieCandidate>,
        dialect: SqlDialectOps,
    ): Map<String, Pair<Long, Long>> {
        val rootEntityIds = candidates.mapTo(LinkedHashSet()) { it.mediaEntityId }
        val childToRoot = loadSeerrChildEntityToRootMap(rootEntityIds)
        val rootToAllEntities = HashMap<Long, MutableSet<Long>>(rootEntityIds.size)
        for (rootId in rootEntityIds) {
            rootToAllEntities[rootId] = linkedSetOf(rootId)
        }
        for ((childId, rootId) in childToRoot) {
            rootToAllEntities.getOrPut(rootId) { linkedSetOf(rootId) } += childId
        }

        val accountIds = candidates.mapNotNullTo(LinkedHashSet()) { it.candidate.record.miruAccountId }
        val mediaUserIdsByAccount = loadSeerrLinkedMediaUserIdsByAccount(accountIds)
        val minFloorByRoot = HashMap<Long, Long>(rootEntityIds.size)
        for (c in candidates) {
            val prev = minFloorByRoot[c.mediaEntityId]
            minFloorByRoot[c.mediaEntityId] = if (prev == null) c.playWindowFloorMs else minOf(prev, c.playWindowFloorMs)
        }

        val allQueryEntityIds = rootToAllEntities.values.flatten().distinct()
        val statsByRootAndUser = loadGroupedPlayStats(allQueryEntityIds, childToRoot, minFloorByRoot, dialect)
        val exactCountCache = HashMap<Triple<Long, String, Long>, Long>()

        val result = HashMap<String, Pair<Long, Long>>(candidates.size)
        for (resolved in candidates) {
            val rootId = resolved.mediaEntityId
            val userStats = statsByRootAndUser[rootId].orEmpty()
            val req = resolved.candidate.record
            val requesterUserIds =
                resolveSeerrRequesterMediaUserIds(
                    miruUserId = req.miruUserId,
                    effectiveAccountId = req.miruAccountId,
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
                        floorMs = resolved.playWindowFloorMs,
                        bucket = bucket,
                        dialect = dialect,
                        exactCountCache = exactCountCache,
                    )
                totalPlays += countForWindow
                if (userId in requesterUserIds) {
                    requesterPlays += countForWindow
                }
            }
            result[req.id] = totalPlays to requesterPlays
        }
        return result
    }

    private fun JdbcTransaction.loadGroupedPlayStats(
        allQueryEntityIds: List<Long>,
        childToRoot: Map<Long, Long>,
        minFloorByRoot: Map<Long, Long>,
        dialect: SqlDialectOps,
    ): Map<Long, Map<String, ZombiePlayBucket>> {
        val result = HashMap<Long, MutableMap<String, ZombiePlayBucket>>()
        for (chunk in allQueryEntityIds.chunked(SEERR_QUERY_CHUNK_SIZE)) {
            val chunkMinFloor =
                chunk.minOfOrNull { entityId ->
                    val rootId = childToRoot[entityId] ?: entityId
                    minFloorByRoot[rootId] ?: 0L
                } ?: 0L
            buildSql(dialect) {
                append(
                    """
                    SELECT
                        hmd.media_entity_id,
                        ph.user_id,
                        COUNT(*) AS play_count,
                        MIN(ph.stopped_at_ms) AS min_stopped_at_ms,
                        MAX(ph.stopped_at_ms) AS max_stopped_at_ms
                    FROM history_media_dim hmd
                    JOIN playback_history ph ON ph.media_dim_id = hmd.id
                    WHERE
                    """.trimIndent() + " ",
                )
                inLongs("hmd.media_entity_id", chunk)
                append(" AND ph.stopped_at_ms >= ")
                param(chunkMinFloor)
                append(" GROUP BY hmd.media_entity_id, ph.user_id")
            }.forEachRow(this, dialect) { rs ->
                val rawEntityId = rs.getLong("media_entity_id")
                val rootId = childToRoot[rawEntityId] ?: rawEntityId
                val userId = rs.getString("user_id")
                val incoming =
                    ZombiePlayBucket(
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
                        ZombiePlayBucket(
                            playCount = existing.playCount + incoming.playCount,
                            minStoppedAtMs = minOf(existing.minStoppedAtMs, incoming.minStoppedAtMs),
                            maxStoppedAtMs = maxOf(existing.maxStoppedAtMs, incoming.maxStoppedAtMs),
                        )
                    }
            }
        }
        return result
    }

    private fun JdbcTransaction.resolveWindowPlayCount(
        rootId: Long,
        entityIds: Set<Long>,
        userId: String,
        floorMs: Long,
        bucket: ZombiePlayBucket,
        dialect: SqlDialectOps,
        exactCountCache: MutableMap<Triple<Long, String, Long>, Long>,
    ): Long =
        when {
            floorMs <= bucket.minStoppedAtMs -> bucket.playCount
            floorMs > bucket.maxStoppedAtMs -> 0L
            else ->
                exactCountCache.getOrPut(Triple(rootId, userId, floorMs)) {
                    countExactPlaysSince(entityIds, userId, floorMs, dialect)
                }
        }

    private fun JdbcTransaction.countExactPlaysSince(
        entityIds: Set<Long>,
        userId: String,
        floorMs: Long,
        dialect: SqlDialectOps,
    ): Long {
        if (entityIds.isEmpty()) return 0L
        var total = 0L
        for (chunk in entityIds.chunked(SEERR_QUERY_CHUNK_SIZE)) {
            total +=
                buildSql(dialect) {
                    append(
                        """
                        SELECT COUNT(*) AS play_count
                        FROM history_media_dim hmd
                        JOIN playback_history ph ON ph.media_dim_id = hmd.id
                        WHERE
                        """.trimIndent() + " ",
                    )
                    inLongs("hmd.media_entity_id", chunk)
                    append(" AND ph.user_id = ")
                    param(userId)
                    append(" AND ph.stopped_at_ms >= ")
                    param(floorMs)
                }.query(this, dialect) { rs ->
                    if (rs.next()) rs.getLong("play_count") else 0L
                }
        }
        return total
    }

    private fun filterMatchingZombies(
        candidates: List<ResolvedZombieCandidate>,
        playCountsById: Map<String, Pair<Long, Long>>,
        scope: ZombieRequestScope,
    ): List<ZombieRequestItemRecord> {
        val zombies = ArrayList<ZombieRequestItemRecord>()
        for (resolved in candidates) {
            val req = resolved.candidate.record
            val meta = resolved.candidate.entityMeta
            val (totalPlays, requesterPlays) = playCountsById[req.id] ?: (0L to 0L)
            val requesterMatched = req.miruUserId != null || req.miruAccountId != null
            val isZombie =
                when (scope) {
                    ZombieRequestScope.ANYONE -> totalPlays == 0L
                    ZombieRequestScope.REQUESTER -> totalPlays == 0L || (requesterMatched && requesterPlays == 0L)
                }
            if (!isZombie) continue

            val fp = resolved.footprint
            zombies +=
                ZombieRequestItemRecord(
                    requestId = req.legacyNumericRequestId(),
                    canonicalId = req.id,
                    sourceType = req.sourceType,
                    sourceInstanceId = req.sourceInstanceId,
                    externalRequestId = req.externalRequestId,
                    mediaEntityId = resolved.mediaEntityId,
                    mediaType = req.mediaType.toExternalMediaType(),
                    is4k = req.is4k,
                    tmdbId = req.tmdbId,
                    title = meta.entityTitle.ifBlank { req.title ?: fp.title ?: fp.ratingKey },
                    year = meta.entityYear ?: req.year ?: fp.year,
                    serverId = fp.serverId,
                    ratingKey = fp.ratingKey,
                    thumbPath = fp.thumbPath,
                    fileSizeBytes = fp.fileSizeBytes,
                    videoResolution = fp.videoResolution,
                    episodeCount = fp.episodeCount,
                    requesterKey =
                        canonicalMediaRequesterKey(
                            effectiveAccountId = req.miruAccountId,
                            miruUserId = req.miruUserId,
                            sourceType = req.sourceType,
                            externalRequesterId = req.externalRequesterId,
                        ),
                    requesterDisplayName = req.requesterDisplayName,
                    miruUserId = req.miruUserId,
                    miruAccountId = req.miruAccountId,
                    requesterMatched = requesterMatched,
                    requestedAtMs = req.requestedAtMs,
                    availableAtMs = resolved.effectiveAvailableAtMs,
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

    private data class EntityMetaRow(
        val entityTitle: String = "",
        val entityYear: Int? = null,
        val entityLiveServerId: String? = null,
    )

    private data class RawZombieRow(
        val record: MediaRequestCacheRecord,
        val entityMeta: EntityMetaRow,
    )

    private data class DeduplicatedZombieCandidate(
        val record: MediaRequestCacheRecord,
        val entityMeta: EntityMetaRow,
    ) {
        fun toDescriptor(): SeerrMediaRequestDescriptor =
            object : SeerrMediaRequestDescriptor {
                override val mediaType: ExternalMediaType = record.mediaType.toExternalMediaType()
                override val is4k: Boolean = record.is4k
                override val ratingKey: String? = record.ratingKey
                override val ratingKey4k: String? = record.ratingKey4k
                override val jellyfinMediaId: String? = record.jellyfinMediaId
                override val jellyfinMediaId4k: String? = record.jellyfinMediaId4k
                override val entityLiveServerId: String? = entityMeta.entityLiveServerId
            }
    }

    private data class ResolvedZombieCandidate(
        val candidate: DeduplicatedZombieCandidate,
        val mediaEntityId: Long,
        val footprint: SeerrLiveMediaFootprint,
        val effectiveAvailableAtMs: Long,
        val playWindowFloorMs: Long,
    )

    private data class ZombiePlayBucket(
        val playCount: Long,
        val minStoppedAtMs: Long,
        val maxStoppedAtMs: Long,
    )
}

internal fun ResultSet.toJoinedMediaRequestCacheRecord(): MediaRequestCacheRecord? {
    val mediaType = CanonicalRequestMediaType.parse(getString("media_type")) ?: return null
    return MediaRequestCacheRecord(
        id = getString("id"),
        sourceType = getString("source_type").trim().lowercase(Locale.ROOT),
        sourceInstanceId = getString("source_instance_id").trim(),
        serverId = getString("server_id")?.trim()?.takeIf(String::isNotEmpty),
        externalRequestId = getString("external_request_id").trim(),
        requestStatus = CanonicalRequestStatus.parse(getString("request_status")),
        mediaStatus = CanonicalMediaAvailabilityStatus.parse(getString("media_status")),
        is4k = getBoolean("is_4k"),
        mediaType = mediaType,
        title = getString("title")?.trim()?.takeIf(String::isNotEmpty),
        year = (getObject("year") as? Number)?.toInt()?.takeIf { it > 0 },
        seasons = MediaRequestJsonCodec.decodeSeasons(getString("seasons_json")),
        tmdbId = (getObject("tmdb_id") as? Number)?.toLong()?.takeIf { it > 0L },
        tvdbId = (getObject("tvdb_id") as? Number)?.toLong()?.takeIf { it > 0L },
        ratingKey = getString("rating_key")?.trim()?.takeIf(String::isNotEmpty),
        ratingKey4k = getString("rating_key_4k")?.trim()?.takeIf(String::isNotEmpty),
        jellyfinMediaId = getString("jellyfin_media_id")?.trim()?.takeIf(String::isNotEmpty),
        jellyfinMediaId4k = getString("jellyfin_media_id_4k")?.trim()?.takeIf(String::isNotEmpty),
        mediaEntityId = (getObject("media_entity_id") as? Number)?.toLong(),
        externalRequesterId = getString("external_requester_id")?.trim()?.takeIf(String::isNotEmpty),
        miruUserId = getString("miru_user_id")?.trim()?.takeIf(String::isNotEmpty),
        miruAccountId = getString("effective_account_id")?.trim()?.takeIf(String::isNotEmpty),
        requesterDisplayName = getString("requester_display_name")?.trim()?.takeIf(String::isNotEmpty),
        sourceOrigin = CanonicalRequestSourceOrigin.parse(getString("source_origin")),
        mirroredProviderHint = getString("mirrored_provider_hint")?.trim()?.takeIf(String::isNotEmpty),
        mirroredExternalId = getString("mirrored_external_id")?.trim()?.takeIf(String::isNotEmpty),
        detail = MediaRequestJsonCodec.decodeDetail(getString("detail_json")),
        requestedAtMs = getLong("requested_at_ms"),
        approvedAtMs = (getObject("approved_at_ms") as? Number)?.toLong(),
        availableAtMs = (getObject("available_at_ms") as? Number)?.toLong(),
        updatedAtMs = (getObject("updated_at_ms") as? Number)?.toLong(),
        syncedAtMs = getLong("synced_at_ms"),
    )
}
