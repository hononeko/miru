@file:Suppress("TooManyFunctions")

package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.foldTitleForGraph
import app.hononeko.miru.domain.normalizeShowTitle
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Types
import java.util.Locale

private const val GRAPH_CHUNK_SIZE = 500
private const val KEY_SEP = '\u001F'

internal data class MediaEntitySpec(
    val mediaType: String,
    val providerGuid: String?,
    val title: String,
    val normTitle: String,
    val parentTitle: String? = null,
    val normParentTitle: String? = null,
    val year: Int? = null,
    val parentEntityId: Long? = null,
    val thumbPath: String? = null,
    val externalGuids: List<String> = emptyList(),
) {
    val allGuids: List<String> =
        MediaProviderGuid.normalizeAll(
            buildList(externalGuids.size + 1) {
                if (providerGuid != null) add(providerGuid)
                addAll(externalGuids)
            },
        )

    val primaryGuid: String? = MediaProviderGuid.selectPrimary(allGuids)

    val fallbackCanonicalKey: String =
        buildFallbackCanonicalKey(
            mediaType = mediaType,
            normTitle = normTitle,
            normParentTitle = normParentTitle,
            year = year,
        )

    val preferredCanonicalKey: String =
        if (primaryGuid != null) {
            "guid:$mediaType:$primaryGuid"
        } else {
            fallbackCanonicalKey
        }
}

internal data class MediaEntityKeyUpsert(
    val serverId: String,
    val ratingKey: String,
    val entityId: Long,
    val mediaType: String,
    val isLive: Boolean,
    val thumbPath: String?,
    val lastSeenAtMs: Long,
)

internal data class MediaEntityRow(
    val id: Long,
    val mediaType: String,
    val providerGuid: String?,
    val title: String,
    val normTitle: String,
    val parentTitle: String?,
    val normParentTitle: String?,
    val year: Int?,
    val parentEntityId: Long?,
    val liveServerId: String?,
    val liveRatingKey: String?,
    val isAvailable: Boolean,
    val thumbPath: String?,
)

internal data class MediaEntityKeyRow(
    val serverId: String,
    val ratingKey: String,
    val entityId: Long,
    val mediaType: String,
    val isLive: Boolean,
    val thumbPath: String?,
)

internal fun isPostgresJdbc(conn: Connection): Boolean =
    conn.metaData.databaseProductName.contains("postgresql", ignoreCase = true)

internal fun buildFallbackCanonicalKey(
    mediaType: String,
    normTitle: String,
    normParentTitle: String?,
    year: Int?,
): String =
    when (mediaType) {
        "movie" -> "fb:m$KEY_SEP$normTitle$KEY_SEP${year ?: 0}"
        "show" -> "fb:s$KEY_SEP$normTitle"
        "track" -> "fb:t$KEY_SEP${normParentTitle.orEmpty()}$KEY_SEP$normTitle"
        "episode" -> "fb:e$KEY_SEP${normParentTitle.orEmpty()}$KEY_SEP$normTitle"
        else -> "fb:$mediaType$KEY_SEP${normParentTitle.orEmpty()}$KEY_SEP$normTitle$KEY_SEP${year ?: 0}"
    }

/**
 * Maintains the Canonical Media Graph (`media_entities` + `media_entity_keys`) during library sync,
 * item pruning, playback history writes, server deletion, and migration backfill.
 *
 * All operations execute directly on the active JDBC [Connection] so they participate atomically
 * in the caller's Exposed or Flyway transaction on both SQLite and PostgreSQL.
 */
object MediaGraphStore {
    fun syncFromCacheItems(
        conn: Connection,
        items: List<MediaItemCacheRecord>,
        nowMs: Long = System.currentTimeMillis(),
        hasGuidsTable: Boolean = true,
        hasSeerrRequestsTable: Boolean = true,
    ) {
        if (items.isEmpty()) return
        val isPostgres = isPostgresJdbc(conn)

        // Pass 1: resolve/upsert grandparent entities referenced by episodes (show) or tracks (artist).
        val grandparentSpecByIndex = LinkedHashMap<Int, MediaEntitySpec>()
        for ((idx, item) in items.withIndex()) {
            val type = item.mediaType.trim().lowercase(Locale.ROOT)
            val gpType =
                when (type) {
                    "episode" -> "show"
                    "track" -> "artist"
                    else -> null
                } ?: continue
            val gpKey = item.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() }
            val gpTitle = item.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() } ?: gpKey ?: continue
            val normGpTitle = foldTitleForGraph(gpTitle)
            if (normGpTitle.isEmpty()) continue
            grandparentSpecByIndex[idx] =
                MediaEntitySpec(
                    mediaType = gpType,
                    providerGuid = MediaProviderGuid.normalize(item.grandparentProviderGuid),
                    externalGuids = MediaProviderGuid.normalizeAll(item.grandparentExternalGuids),
                    title = gpTitle,
                    normTitle = normGpTitle,
                    thumbPath = item.thumbPath?.trim()?.takeIf { it.isNotEmpty() },
                )
        }
        val grandparentEntityIds =
            if (grandparentSpecByIndex.isNotEmpty()) {
                resolveOrCreateEntities(
                    conn = conn,
                    isPostgres = isPostgres,
                    specs = grandparentSpecByIndex.values.toList(),
                    nowMs = nowMs,
                    updateDisplayTitle = true,
                    hasGuidsTable = hasGuidsTable,
                    hasSeerrRequestsTable = hasSeerrRequestsTable,
                )
            } else {
                emptyMap()
            }

        // Pass 2: resolve/upsert primary entities for every cached item.
        val itemSpecs = ArrayList<Pair<Int, MediaEntitySpec>>(items.size)
        for ((idx, item) in items.withIndex()) {
            val parentEntityId = grandparentSpecByIndex[idx]?.let { grandparentEntityIds[it] }
            val spec = buildCacheItemEntitySpec(item, parentEntityId) ?: continue
            itemSpecs += idx to spec
        }
        val itemEntityIds =
            resolveOrCreateEntities(
                conn = conn,
                isPostgres = isPostgres,
                specs = itemSpecs.map { it.second },
                nowMs = nowMs,
                updateDisplayTitle = true,
                hasGuidsTable = hasGuidsTable,
                hasSeerrRequestsTable = hasSeerrRequestsTable,
            )

        // Pass 3: upsert live media_entity_keys for both items and episode/track grandparents (shows/artists).
        val keyUpserts = LinkedHashMap<Pair<String, String>, MediaEntityKeyUpsert>(items.size * 2)
        for ((idx, gpSpec) in grandparentSpecByIndex) {
            val item = items[idx]
            val gpKey = item.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val gpEntityId = grandparentEntityIds[gpSpec] ?: continue
            val pair = item.serverId to gpKey
            val incomingThumb = item.thumbPath?.trim()?.takeIf { it.isNotEmpty() }
            val existing = keyUpserts[pair]
            keyUpserts[pair] =
                MediaEntityKeyUpsert(
                    serverId = item.serverId,
                    ratingKey = gpKey,
                    entityId = gpEntityId,
                    mediaType = gpSpec.mediaType,
                    isLive = true,
                    thumbPath = incomingThumb ?: existing?.thumbPath,
                    lastSeenAtMs = maxOf(item.updatedAtMs, nowMs),
                )
        }
        for ((idx, spec) in itemSpecs) {
            val item = items[idx]
            val rk = item.ratingKey.trim()
            if (rk.isEmpty()) continue
            val entityId = itemEntityIds[spec] ?: continue
            val pair = item.serverId to rk
            val incomingThumb = item.thumbPath?.trim()?.takeIf { it.isNotEmpty() }
            val existing = keyUpserts[pair]
            keyUpserts[pair] =
                MediaEntityKeyUpsert(
                    serverId = item.serverId,
                    ratingKey = rk,
                    entityId = entityId,
                    mediaType = spec.mediaType,
                    isLive = true,
                    thumbPath = incomingThumb ?: existing?.thumbPath,
                    lastSeenAtMs = maxOf(item.updatedAtMs, nowMs),
                )
        }

        syncLiveEntityKeys(conn, isPostgres, keyUpserts, nowMs)
    }

    private fun syncLiveEntityKeys(
        conn: Connection,
        isPostgres: Boolean,
        keyUpserts: Map<Pair<String, String>, MediaEntityKeyUpsert>,
        nowMs: Long,
    ) {
        if (keyUpserts.isEmpty()) return
        val existingKeys = findExistingKeyStates(conn, keyUpserts.keys)
        val changedKeyUpserts = ArrayList<MediaEntityKeyUpsert>(keyUpserts.size)
        val affectedEntityIds = LinkedHashSet<Long>()
        for ((pair, row) in keyUpserts) {
            val existing = existingKeys[pair]
            val effectiveThumb = row.thumbPath ?: existing?.thumbPath
            val unchanged =
                existing != null &&
                    existing.entityId == row.entityId &&
                    existing.mediaType == row.mediaType &&
                    existing.isLive == row.isLive &&
                    existing.thumbPath == effectiveThumb
            if (!unchanged) {
                changedKeyUpserts += row
                affectedEntityIds += row.entityId
                if (existing != null && existing.entityId != row.entityId) {
                    affectedEntityIds += existing.entityId
                }
            }
        }
        if (changedKeyUpserts.isNotEmpty()) {
            upsertEntityKeys(conn, isPostgres, changedKeyUpserts, preserveLiveFlag = false)
        }
        if (affectedEntityIds.isNotEmpty()) {
            refreshEntitiesLiveState(conn, isPostgres, affectedEntityIds, nowMs)
        }
    }

    fun markPrunedKeysOffline(
        conn: Connection,
        serverId: String,
        deletedRatingKeys: Collection<String>,
        deletedGrandparentKeys: Collection<String>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (deletedRatingKeys.isEmpty() && deletedGrandparentKeys.isEmpty()) return
        val isPostgres = isPostgresJdbc(conn)
        val keysToMarkOffline = LinkedHashSet<String>(deletedRatingKeys.size + deletedGrandparentKeys.size)
        deletedRatingKeys.mapNotNullTo(keysToMarkOffline) { it.trim().takeIf(String::isNotEmpty) }

        val candidateGps = deletedGrandparentKeys.mapNotNullTo(LinkedHashSet()) { it.trim().takeIf(String::isNotEmpty) }
        if (candidateGps.isNotEmpty()) {
            val stillLiveGps = findStillLiveGrandparentKeysInCache(conn, serverId, candidateGps)
            for (gp in candidateGps) {
                if (gp !in stillLiveGps) {
                    keysToMarkOffline += gp
                }
            }
        }
        if (keysToMarkOffline.isEmpty()) return

        val affectedEntityIds = LinkedHashSet<Long>()
        val falseLiteral = if (isPostgres) "FALSE" else "0"
        for (chunk in keysToMarkOffline.chunked(GRAPH_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            conn
                .prepareStatement(
                    "SELECT DISTINCT entity_id FROM media_entity_keys WHERE server_id = ? AND rating_key IN ($placeholders)",
                ).use { stmt ->
                    stmt.setString(1, serverId)
                    chunk.forEachIndexed { i, rk -> stmt.setString(i + 2, rk) }
                    stmt.executeQuery().use { rs ->
                        while (rs.next()) affectedEntityIds += rs.getLong(1)
                    }
                }
            conn
                .prepareStatement(
                    "UPDATE media_entity_keys SET is_live = $falseLiteral " +
                        "WHERE server_id = ? AND rating_key IN ($placeholders)",
                ).use { stmt ->
                    stmt.setString(1, serverId)
                    chunk.forEachIndexed { i, rk -> stmt.setString(i + 2, rk) }
                    stmt.executeUpdate()
                }
        }
        if (affectedEntityIds.isNotEmpty()) {
            refreshEntitiesLiveState(conn, isPostgres, affectedEntityIds, nowMs)
        }
    }

    /**
     * Resolves canonical `media_entities.id` for each [HistoryMediaDimKey] (movie -> movie entity,
     * episode -> show entity, track -> track entity, other -> item entity), registers historical
     * `(server_id, rating_key)` links in `media_entity_keys` without clobbering `is_live = true`,
     * and returns a map of `fingerprint -> mediaEntityId`.
     */
    fun resolveEntitiesForHistoryMedia(
        conn: Connection,
        items: List<HistoryMediaEntityInput>,
        nowMs: Long = System.currentTimeMillis(),
        hasGuidsTable: Boolean = true,
        hasSeerrRequestsTable: Boolean = true,
    ): Map<String, Long> {
        if (items.isEmpty()) return emptyMap()
        val isPostgres = isPostgresJdbc(conn)
        val specByFingerprint = LinkedHashMap<String, MediaEntitySpec>(items.size)
        for (item in items) {
            if (item.fingerprint in specByFingerprint) continue
            val spec = buildHistoryMediaEntitySpec(item) ?: continue
            specByFingerprint[item.fingerprint] = spec
        }
        if (specByFingerprint.isEmpty()) return emptyMap()

        val entityIdsBySpec =
            resolveOrCreateEntities(
                conn = conn,
                isPostgres = isPostgres,
                specs = specByFingerprint.values.toList(),
                nowMs = nowMs,
                hasGuidsTable = hasGuidsTable,
                hasSeerrRequestsTable = hasSeerrRequestsTable,
            )
        val result = HashMap<String, Long>(specByFingerprint.size)
        val keyUpserts = LinkedHashMap<Pair<String, String>, MediaEntityKeyUpsert>(items.size)

        for (item in items) {
            val spec = specByFingerprint[item.fingerprint] ?: continue
            val entityId = entityIdsBySpec[spec] ?: continue
            result[item.fingerprint] = entityId

            val rk = item.ratingKey.trim()
            if (rk.isNotEmpty()) {
                val pair = item.serverId to rk
                val incomingThumb = item.thumbPath?.trim()?.takeIf { it.isNotEmpty() }
                val existing = keyUpserts[pair]
                keyUpserts[pair] =
                    MediaEntityKeyUpsert(
                        serverId = item.serverId,
                        ratingKey = rk,
                        entityId = entityId,
                        mediaType = item.mediaType.trim().lowercase(Locale.ROOT),
                        isLive = false,
                        thumbPath = incomingThumb ?: existing?.thumbPath,
                        lastSeenAtMs = nowMs,
                    )
            }
        }

        if (keyUpserts.isNotEmpty()) {
            // Only insert keys that do not already exist (never overwrite a live episode/item mapping from library sync).
            insertEntityKeysIfAbsent(conn, isPostgres, keyUpserts.values.toList())
        }
        return result
    }

    fun findEntityIdsByLiveServer(
        conn: Connection,
        serverId: String,
    ): Set<Long> {
        val ids = LinkedHashSet<Long>()
        conn
            .prepareStatement("SELECT id FROM media_entities WHERE live_server_id = ?")
            .use { stmt ->
                stmt.setString(1, serverId)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) ids += rs.getLong(1)
                }
            }
        return ids
    }

    private data class ExistingEntityLiveState(
        val liveServerId: String?,
        val liveRatingKey: String?,
        val isAvailable: Boolean,
        val thumbPath: String?,
    )

    fun refreshEntitiesLiveState(
        conn: Connection,
        isPostgres: Boolean,
        entityIds: Collection<Long>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val uniqueIds = entityIds.distinct()
        if (uniqueIds.isEmpty()) return
        val primaryLiveByEntity = HashMap<Long, Triple<String, String, String?>>(uniqueIds.size)
        val currentLiveByEntity = HashMap<Long, ExistingEntityLiveState>(uniqueIds.size)
        for (chunk in uniqueIds.chunked(GRAPH_CHUNK_SIZE)) {
            loadPrimaryLiveKeysChunk(conn, isPostgres, chunk, primaryLiveByEntity)
            loadCurrentEntitiesLiveStateChunk(conn, chunk, currentLiveByEntity)
        }

        val changedIds =
            uniqueIds.filter { eid ->
                val current = currentLiveByEntity[eid] ?: return@filter true
                val live = primaryLiveByEntity[eid]
                val targetServerId = live?.first
                val targetRatingKey = live?.second
                val targetAvailable = live != null
                val targetThumb = live?.third ?: current.thumbPath
                current.liveServerId != targetServerId ||
                    current.liveRatingKey != targetRatingKey ||
                    current.isAvailable != targetAvailable ||
                    current.thumbPath != targetThumb
            }
        if (changedIds.isEmpty()) return

        val updateSql =
            "UPDATE media_entities SET live_server_id = ?, live_rating_key = ?, is_available = ?, " +
                "thumb_path = COALESCE(?, thumb_path), last_synced_at_ms = ? WHERE id = ?"
        conn.prepareStatement(updateSql).use { stmt ->
            for (eid in changedIds) {
                val live = primaryLiveByEntity[eid]
                if (live != null) {
                    stmt.setString(1, live.first)
                    stmt.setString(2, live.second)
                    stmt.setBoolean(3, true)
                    stmt.setNullableString(4, live.third)
                } else {
                    stmt.setNull(1, Types.VARCHAR)
                    stmt.setNull(2, Types.VARCHAR)
                    stmt.setBoolean(3, false)
                    stmt.setNull(4, Types.VARCHAR)
                }
                stmt.setLong(5, nowMs)
                stmt.setLong(6, eid)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }

    private fun loadCurrentEntitiesLiveStateChunk(
        conn: Connection,
        chunk: List<Long>,
        currentLiveByEntity: MutableMap<Long, ExistingEntityLiveState>,
    ) {
        val placeholders = chunk.joinToString(",") { "?" }
        val sql =
            "SELECT id, live_server_id, live_rating_key, is_available, thumb_path " +
                "FROM media_entities WHERE id IN ($placeholders)"
        conn.prepareStatement(sql).use { stmt ->
            chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    currentLiveByEntity[rs.getLong(1)] =
                        ExistingEntityLiveState(
                            liveServerId = rs.getString(2),
                            liveRatingKey = rs.getString(3),
                            isAvailable = rs.getBoolean(4),
                            thumbPath = rs.getString(5),
                        )
                }
            }
        }
    }

    private fun loadPrimaryLiveKeysChunk(
        conn: Connection,
        isPostgres: Boolean,
        chunk: List<Long>,
        primaryLiveByEntity: MutableMap<Long, Triple<String, String, String?>>,
    ) {
        val trueLiteral = if (isPostgres) "TRUE" else "1"
        val placeholders = chunk.joinToString(",") { "?" }
        val sql =
            "SELECT entity_id, server_id, rating_key, thumb_path FROM media_entity_keys " +
                "WHERE entity_id IN ($placeholders) AND is_live = $trueLiteral " +
                "ORDER BY entity_id ASC, server_id ASC, rating_key ASC"
        conn.prepareStatement(sql).use { stmt ->
            chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val eid = rs.getLong(1)
                    val sid = rs.getString(2)
                    val rk = rs.getString(3)
                    val thumb = rs.getString(4)?.trim()?.takeIf { it.isNotEmpty() }
                    val existing = primaryLiveByEntity[eid]
                    if (existing == null) {
                        primaryLiveByEntity[eid] = Triple(sid, rk, thumb)
                    } else if (existing.third == null && thumb != null) {
                        primaryLiveByEntity[eid] = existing.copy(third = thumb)
                    }
                }
            }
        }
    }

    @Suppress("LongParameterList")
    internal fun resolveOrCreateEntities(
        conn: Connection,
        isPostgres: Boolean,
        specs: List<MediaEntitySpec>,
        nowMs: Long,
        updateDisplayTitle: Boolean = false,
        hasGuidsTable: Boolean = true,
        hasSeerrRequestsTable: Boolean = true,
    ): Map<MediaEntitySpec, Long> {
        if (specs.isEmpty()) return emptyMap()
        val uniqueSpecs = specs.distinct()
        val resolved = HashMap<MediaEntitySpec, Long>(uniqueSpecs.size)
        val unresolved = LinkedHashSet(uniqueSpecs)
        val guidsToPersist = ArrayList<Triple<String, String, Long>>()
        val claimedPrimaryGuids = HashSet<Pair<String, String>>()
        val assignedGuidToId = HashMap<Pair<String, String>, Long>()

        resolveByAnyProviderGuid(
            conn = conn,
            isPostgres = isPostgres,
            hasGuidsTable = hasGuidsTable,
            hasSeerrRequestsTable = hasSeerrRequestsTable,
            unresolved = unresolved,
            resolved = resolved,
            guidsToPersist = guidsToPersist,
            assignedGuidToId = assignedGuidToId,
            updateDisplayTitle = updateDisplayTitle,
            nowMs = nowMs,
        )
        if (unresolved.isNotEmpty()) {
            drainAssignedGuidMatches(unresolved, resolved, guidsToPersist, assignedGuidToId)
        }
        if (unresolved.isNotEmpty()) {
            resolveByFallbackCanonicalKey(
                conn = conn,
                hasGuidsTable = hasGuidsTable,
                unresolved = unresolved,
                resolved = resolved,
                guidsToPersist = guidsToPersist,
                claimedPrimaryGuids = claimedPrimaryGuids,
                assignedGuidToId = assignedGuidToId,
                nowMs = nowMs,
            )
            drainAssignedGuidMatches(unresolved, resolved, guidsToPersist, assignedGuidToId)
        }
        if (unresolved.isNotEmpty()) {
            resolveByNormalizedTuple(
                conn = conn,
                hasGuidsTable = hasGuidsTable,
                unresolved = unresolved,
                resolved = resolved,
                guidsToPersist = guidsToPersist,
                claimedPrimaryGuids = claimedPrimaryGuids,
                assignedGuidToId = assignedGuidToId,
                nowMs = nowMs,
            )
            drainAssignedGuidMatches(unresolved, resolved, guidsToPersist, assignedGuidToId)
        }
        if (unresolved.isNotEmpty()) {
            collapseAndInsertRemainingEntities(
                conn = conn,
                isPostgres = isPostgres,
                hasGuidsTable = hasGuidsTable,
                toInsert = unresolved.toList(),
                resolved = resolved,
                guidsToPersist = guidsToPersist,
                nowMs = nowMs,
            )
        }
        if (hasGuidsTable && guidsToPersist.isNotEmpty()) {
            insertEntityGuids(conn, isPostgres, guidsToPersist)
        }
        return resolved
    }

    @Suppress("LongParameterList")
    private fun resolveByAnyProviderGuid(
        conn: Connection,
        isPostgres: Boolean,
        hasGuidsTable: Boolean,
        hasSeerrRequestsTable: Boolean,
        unresolved: MutableSet<MediaEntitySpec>,
        resolved: MutableMap<MediaEntitySpec, Long>,
        guidsToPersist: MutableList<Triple<String, String, Long>>,
        assignedGuidToId: MutableMap<Pair<String, String>, Long>,
        updateDisplayTitle: Boolean,
        nowMs: Long,
    ) {
        val guidSpecs = unresolved.filter { it.allGuids.isNotEmpty() }
        if (guidSpecs.isEmpty()) return
        val fetched = fetchEntityIdsByTypeAndAllGuids(conn, hasGuidsTable, guidSpecs)
        val foundByGuid = fetched.entityIdByTypeGuid
        if (foundByGuid.isEmpty()) return

        val uf = EntityUnionFind()
        val matched = ArrayList<Pair<MediaEntitySpec, Long>>()
        for (spec in guidSpecs) {
            val matchedIds =
                spec.allGuids
                    .mapNotNullTo(LinkedHashSet(spec.allGuids.size)) { foundByGuid[spec.mediaType to it] }
            if (matchedIds.isEmpty()) continue
            val canonical = matchedIds.reduce { acc, next -> uf.union(acc, next) }
            matched += spec to canonical
        }
        if (matched.isEmpty()) return

        val mergeMap = uf.toMergeMap()
        if (mergeMap.isNotEmpty()) {
            mergeDuplicateEntities(
                conn = conn,
                isPostgres = isPostgres,
                hasGuidsTable = hasGuidsTable,
                rawMergeMap = mergeMap,
                nowMs = nowMs,
                hasSeerrRequestsTable = hasSeerrRequestsTable,
            )
        }

        val updates = ArrayList<Pair<Long, MediaEntitySpec>>(matched.size)
        for ((spec, rawId) in matched) {
            val id = uf.find(rawId)
            resolved[spec] = id
            unresolved.remove(spec)
            updates += id to spec
            for (g in spec.allGuids) {
                val typeGuid = spec.mediaType to g
                assignedGuidToId.putIfAbsent(typeGuid, id)
                if (typeGuid !in fetched.presentInGuidsTable) {
                    guidsToPersist += Triple(spec.mediaType, g, id)
                }
            }
        }
        enrichExistingEntities(
            conn = conn,
            updates = updates,
            setProviderGuid = false,
            updateDisplayTitle = updateDisplayTitle,
            nowMs = nowMs,
        )
    }

    @Suppress("LongParameterList")
    private fun resolveByFallbackCanonicalKey(
        conn: Connection,
        hasGuidsTable: Boolean,
        unresolved: MutableSet<MediaEntitySpec>,
        resolved: MutableMap<MediaEntitySpec, Long>,
        guidsToPersist: MutableList<Triple<String, String, Long>>,
        claimedPrimaryGuids: MutableSet<Pair<String, String>>,
        assignedGuidToId: MutableMap<Pair<String, String>, Long>,
        nowMs: Long,
    ) {
        val foundByFb = fetchEntityInfoByCanonicalKeys(conn, unresolved.map { it.fallbackCanonicalKey })
        if (foundByFb.isEmpty()) return
        val existingGuidsByEntity =
            fetchEntityGuidsByEntityIds(conn, hasGuidsTable, foundByFb.values.map { it.first }).toMutableMap()
        val enrichments = ArrayList<Pair<Long, MediaEntitySpec>>()
        val iter = unresolved.iterator()
        while (iter.hasNext()) {
            val spec = iter.next()
            val alreadyAssigned =
                spec.allGuids.firstNotNullOfOrNull { g -> assignedGuidToId[spec.mediaType to g] }
            if (alreadyAssigned != null) {
                resolved[spec] = alreadyAssigned
                iter.remove()
                for (g in spec.allGuids) {
                    assignedGuidToId.putIfAbsent(spec.mediaType to g, alreadyAssigned)
                    guidsToPersist += Triple(spec.mediaType, g, alreadyAssigned)
                }
                continue
            }
            val existing = foundByFb[spec.fallbackCanonicalKey] ?: continue
            val entityId = existing.first
            val knownGuids = existingGuidsByEntity.getOrPut(entityId) { LinkedHashSet() }
            existing.second?.let { MediaProviderGuid.normalize(it)?.let { norm -> knownGuids += norm } }
            if (!guidsConflict(knownGuids, spec.allGuids)) {
                resolved[spec] = entityId
                iter.remove()
                knownGuids.addAll(spec.allGuids)
                for (g in spec.allGuids) {
                    assignedGuidToId.putIfAbsent(spec.mediaType to g, entityId)
                    guidsToPersist += Triple(spec.mediaType, g, entityId)
                }
                val primaryToSet =
                    if (
                        existing.second == null &&
                        spec.primaryGuid != null &&
                        claimedPrimaryGuids.add(spec.mediaType to spec.primaryGuid)
                    ) {
                        spec.primaryGuid
                    } else {
                        null
                    }
                enrichments += entityId to spec.copy(providerGuid = primaryToSet)
            }
        }
        enrichExistingEntities(conn, enrichments, setProviderGuid = true, nowMs = nowMs)
    }

    @Suppress("LongParameterList")
    private fun resolveByNormalizedTuple(
        conn: Connection,
        hasGuidsTable: Boolean,
        unresolved: MutableSet<MediaEntitySpec>,
        resolved: MutableMap<MediaEntitySpec, Long>,
        guidsToPersist: MutableList<Triple<String, String, Long>>,
        claimedPrimaryGuids: MutableSet<Pair<String, String>>,
        assignedGuidToId: MutableMap<Pair<String, String>, Long>,
        nowMs: Long,
    ) {
        val candidates = fetchNormalizedTupleCandidates(conn, unresolved.toList())
        if (candidates.allEntityIds.isEmpty()) return
        val knownGuidsByEntity =
            fetchEntityGuidsByEntityIds(conn, hasGuidsTable, candidates.allEntityIds).toMutableMap()
        val enrichments = ArrayList<Pair<Long, MediaEntitySpec>>()
        val iter = unresolved.iterator()
        while (iter.hasNext()) {
            val spec = iter.next()
            val alreadyAssigned =
                spec.allGuids.firstNotNullOfOrNull { g -> assignedGuidToId[spec.mediaType to g] }
            if (alreadyAssigned != null) {
                resolved[spec] = alreadyAssigned
                iter.remove()
                for (g in spec.allGuids) {
                    assignedGuidToId.putIfAbsent(spec.mediaType to g, alreadyAssigned)
                    guidsToPersist += Triple(spec.mediaType, g, alreadyAssigned)
                }
                continue
            }
            val candidateIds = LinkedHashSet<Long>()
            candidates.byFallbackKey[spec.fallbackCanonicalKey]?.let { candidateIds.addAll(it) }
            if (spec.mediaType == "episode" && spec.parentEntityId != null) {
                candidates.byEpisodeParent[spec.parentEntityId to spec.normTitle]?.let { candidateIds.addAll(it) }
            }
            if (candidateIds.isEmpty()) continue

            val nonConflicting =
                candidateIds.filter { cid ->
                    val known = knownGuidsByEntity[cid].orEmpty()
                    !guidsConflict(known, spec.allGuids)
                }
            if (nonConflicting.size != 1) continue

            val matchedId = nonConflicting[0]
            resolved[spec] = matchedId
            iter.remove()
            val known = knownGuidsByEntity.getOrPut(matchedId) { LinkedHashSet() }
            known.addAll(spec.allGuids)
            for (g in spec.allGuids) {
                assignedGuidToId.putIfAbsent(spec.mediaType to g, matchedId)
                guidsToPersist += Triple(spec.mediaType, g, matchedId)
            }
            val hadPrimary = candidates.hasPrimaryGuid[matchedId] == true
            val primaryToSet =
                if (
                    !hadPrimary &&
                    spec.primaryGuid != null &&
                    claimedPrimaryGuids.add(spec.mediaType to spec.primaryGuid)
                ) {
                    spec.primaryGuid
                } else {
                    null
                }
            enrichments += matchedId to spec.copy(providerGuid = primaryToSet)
        }
        enrichExistingEntities(conn, enrichments, setProviderGuid = true, nowMs = nowMs)
    }

    private fun drainAssignedGuidMatches(
        unresolved: MutableSet<MediaEntitySpec>,
        resolved: MutableMap<MediaEntitySpec, Long>,
        guidsToPersist: MutableList<Triple<String, String, Long>>,
        assignedGuidToId: MutableMap<Pair<String, String>, Long>,
    ) {
        if (unresolved.isEmpty() || assignedGuidToId.isEmpty()) return
        var progressed = true
        while (progressed && unresolved.isNotEmpty()) {
            progressed = false
            val iter = unresolved.iterator()
            while (iter.hasNext()) {
                val spec = iter.next()
                val matchedId =
                    spec.allGuids.firstNotNullOfOrNull { g -> assignedGuidToId[spec.mediaType to g] }
                        ?: continue
                resolved[spec] = matchedId
                iter.remove()
                progressed = true
                for (g in spec.allGuids) {
                    assignedGuidToId.putIfAbsent(spec.mediaType to g, matchedId)
                    guidsToPersist += Triple(spec.mediaType, g, matchedId)
                }
            }
        }
    }

    private class PendingEntityCluster(
        val specs: MutableList<MediaEntitySpec>,
        val guids: MutableSet<String>,
    ) {
        fun buildRepresentative(): MediaEntitySpec {
            val primary = MediaProviderGuid.selectPrimary(guids)
            val best =
                if (primary != null) {
                    specs.firstOrNull { primary in it.allGuids } ?: specs.first()
                } else {
                    specs.first()
                }
            val thumb = best.thumbPath ?: specs.firstNotNullOfOrNull { it.thumbPath }
            val parentId = best.parentEntityId ?: specs.firstNotNullOfOrNull { it.parentEntityId }
            val year = best.year ?: specs.firstNotNullOfOrNull { it.year }
            return best.copy(
                providerGuid = primary,
                externalGuids = guids.toList(),
                parentEntityId = parentId,
                thumbPath = thumb,
                year = year,
            )
        }
    }

    private fun collapseBatchSpecs(toInsert: List<MediaEntitySpec>): List<PendingEntityCluster> {
        val clusters = ArrayList<PendingEntityCluster>(toInsert.size)
        val byGuid = HashMap<Pair<String, String>, PendingEntityCluster>()
        val byFbKey = HashMap<String, MutableList<PendingEntityCluster>>()
        val byEpParent = HashMap<Pair<Long, String>, MutableList<PendingEntityCluster>>()

        for (spec in toInsert) {
            val target = findTargetCluster(spec, byGuid, byFbKey, byEpParent)
            val cluster =
                if (target != null) {
                    target.specs += spec
                    target.guids.addAll(spec.allGuids)
                    target
                } else {
                    PendingEntityCluster(mutableListOf(spec), LinkedHashSet(spec.allGuids)).also { clusters += it }
                }
            registerCluster(spec, cluster, byGuid, byFbKey, byEpParent)
        }
        return clusters
    }

    private fun findTargetCluster(
        spec: MediaEntitySpec,
        byGuid: Map<Pair<String, String>, PendingEntityCluster>,
        byFbKey: Map<String, List<PendingEntityCluster>>,
        byEpParent: Map<Pair<Long, String>, List<PendingEntityCluster>>,
    ): PendingEntityCluster? {
        val guidMatch = spec.allGuids.firstNotNullOfOrNull { byGuid[spec.mediaType to it] }
        if (guidMatch != null) return guidMatch
        val candidates = LinkedHashSet<PendingEntityCluster>()
        byFbKey[spec.fallbackCanonicalKey]?.let { candidates.addAll(it) }
        if (spec.mediaType == "episode" && spec.parentEntityId != null) {
            byEpParent[spec.parentEntityId to spec.normTitle]?.let { candidates.addAll(it) }
        }
        return candidates.firstOrNull { !guidsConflict(it.guids, spec.allGuids) }
    }

    private fun registerCluster(
        spec: MediaEntitySpec,
        cluster: PendingEntityCluster,
        byGuid: MutableMap<Pair<String, String>, PendingEntityCluster>,
        byFbKey: MutableMap<String, MutableList<PendingEntityCluster>>,
        byEpParent: MutableMap<Pair<Long, String>, MutableList<PendingEntityCluster>>,
    ) {
        for (g in spec.allGuids) byGuid[spec.mediaType to g] = cluster
        val fbList = byFbKey.getOrPut(spec.fallbackCanonicalKey) { ArrayList(1) }
        if (cluster !in fbList) fbList += cluster
        if (spec.mediaType == "episode" && spec.parentEntityId != null) {
            val epList = byEpParent.getOrPut(spec.parentEntityId to spec.normTitle) { ArrayList(1) }
            if (cluster !in epList) epList += cluster
        }
    }

    @Suppress("LongParameterList")
    private fun collapseAndInsertRemainingEntities(
        conn: Connection,
        isPostgres: Boolean,
        hasGuidsTable: Boolean,
        toInsert: List<MediaEntitySpec>,
        resolved: MutableMap<MediaEntitySpec, Long>,
        guidsToPersist: MutableList<Triple<String, String, Long>>,
        nowMs: Long,
    ) {
        val clusters = collapseBatchSpecs(toInsert)
        val reps = clusters.map { it.buildRepresentative() }

        val insertSql =
            if (isPostgres) {
                "INSERT INTO media_entities " +
                    "(media_type, provider_guid, canonical_key, title, norm_title, parent_title, norm_parent_title, " +
                    "year, parent_entity_id, is_available, thumb_path, last_synced_at_ms) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE, ?, ?) ON CONFLICT DO NOTHING"
            } else {
                "INSERT OR IGNORE INTO media_entities " +
                    "(media_type, provider_guid, canonical_key, title, norm_title, parent_title, norm_parent_title, " +
                    "year, parent_entity_id, is_available, thumb_path, last_synced_at_ms) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)"
            }
        conn.prepareStatement(insertSql).use { stmt ->
            for (rep in reps) {
                stmt.setString(1, rep.mediaType)
                stmt.setNullableString(2, rep.primaryGuid)
                stmt.setString(3, rep.preferredCanonicalKey)
                stmt.setString(4, rep.title)
                stmt.setString(5, rep.normTitle)
                stmt.setNullableString(6, rep.parentTitle)
                stmt.setNullableString(7, rep.normParentTitle)
                stmt.setNullableInt(8, rep.year)
                stmt.setNullableLong(9, rep.parentEntityId)
                stmt.setNullableString(10, rep.thumbPath)
                stmt.setLong(11, nowMs)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }

        val fetchedByKey = fetchEntityInfoByCanonicalKeys(conn, reps.map { it.preferredCanonicalKey })
        val stillMissing = ArrayList<Pair<PendingEntityCluster, MediaEntitySpec>>()
        for ((cluster, rep) in clusters.zip(reps)) {
            val found = fetchedByKey[rep.preferredCanonicalKey]
            if (found != null) {
                assignClusterResolution(cluster, rep, found.first, resolved, guidsToPersist)
            } else if (rep.allGuids.isNotEmpty()) {
                stillMissing += cluster to rep
            }
        }
        if (stillMissing.isNotEmpty()) {
            val foundByGuid = fetchEntityIdsByTypeAndAllGuids(conn, hasGuidsTable, stillMissing.map { it.second }).entityIdByTypeGuid
            for ((cluster, rep) in stillMissing) {
                val id = rep.allGuids.firstNotNullOfOrNull { foundByGuid[rep.mediaType to it] } ?: continue
                assignClusterResolution(cluster, rep, id, resolved, guidsToPersist)
            }
        }
    }

    private fun assignClusterResolution(
        cluster: PendingEntityCluster,
        rep: MediaEntitySpec,
        entityId: Long,
        resolved: MutableMap<MediaEntitySpec, Long>,
        guidsToPersist: MutableList<Triple<String, String, Long>>,
    ) {
        for (spec in cluster.specs) {
            resolved[spec] = entityId
        }
        for (g in rep.allGuids) {
            guidsToPersist += Triple(rep.mediaType, g, entityId)
        }
    }

    private fun buildCacheItemEntitySpec(
        item: MediaItemCacheRecord,
        parentShowEntityId: Long?,
    ): MediaEntitySpec? {
        val type = item.mediaType.trim().lowercase(Locale.ROOT)
        val rawTitle = item.title.trim()
        val normTitle = foldTitleForGraph(rawTitle)
        if (normTitle.isEmpty()) return null
        val guid = MediaProviderGuid.normalize(item.providerGuid)
        val extGuids = MediaProviderGuid.normalizeAll(item.externalGuids)
        val thumb = item.thumbPath?.trim()?.takeIf { it.isNotEmpty() }
        return when (type) {
            "movie" ->
                MediaEntitySpec(
                    mediaType = "movie",
                    providerGuid = guid,
                    externalGuids = extGuids,
                    title = rawTitle,
                    normTitle = normTitle,
                    year = item.year?.takeIf { it > 0 },
                    thumbPath = thumb,
                )
            "show" ->
                MediaEntitySpec(
                    mediaType = "show",
                    providerGuid = guid,
                    externalGuids = extGuids,
                    title = rawTitle,
                    normTitle = normTitle,
                    thumbPath = thumb,
                )
            "episode" -> {
                val gpTitle = item.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() }
                MediaEntitySpec(
                    mediaType = "episode",
                    providerGuid = guid,
                    externalGuids = extGuids,
                    title = rawTitle,
                    normTitle = normTitle,
                    parentTitle = gpTitle,
                    normParentTitle = gpTitle?.let(::foldTitleForGraph)?.takeIf { it.isNotEmpty() },
                    parentEntityId = parentShowEntityId,
                    thumbPath = thumb,
                )
            }
            "track" -> {
                val artist = item.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() }
                MediaEntitySpec(
                    mediaType = "track",
                    providerGuid = guid,
                    externalGuids = extGuids,
                    title = rawTitle,
                    normTitle = normTitle,
                    parentTitle = artist,
                    normParentTitle = artist?.let(::foldTitleForGraph)?.takeIf { it.isNotEmpty() },
                    parentEntityId = parentShowEntityId,
                    thumbPath = thumb,
                )
            }
            else ->
                MediaEntitySpec(
                    mediaType = type,
                    providerGuid = guid,
                    externalGuids = extGuids,
                    title = rawTitle,
                    normTitle = normTitle,
                    parentTitle = item.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() },
                    normParentTitle = item.grandparentTitle?.let(::foldTitleForGraph)?.takeIf { it.isNotEmpty() },
                    year = item.year?.takeIf { it > 0 },
                    thumbPath = thumb,
                )
        }
    }

    private fun buildHistoryMediaEntitySpec(item: HistoryMediaEntityInput): MediaEntitySpec? {
        val type = item.mediaType.trim().lowercase(Locale.ROOT)
        if (!MediaPlaybackSemantics.tracksCanonicalMediaEntity(type)) return null
        val thumb = item.thumbPath?.trim()?.takeIf { it.isNotEmpty() }
        return when (type) {
            "movie" -> {
                val rawTitle = item.title.trim()
                val normTitle = foldTitleForGraph(rawTitle)
                if (normTitle.isEmpty()) return null
                MediaEntitySpec(
                    mediaType = "movie",
                    providerGuid = MediaProviderGuid.normalize(item.providerGuid),
                    title = rawTitle,
                    normTitle = normTitle,
                    year = item.year?.takeIf { it > 0 },
                    thumbPath = thumb,
                )
            }
            "episode" -> {
                val showTitle = normalizeShowTitle(item.grandparentTitle, item.title)
                val normTitle = foldTitleForGraph(showTitle)
                if (normTitle.isEmpty()) return null
                MediaEntitySpec(
                    mediaType = "show",
                    providerGuid = MediaProviderGuid.normalize(item.grandparentProviderGuid),
                    title = showTitle,
                    normTitle = normTitle,
                    thumbPath = thumb,
                )
            }
            "track" -> {
                val rawTitle = item.title.trim()
                val normTitle = foldTitleForGraph(rawTitle)
                if (normTitle.isEmpty()) return null
                val artist = item.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() }
                MediaEntitySpec(
                    mediaType = "track",
                    providerGuid = MediaProviderGuid.normalize(item.providerGuid),
                    title = rawTitle,
                    normTitle = normTitle,
                    parentTitle = artist,
                    normParentTitle = artist?.let(::foldTitleForGraph)?.takeIf { it.isNotEmpty() },
                    thumbPath = thumb,
                )
            }
            else -> {
                val rawTitle = item.title.trim()
                val normTitle = foldTitleForGraph(rawTitle)
                if (normTitle.isEmpty()) return null
                MediaEntitySpec(
                    mediaType = type,
                    providerGuid = MediaProviderGuid.normalize(item.providerGuid),
                    title = rawTitle,
                    normTitle = normTitle,
                    parentTitle = item.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() },
                    normParentTitle = item.grandparentTitle?.let(::foldTitleForGraph)?.takeIf { it.isNotEmpty() },
                    year = item.year?.takeIf { it > 0 },
                    thumbPath = thumb,
                )
            }
        }
    }

    private class FetchedGuidIndex(
        val entityIdByTypeGuid: Map<Pair<String, String>, Long>,
        val presentInGuidsTable: Set<Pair<String, String>>,
    )

    private fun fetchEntityIdsByTypeAndAllGuids(
        conn: Connection,
        hasGuidsTable: Boolean,
        specs: List<MediaEntitySpec>,
    ): FetchedGuidIndex {
        val result = HashMap<Pair<String, String>, Long>(specs.size * 2)
        val presentInGuidsTable = HashSet<Pair<String, String>>(specs.size * 2)
        val byType = HashMap<String, MutableSet<String>>()
        for (spec in specs) {
            if (spec.allGuids.isEmpty()) continue
            byType.getOrPut(spec.mediaType) { LinkedHashSet() }.addAll(spec.allGuids)
        }
        for ((type, guids) in byType) {
            for (chunk in guids.chunked(GRAPH_CHUNK_SIZE)) {
                fetchEntityIdsByTypeAndGuidChunk(conn, hasGuidsTable, type, chunk, result, presentInGuidsTable)
            }
        }
        return FetchedGuidIndex(result, presentInGuidsTable)
    }

    @Suppress("LongParameterList")
    private fun fetchEntityIdsByTypeAndGuidChunk(
        conn: Connection,
        hasGuidsTable: Boolean,
        type: String,
        chunk: List<String>,
        result: MutableMap<Pair<String, String>, Long>,
        presentInGuidsTable: MutableSet<Pair<String, String>>,
    ) {
        if (hasGuidsTable) {
            val placeholders = chunk.joinToString(",") { "?" }
            val guidSql =
                "SELECT provider_guid, entity_id FROM media_entity_guids " +
                    "WHERE media_type = ? AND provider_guid IN ($placeholders)"
            conn.prepareStatement(guidSql).use { stmt ->
                stmt.setString(1, type)
                chunk.forEachIndexed { idx, g -> stmt.setString(idx + 2, g) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val key = type to rs.getString(1)
                        result[key] = rs.getLong(2)
                        presentInGuidsTable += key
                    }
                }
            }
        }
        val missing = if (hasGuidsTable) chunk.filter { (type to it) !in result } else chunk
        if (missing.isEmpty()) return
        val missingPlaceholders = missing.joinToString(",") { "?" }
        val sql =
            "SELECT provider_guid, id FROM media_entities " +
                "WHERE media_type = ? AND provider_guid IN ($missingPlaceholders)"
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, type)
            missing.forEachIndexed { idx, g -> stmt.setString(idx + 2, g) }
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    result.putIfAbsent(type to rs.getString(1), rs.getLong(2))
                }
            }
        }
    }

    private fun fetchEntityInfoByCanonicalKeys(
        conn: Connection,
        canonicalKeys: Collection<String>,
    ): Map<String, Pair<Long, String?>> {
        val result = HashMap<String, Pair<Long, String?>>(canonicalKeys.size)
        for (chunk in canonicalKeys.distinct().chunked(GRAPH_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql = "SELECT canonical_key, id, provider_guid FROM media_entities WHERE canonical_key IN ($placeholders)"
            conn.prepareStatement(sql).use { stmt ->
                chunk.forEachIndexed { idx, key -> stmt.setString(idx + 1, key) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        result[rs.getString(1)] = rs.getLong(2) to rs.getString(3)
                    }
                }
            }
        }
        return result
    }

    private class NormalizedTupleCandidates(
        val byFallbackKey: Map<String, List<Long>>,
        val byEpisodeParent: Map<Pair<Long, String>, List<Long>>,
        val hasPrimaryGuid: Map<Long, Boolean>,
        val allEntityIds: Set<Long>,
    )

    private fun fetchNormalizedTupleCandidates(
        conn: Connection,
        specs: List<MediaEntitySpec>,
    ): NormalizedTupleCandidates {
        val byFbKey = HashMap<String, MutableList<Long>>()
        val byEpParent = HashMap<Pair<Long, String>, MutableList<Long>>()
        val hasPrimaryGuid = HashMap<Long, Boolean>()
        val allEntityIds = LinkedHashSet<Long>()
        val byType = specs.groupBy { it.mediaType }
        for ((type, group) in byType) {
            val normTitles = group.mapTo(LinkedHashSet()) { it.normTitle }
            for (chunk in normTitles.chunked(GRAPH_CHUNK_SIZE)) {
                fetchNormalizedTupleChunk(conn, type, chunk, byFbKey, byEpParent, hasPrimaryGuid, allEntityIds)
            }
        }
        return NormalizedTupleCandidates(byFbKey, byEpParent, hasPrimaryGuid, allEntityIds)
    }

    @Suppress("LongParameterList")
    private fun fetchNormalizedTupleChunk(
        conn: Connection,
        type: String,
        chunk: List<String>,
        byFbKey: MutableMap<String, MutableList<Long>>,
        byEpParent: MutableMap<Pair<Long, String>, MutableList<Long>>,
        hasPrimaryGuid: MutableMap<Long, Boolean>,
        allEntityIds: MutableSet<Long>,
    ) {
        val placeholders = chunk.joinToString(",") { "?" }
        val sql =
            "SELECT id, norm_title, norm_parent_title, year, parent_entity_id, provider_guid FROM media_entities " +
                "WHERE media_type = ? AND norm_title IN ($placeholders)"
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, type)
            chunk.forEachIndexed { idx, t -> stmt.setString(idx + 2, t) }
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = rs.getLong(1)
                    val nt = rs.getString(2)
                    val npt = rs.getString(3)
                    val yr = (rs.getObject(4) as? Number)?.toInt()
                    val parentId = (rs.getObject(5) as? Number)?.toLong()
                    val primaryGuid = rs.getString(6)
                    val fbKey = buildFallbackCanonicalKey(type, nt, npt, yr)
                    byFbKey.getOrPut(fbKey) { ArrayList(2) } += id
                    if (type == "episode" && parentId != null) {
                        byEpParent.getOrPut(parentId to nt) { ArrayList(2) } += id
                    }
                    hasPrimaryGuid[id] = !primaryGuid.isNullOrBlank()
                    allEntityIds += id
                }
            }
        }
    }

    private data class ExistingEntityFields(
        val id: Long,
        val title: String,
        val normTitle: String,
        val parentTitle: String?,
        val normParentTitle: String?,
        val providerGuid: String?,
        val parentEntityId: Long?,
        val thumbPath: String?,
    )

    private data class ExistingEntityKeyState(
        val entityId: Long,
        val mediaType: String,
        val isLive: Boolean,
        val thumbPath: String?,
    )

    private fun loadExistingEntityFields(
        conn: Connection,
        ids: Collection<Long>,
    ): Map<Long, ExistingEntityFields> {
        val uniqueIds = ids.distinct()
        if (uniqueIds.isEmpty()) return emptyMap()
        val result = HashMap<Long, ExistingEntityFields>(uniqueIds.size)
        for (chunk in uniqueIds.chunked(GRAPH_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql =
                "SELECT id, title, norm_title, parent_title, norm_parent_title, provider_guid, parent_entity_id, thumb_path " +
                    "FROM media_entities WHERE id IN ($placeholders)"
            conn.prepareStatement(sql).use { stmt ->
                chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val id = rs.getLong(1)
                        result[id] =
                            ExistingEntityFields(
                                id = id,
                                title = rs.getString(2),
                                normTitle = rs.getString(3),
                                parentTitle = rs.getString(4),
                                normParentTitle = rs.getString(5),
                                providerGuid = rs.getString(6),
                                parentEntityId = (rs.getObject(7) as? Number)?.toLong(),
                                thumbPath = rs.getString(8),
                            )
                    }
                }
            }
        }
        return result
    }

    private fun enrichExistingEntities(
        conn: Connection,
        updates: List<Pair<Long, MediaEntitySpec>>,
        setProviderGuid: Boolean,
        nowMs: Long,
        updateDisplayTitle: Boolean = false,
    ) {
        if (updates.isEmpty()) return
        val pending =
            updates.filter { (_, spec) ->
                updateDisplayTitle ||
                    (setProviderGuid && spec.providerGuid != null) ||
                    spec.parentEntityId != null ||
                    spec.thumbPath != null
            }
        if (pending.isEmpty()) return

        val existingById = loadExistingEntityFields(conn, pending.map { it.first })
        val folded = LinkedHashMap<Long, ExistingEntityFields>(existingById.size)
        for ((id, spec) in pending) {
            val current = folded[id] ?: existingById[id] ?: continue
            folded[id] = applyEnrichmentSpec(current, spec, setProviderGuid, updateDisplayTitle)
        }
        val changed =
            folded.values.filter { target ->
                val orig = existingById[target.id]
                orig == null || target != orig
            }
        if (changed.isEmpty()) return

        executeEnrichmentUpdates(conn, changed, setProviderGuid, updateDisplayTitle, nowMs)
    }

    private fun applyEnrichmentSpec(
        current: ExistingEntityFields,
        spec: MediaEntitySpec,
        setProviderGuid: Boolean,
        updateDisplayTitle: Boolean,
    ): ExistingEntityFields =
        when {
            setProviderGuid ->
                current.copy(
                    providerGuid = current.providerGuid ?: spec.providerGuid,
                    parentEntityId = current.parentEntityId ?: spec.parentEntityId,
                    thumbPath = current.thumbPath ?: spec.thumbPath,
                )
            updateDisplayTitle ->
                current.copy(
                    title = spec.title,
                    normTitle = spec.normTitle,
                    parentTitle = spec.parentTitle ?: current.parentTitle,
                    normParentTitle = spec.normParentTitle ?: current.normParentTitle,
                    parentEntityId = current.parentEntityId ?: spec.parentEntityId,
                    thumbPath = spec.thumbPath ?: current.thumbPath,
                )
            else ->
                current.copy(
                    parentEntityId = current.parentEntityId ?: spec.parentEntityId,
                    thumbPath = current.thumbPath ?: spec.thumbPath,
                )
        }

    private fun executeEnrichmentUpdates(
        conn: Connection,
        changed: List<ExistingEntityFields>,
        setProviderGuid: Boolean,
        updateDisplayTitle: Boolean,
        nowMs: Long,
    ) {
        if (setProviderGuid) {
            val sql =
                "UPDATE media_entities SET " +
                    "provider_guid = COALESCE(provider_guid, ?), " +
                    "parent_entity_id = COALESCE(parent_entity_id, ?), " +
                    "thumb_path = COALESCE(thumb_path, ?), " +
                    "last_synced_at_ms = CASE WHEN last_synced_at_ms < ? THEN ? ELSE last_synced_at_ms END " +
                    "WHERE id = ?"
            conn.prepareStatement(sql).use { stmt ->
                for (row in changed) {
                    stmt.setNullableString(1, row.providerGuid)
                    stmt.setNullableLong(2, row.parentEntityId)
                    stmt.setNullableString(3, row.thumbPath)
                    stmt.setLong(4, nowMs)
                    stmt.setLong(5, nowMs)
                    stmt.setLong(6, row.id)
                    stmt.addBatch()
                }
                stmt.executeBatch()
            }
        } else if (updateDisplayTitle) {
            val sql =
                "UPDATE media_entities SET " +
                    "title = ?, " +
                    "norm_title = ?, " +
                    "parent_title = COALESCE(?, parent_title), " +
                    "norm_parent_title = COALESCE(?, norm_parent_title), " +
                    "parent_entity_id = COALESCE(parent_entity_id, ?), " +
                    "thumb_path = COALESCE(?, thumb_path), " +
                    "last_synced_at_ms = CASE WHEN last_synced_at_ms < ? THEN ? ELSE last_synced_at_ms END " +
                    "WHERE id = ?"
            conn.prepareStatement(sql).use { stmt ->
                for (row in changed) {
                    stmt.setString(1, row.title)
                    stmt.setString(2, row.normTitle)
                    stmt.setNullableString(3, row.parentTitle)
                    stmt.setNullableString(4, row.normParentTitle)
                    stmt.setNullableLong(5, row.parentEntityId)
                    stmt.setNullableString(6, row.thumbPath)
                    stmt.setLong(7, nowMs)
                    stmt.setLong(8, nowMs)
                    stmt.setLong(9, row.id)
                    stmt.addBatch()
                }
                stmt.executeBatch()
            }
        } else {
            val sql =
                "UPDATE media_entities SET " +
                    "parent_entity_id = COALESCE(parent_entity_id, ?), " +
                    "thumb_path = COALESCE(thumb_path, ?) " +
                    "WHERE id = ?"
            conn.prepareStatement(sql).use { stmt ->
                for (row in changed) {
                    stmt.setNullableLong(1, row.parentEntityId)
                    stmt.setNullableString(2, row.thumbPath)
                    stmt.setLong(3, row.id)
                    stmt.addBatch()
                }
                stmt.executeBatch()
            }
        }
    }

    private fun findExistingKeyStates(
        conn: Connection,
        keys: Set<Pair<String, String>>,
    ): Map<Pair<String, String>, ExistingEntityKeyState> {
        if (keys.isEmpty()) return emptyMap()
        val existing = HashMap<Pair<String, String>, ExistingEntityKeyState>(keys.size)
        val byServer = keys.groupBy({ it.first }, { it.second })
        for ((serverId, ratingKeys) in byServer) {
            for (chunk in ratingKeys.distinct().chunked(GRAPH_CHUNK_SIZE)) {
                findExistingKeyStatesChunk(conn, serverId, chunk, existing)
            }
        }
        return existing
    }

    private fun findExistingKeyStatesChunk(
        conn: Connection,
        serverId: String,
        chunk: List<String>,
        existing: MutableMap<Pair<String, String>, ExistingEntityKeyState>,
    ) {
        val placeholders = chunk.joinToString(",") { "?" }
        val sql =
            "SELECT rating_key, entity_id, media_type, is_live, thumb_path FROM media_entity_keys " +
                "WHERE server_id = ? AND rating_key IN ($placeholders)"
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, serverId)
            chunk.forEachIndexed { idx, rk -> stmt.setString(idx + 2, rk) }
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    existing[serverId to rs.getString(1)] =
                        ExistingEntityKeyState(
                            entityId = rs.getLong(2),
                            mediaType = rs.getString(3),
                            isLive = rs.getBoolean(4),
                            thumbPath = rs.getString(5),
                        )
                }
            }
        }
    }

    private fun upsertEntityKeys(
        conn: Connection,
        isPostgres: Boolean,
        rows: List<MediaEntityKeyUpsert>,
        preserveLiveFlag: Boolean,
    ) {
        if (rows.isEmpty()) return
        val liveUpdateExpr =
            if (preserveLiveFlag) {
                if (isPostgres) "(media_entity_keys.is_live OR EXCLUDED.is_live)" else "MAX(media_entity_keys.is_live, EXCLUDED.is_live)"
            } else {
                "EXCLUDED.is_live"
            }
        val sql =
            "INSERT INTO media_entity_keys (server_id, rating_key, entity_id, media_type, is_live, thumb_path, last_seen_at_ms) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT (server_id, rating_key) DO UPDATE SET " +
                "entity_id = EXCLUDED.entity_id, " +
                "media_type = EXCLUDED.media_type, " +
                "is_live = $liveUpdateExpr, " +
                "thumb_path = COALESCE(EXCLUDED.thumb_path, media_entity_keys.thumb_path), " +
                "last_seen_at_ms = EXCLUDED.last_seen_at_ms"
        conn.prepareStatement(sql).use { stmt ->
            for (row in rows) {
                stmt.setString(1, row.serverId)
                stmt.setString(2, row.ratingKey)
                stmt.setLong(3, row.entityId)
                stmt.setString(4, row.mediaType)
                stmt.setBoolean(5, row.isLive)
                stmt.setNullableString(6, row.thumbPath)
                stmt.setLong(7, row.lastSeenAtMs)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }

    private fun insertEntityKeysIfAbsent(
        conn: Connection,
        isPostgres: Boolean,
        rows: List<MediaEntityKeyUpsert>,
    ) {
        if (rows.isEmpty()) return
        val sql =
            if (isPostgres) {
                "INSERT INTO media_entity_keys " +
                    "(server_id, rating_key, entity_id, media_type, is_live, thumb_path, last_seen_at_ms) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (server_id, rating_key) DO NOTHING"
            } else {
                "INSERT OR IGNORE INTO media_entity_keys " +
                    "(server_id, rating_key, entity_id, media_type, is_live, thumb_path, last_seen_at_ms) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?)"
            }
        conn.prepareStatement(sql).use { stmt ->
            for (row in rows) {
                stmt.setString(1, row.serverId)
                stmt.setString(2, row.ratingKey)
                stmt.setLong(3, row.entityId)
                stmt.setString(4, row.mediaType)
                stmt.setBoolean(5, row.isLive)
                stmt.setNullableString(6, row.thumbPath)
                stmt.setLong(7, row.lastSeenAtMs)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }

    private fun findStillLiveGrandparentKeysInCache(
        conn: Connection,
        serverId: String,
        candidateGps: Set<String>,
    ): Set<String> {
        val stillLive = HashSet<String>(candidateGps.size)
        for (chunk in candidateGps.chunked(GRAPH_CHUNK_SIZE)) {
            findStillLiveGrandparentKeysChunk(conn, serverId, chunk, stillLive)
        }
        return stillLive
    }

    private fun findStillLiveGrandparentKeysChunk(
        conn: Connection,
        serverId: String,
        chunk: List<String>,
        stillLive: MutableSet<String>,
    ) {
        val placeholders = chunk.joinToString(",") { "?" }
        conn
            .prepareStatement(
                "SELECT DISTINCT grandparent_rating_key FROM media_items_cache " +
                    "WHERE server_id = ? AND grandparent_rating_key IN ($placeholders)",
            ).use { stmt ->
                stmt.setString(1, serverId)
                chunk.forEachIndexed { idx, gp -> stmt.setString(idx + 2, gp) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) rs.getString(1)?.let { stillLive += it }
                }
            }
        val remaining = chunk.filter { it !in stillLive }
        if (remaining.isEmpty()) return
        val remPlaceholders = remaining.joinToString(",") { "?" }
        conn
            .prepareStatement(
                "SELECT DISTINCT rating_key FROM media_items_cache " +
                    "WHERE server_id = ? AND rating_key IN ($remPlaceholders)",
            ).use { stmt ->
                stmt.setString(1, serverId)
                remaining.forEachIndexed { idx, rk -> stmt.setString(idx + 2, rk) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) stillLive += rs.getString(1)
                }
            }
    }
}

data class HistoryMediaEntityInput(
    val fingerprint: String,
    val serverId: String,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val grandparentTitle: String?,
    val year: Int?,
    val thumbPath: String?,
    val providerGuid: String? = null,
    val grandparentProviderGuid: String? = null,
) {
    companion object {
        internal fun fromDimKey(
            key: HistoryMediaDimKey,
            media: MediaMetadataRecord? = null,
        ): HistoryMediaEntityInput =
            HistoryMediaEntityInput(
                fingerprint = key.fingerprint,
                serverId = key.serverId,
                ratingKey = key.ratingKey,
                mediaType = key.mediaType,
                title = key.title,
                grandparentTitle = key.grandparentTitle,
                year = key.year,
                thumbPath = key.thumbPath,
                providerGuid = media?.providerGuid,
                grandparentProviderGuid = media?.grandparentProviderGuid,
            )
    }
}

private fun PreparedStatement.setNullableString(
    index: Int,
    value: String?,
) {
    if (value == null) setNull(index, Types.VARCHAR) else setString(index, value)
}

private fun PreparedStatement.setNullableInt(
    index: Int,
    value: Int?,
) {
    if (value == null) setNull(index, Types.INTEGER) else setInt(index, value)
}

private fun PreparedStatement.setNullableLong(
    index: Int,
    value: Long?,
) {
    if (value == null) setNull(index, Types.BIGINT) else setLong(index, value)
}
