@file:Suppress("TooManyFunctions")

package app.hononeko.miru.persistence.repository

import app.hononeko.miru.adapter.MediaProviderGuid
import app.hononeko.miru.adapter.foldTitleForGraph
import app.hononeko.miru.analytics.rollup.normalizeShowTitle
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.ResolvedMediaTarget
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.TrackTargetLookup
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
) {
    val fallbackCanonicalKey: String =
        buildFallbackCanonicalKey(
            mediaType = mediaType,
            normTitle = normTitle,
            normParentTitle = normParentTitle,
            year = year,
        )

    val preferredCanonicalKey: String =
        if (providerGuid != null) {
            "guid:$mediaType:$providerGuid"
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
internal object MediaGraphStore {
    fun syncFromCacheItems(
        conn: Connection,
        items: List<MediaItemCacheRecord>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (items.isEmpty()) return
        val isPostgres = isPostgresJdbc(conn)
        val affectedEntityIds = LinkedHashSet<Long>(items.size * 2)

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
                    title = gpTitle,
                    normTitle = normGpTitle,
                    thumbPath = item.thumbPath?.trim()?.takeIf { it.isNotEmpty() },
                )
        }
        val grandparentEntityIds =
            if (grandparentSpecByIndex.isNotEmpty()) {
                resolveOrCreateEntities(conn, isPostgres, grandparentSpecByIndex.values.toList(), nowMs, updateDisplayTitle = true)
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
        val itemEntityIds = resolveOrCreateEntities(conn, isPostgres, itemSpecs.map { it.second }, nowMs, updateDisplayTitle = true)

        // Pass 3: upsert live media_entity_keys for both items and episode/track grandparents (shows/artists).
        val keyUpserts = LinkedHashMap<Pair<String, String>, MediaEntityKeyUpsert>(items.size * 2)
        for ((idx, gpSpec) in grandparentSpecByIndex) {
            val item = items[idx]
            val gpKey = item.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val gpEntityId = grandparentEntityIds[gpSpec] ?: continue
            affectedEntityIds += gpEntityId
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
            affectedEntityIds += entityId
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

        val previousEntityIds = findExistingKeyEntityIds(conn, keyUpserts.keys)
        affectedEntityIds.addAll(previousEntityIds)
        upsertEntityKeys(conn, isPostgres, keyUpserts.values.toList(), preserveLiveFlag = false)
        refreshEntitiesLiveState(conn, isPostgres, affectedEntityIds, nowMs)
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

        val entityIdsBySpec = resolveOrCreateEntities(conn, isPostgres, specByFingerprint.values.toList(), nowMs)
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

    fun refreshEntitiesLiveState(
        conn: Connection,
        isPostgres: Boolean,
        entityIds: Collection<Long>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val uniqueIds = entityIds.distinct()
        if (uniqueIds.isEmpty()) return
        val trueLiteral = if (isPostgres) "TRUE" else "1"

        val primaryLiveByEntity = HashMap<Long, Triple<String, String, String?>>(uniqueIds.size)
        for (chunk in uniqueIds.chunked(GRAPH_CHUNK_SIZE)) {
            loadPrimaryLiveKeysChunk(conn, trueLiteral, chunk, primaryLiveByEntity)
        }

        val updateSql =
            "UPDATE media_entities SET live_server_id = ?, live_rating_key = ?, is_available = ?, " +
                "thumb_path = COALESCE(?, thumb_path), last_synced_at_ms = ? WHERE id = ?"
        conn.prepareStatement(updateSql).use { stmt ->
            for (eid in uniqueIds) {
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

    private fun loadPrimaryLiveKeysChunk(
        conn: Connection,
        trueLiteral: String,
        chunk: List<Long>,
        primaryLiveByEntity: MutableMap<Long, Triple<String, String, String?>>,
    ) {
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

    internal fun resolveOrCreateEntities(
        conn: Connection,
        isPostgres: Boolean,
        specs: List<MediaEntitySpec>,
        nowMs: Long,
        updateDisplayTitle: Boolean = false,
    ): Map<MediaEntitySpec, Long> {
        if (specs.isEmpty()) return emptyMap()
        val uniqueSpecs = specs.distinct()
        val resolved = HashMap<MediaEntitySpec, Long>(uniqueSpecs.size)
        val unresolved = LinkedHashSet(uniqueSpecs)

        resolveByProviderGuid(conn, unresolved, resolved, updateDisplayTitle, nowMs)
        if (unresolved.isNotEmpty()) {
            resolveByFallbackCanonicalKey(conn, unresolved, resolved, nowMs)
        }
        if (unresolved.isNotEmpty()) {
            resolveGuidlessByNormalizedTuple(conn, unresolved, resolved, nowMs)
        }
        if (unresolved.isNotEmpty()) {
            insertAndFetchRemainingEntities(conn, isPostgres, unresolved.toList(), resolved, nowMs)
        }
        return resolved
    }

    private fun resolveByProviderGuid(
        conn: Connection,
        unresolved: MutableSet<MediaEntitySpec>,
        resolved: MutableMap<MediaEntitySpec, Long>,
        updateDisplayTitle: Boolean,
        nowMs: Long,
    ) {
        val guidSpecs = unresolved.filter { it.providerGuid != null }
        if (guidSpecs.isEmpty()) return
        val foundByGuid = fetchEntityIdsByTypeAndGuid(conn, guidSpecs)
        val updates = ArrayList<Pair<Long, MediaEntitySpec>>()
        for (spec in guidSpecs) {
            val guid = spec.providerGuid ?: continue
            val id = foundByGuid[spec.mediaType to guid] ?: continue
            resolved[spec] = id
            unresolved.remove(spec)
            updates += id to spec
        }
        enrichExistingEntities(
            conn = conn,
            updates = updates,
            setProviderGuid = false,
            updateDisplayTitle = updateDisplayTitle,
            nowMs = nowMs,
        )
    }

    private fun resolveByFallbackCanonicalKey(
        conn: Connection,
        unresolved: MutableSet<MediaEntitySpec>,
        resolved: MutableMap<MediaEntitySpec, Long>,
        nowMs: Long,
    ) {
        val foundByFb = fetchEntityInfoByCanonicalKeys(conn, unresolved.map { it.fallbackCanonicalKey })
        val enrichments = ArrayList<Pair<Long, MediaEntitySpec>>()
        val assignedGuidToId = HashMap<Pair<String, String>, Long>()
        val iter = unresolved.iterator()
        while (iter.hasNext()) {
            val spec = iter.next()
            val guidKey = spec.providerGuid?.let { spec.mediaType to it }
            val alreadyAssigned = guidKey?.let { assignedGuidToId[it] }
            if (alreadyAssigned != null) {
                resolved[spec] = alreadyAssigned
                iter.remove()
                continue
            }
            val existing = foundByFb[spec.fallbackCanonicalKey] ?: continue
            val existingGuid = existing.second
            if (spec.providerGuid == null || existingGuid == null || existingGuid == spec.providerGuid) {
                resolved[spec] = existing.first
                iter.remove()
                if (guidKey != null) assignedGuidToId[guidKey] = existing.first
                enrichments += existing.first to spec
            }
        }
        enrichExistingEntities(conn, enrichments, setProviderGuid = true, nowMs = nowMs)
    }

    private fun resolveGuidlessByNormalizedTuple(
        conn: Connection,
        unresolved: MutableSet<MediaEntitySpec>,
        resolved: MutableMap<MediaEntitySpec, Long>,
        nowMs: Long,
    ) {
        val guidlessUnresolved = unresolved.filter { it.providerGuid == null }
        if (guidlessUnresolved.isEmpty()) return
        val byTuple = fetchUniqueEntityIdsByNormalizedTuple(conn, guidlessUnresolved)
        val enrichments = ArrayList<Pair<Long, MediaEntitySpec>>()
        for (spec in guidlessUnresolved) {
            val id = byTuple[spec.fallbackCanonicalKey] ?: continue
            resolved[spec] = id
            unresolved.remove(spec)
            enrichments += id to spec
        }
        enrichExistingEntities(conn, enrichments, setProviderGuid = false, nowMs = nowMs)
    }

    private fun insertAndFetchRemainingEntities(
        conn: Connection,
        isPostgres: Boolean,
        toInsert: List<MediaEntitySpec>,
        resolved: MutableMap<MediaEntitySpec, Long>,
        nowMs: Long,
    ) {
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
            for (spec in toInsert) {
                stmt.setString(1, spec.mediaType)
                stmt.setNullableString(2, spec.providerGuid)
                stmt.setString(3, spec.preferredCanonicalKey)
                stmt.setString(4, spec.title)
                stmt.setString(5, spec.normTitle)
                stmt.setNullableString(6, spec.parentTitle)
                stmt.setNullableString(7, spec.normParentTitle)
                stmt.setNullableInt(8, spec.year)
                stmt.setNullableLong(9, spec.parentEntityId)
                stmt.setNullableString(10, spec.thumbPath)
                stmt.setLong(11, nowMs)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }

        val fetchedByKey = fetchEntityInfoByCanonicalKeys(conn, toInsert.map { it.preferredCanonicalKey })
        val stillMissingGuid = ArrayList<MediaEntitySpec>()
        for (spec in toInsert) {
            val found = fetchedByKey[spec.preferredCanonicalKey]
            if (found != null) {
                resolved[spec] = found.first
            } else if (spec.providerGuid != null) {
                stillMissingGuid += spec
            }
        }
        if (stillMissingGuid.isNotEmpty()) {
            val foundByGuid = fetchEntityIdsByTypeAndGuid(conn, stillMissingGuid)
            for (spec in stillMissingGuid) {
                val guid = spec.providerGuid ?: continue
                foundByGuid[spec.mediaType to guid]?.let { resolved[spec] = it }
            }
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
        val thumb = item.thumbPath?.trim()?.takeIf { it.isNotEmpty() }
        return when (type) {
            "movie" ->
                MediaEntitySpec(
                    mediaType = "movie",
                    providerGuid = guid,
                    title = rawTitle,
                    normTitle = normTitle,
                    year = item.year?.takeIf { it > 0 },
                    thumbPath = thumb,
                )
            "show" ->
                MediaEntitySpec(
                    mediaType = "show",
                    providerGuid = guid,
                    title = rawTitle,
                    normTitle = normTitle,
                    thumbPath = thumb,
                )
            "episode" -> {
                val gpTitle = item.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() }
                MediaEntitySpec(
                    mediaType = "episode",
                    providerGuid = guid,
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

    private fun fetchEntityIdsByTypeAndGuid(
        conn: Connection,
        specs: List<MediaEntitySpec>,
    ): Map<Pair<String, String>, Long> {
        val result = HashMap<Pair<String, String>, Long>(specs.size)
        val byType =
            specs
                .mapNotNull { spec -> spec.providerGuid?.let { spec.mediaType to it } }
                .groupBy({ it.first }, { it.second })
        for ((type, guids) in byType) {
            for (chunk in guids.distinct().chunked(GRAPH_CHUNK_SIZE)) {
                fetchEntityIdsByTypeAndGuidChunk(conn, type, chunk, result)
            }
        }
        return result
    }

    private fun fetchEntityIdsByTypeAndGuidChunk(
        conn: Connection,
        type: String,
        chunk: List<String>,
        result: MutableMap<Pair<String, String>, Long>,
    ) {
        val placeholders = chunk.joinToString(",") { "?" }
        val sql =
            "SELECT provider_guid, id FROM media_entities " +
                "WHERE media_type = ? AND provider_guid IN ($placeholders)"
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, type)
            chunk.forEachIndexed { idx, g -> stmt.setString(idx + 2, g) }
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    result[type to rs.getString(1)] = rs.getLong(2)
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

    private fun fetchUniqueEntityIdsByNormalizedTuple(
        conn: Connection,
        specs: List<MediaEntitySpec>,
    ): Map<String, Long> {
        val matchesByFbKey = HashMap<String, MutableList<Long>>()
        val byType = specs.groupBy { it.mediaType }
        for ((type, group) in byType) {
            val normTitles = group.mapTo(LinkedHashSet()) { it.normTitle }
            for (chunk in normTitles.chunked(GRAPH_CHUNK_SIZE)) {
                fetchNormalizedTupleChunk(conn, type, chunk, matchesByFbKey)
            }
        }
        val unique = HashMap<String, Long>(matchesByFbKey.size)
        for ((fbKey, ids) in matchesByFbKey) {
            if (ids.size == 1) {
                unique[fbKey] = ids[0]
            }
        }
        return unique
    }

    private fun fetchNormalizedTupleChunk(
        conn: Connection,
        type: String,
        chunk: List<String>,
        matchesByFbKey: MutableMap<String, MutableList<Long>>,
    ) {
        val placeholders = chunk.joinToString(",") { "?" }
        val sql =
            "SELECT id, norm_title, norm_parent_title, year FROM media_entities " +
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
                    val fbKey = buildFallbackCanonicalKey(type, nt, npt, yr)
                    matchesByFbKey.getOrPut(fbKey) { ArrayList(2) } += id
                }
            }
        }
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

        if (setProviderGuid) {
            val sql =
                "UPDATE media_entities SET " +
                    "provider_guid = COALESCE(provider_guid, ?), " +
                    "parent_entity_id = COALESCE(parent_entity_id, ?), " +
                    "thumb_path = COALESCE(thumb_path, ?), " +
                    "last_synced_at_ms = CASE WHEN last_synced_at_ms < ? THEN ? ELSE last_synced_at_ms END " +
                    "WHERE id = ?"
            conn.prepareStatement(sql).use { stmt ->
                for ((id, spec) in pending) {
                    stmt.setNullableString(1, spec.providerGuid)
                    stmt.setNullableLong(2, spec.parentEntityId)
                    stmt.setNullableString(3, spec.thumbPath)
                    stmt.setLong(4, nowMs)
                    stmt.setLong(5, nowMs)
                    stmt.setLong(6, id)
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
                for ((id, spec) in pending) {
                    stmt.setString(1, spec.title)
                    stmt.setString(2, spec.normTitle)
                    stmt.setNullableString(3, spec.parentTitle)
                    stmt.setNullableString(4, spec.normParentTitle)
                    stmt.setNullableLong(5, spec.parentEntityId)
                    stmt.setNullableString(6, spec.thumbPath)
                    stmt.setLong(7, nowMs)
                    stmt.setLong(8, nowMs)
                    stmt.setLong(9, id)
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
                for ((id, spec) in pending) {
                    if (spec.parentEntityId == null && spec.thumbPath == null) continue
                    stmt.setNullableLong(1, spec.parentEntityId)
                    stmt.setNullableString(2, spec.thumbPath)
                    stmt.setLong(3, id)
                    stmt.addBatch()
                }
                stmt.executeBatch()
            }
        }
    }

    private fun findExistingKeyEntityIds(
        conn: Connection,
        keys: Set<Pair<String, String>>,
    ): Set<Long> {
        if (keys.isEmpty()) return emptySet()
        val existing = LinkedHashSet<Long>()
        val byServer = keys.groupBy({ it.first }, { it.second })
        for ((serverId, ratingKeys) in byServer) {
            for (chunk in ratingKeys.distinct().chunked(GRAPH_CHUNK_SIZE)) {
                findExistingKeyEntityIdsChunk(conn, serverId, chunk, existing)
            }
        }
        return existing
    }

    private fun findExistingKeyEntityIdsChunk(
        conn: Connection,
        serverId: String,
        chunk: List<String>,
        existing: MutableSet<Long>,
    ) {
        val placeholders = chunk.joinToString(",") { "?" }
        val sql =
            "SELECT DISTINCT entity_id FROM media_entity_keys " +
                "WHERE server_id = ? AND rating_key IN ($placeholders)"
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, serverId)
            chunk.forEachIndexed { idx, rk -> stmt.setString(idx + 2, rk) }
            stmt.executeQuery().use { rs ->
                while (rs.next()) existing += rs.getLong(1)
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

internal data class HistoryMediaEntityInput(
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
        fun fromDimKey(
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
