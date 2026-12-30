package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.rollup.ROLLUP_REBUILD_LOCK_KEY
import java.sql.Connection
import java.sql.Types

private const val MERGER_CHUNK_SIZE = 500

internal fun guidScheme(guid: String): String = guid.substringBefore("://")

/**
 * Returns `true` only when [guidsA] and [guidsB] both contain identifiers under the **same**
 * provider scheme (e.g. both have `tmdb://...`) with completely disjoint IDs. Different schemes
 * (`tmdb://...` vs `tvdb://...` vs `imdb://...`) never conflict.
 */
internal fun guidsConflict(
    guidsA: Collection<String>,
    guidsB: Collection<String>,
): Boolean {
    if (guidsA.isEmpty() || guidsB.isEmpty()) return false
    val bySchemeA = HashMap<String, MutableSet<String>>()
    for (g in guidsA) {
        bySchemeA.getOrPut(guidScheme(g)) { HashSet(2) } += g
    }
    val bySchemeB = HashMap<String, MutableSet<String>>()
    for (g in guidsB) {
        bySchemeB.getOrPut(guidScheme(g)) { HashSet(2) } += g
    }
    for ((scheme, valsA) in bySchemeA) {
        val valsB = bySchemeB[scheme] ?: continue
        if (valsA.none { it in valsB }) return true
    }
    return false
}

internal fun insertEntityGuids(
    conn: Connection,
    dialect: SqlDialectOps,
    rows: Collection<Triple<String, String, Long>>,
) {
    if (rows.isEmpty()) return
    val unique = LinkedHashMap<Pair<String, String>, Long>(rows.size)
    for ((mediaType, guid, entityId) in rows) {
        unique.putIfAbsent(mediaType to guid, entityId)
    }
    val sortedEntries =
        unique.entries.sortedWith(
            compareBy<Map.Entry<Pair<String, String>, Long>> { it.key.first }.thenBy { it.key.second },
        )
    val sql =
        dialect.insertOrIgnore(
            table = "media_entity_guids",
            columns = "media_type, provider_guid, entity_id",
            valuesSql = "?, ?, ?",
            conflictColumns = listOf("media_type", "provider_guid"),
        )
    for (chunk in sortedEntries.chunked(MERGER_CHUNK_SIZE)) {
        conn.prepareStatement(sql).use { stmt ->
            for ((key, entityId) in chunk) {
                stmt.setString(1, key.first)
                stmt.setString(2, key.second)
                stmt.setLong(3, entityId)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }
}

internal fun fetchEntityGuidsByEntityIds(
    conn: Connection,
    hasGuidsTable: Boolean,
    entityIds: Collection<Long>,
): Map<Long, MutableSet<String>> {
    val uniqueIds = entityIds.distinct()
    if (uniqueIds.isEmpty()) return emptyMap()
    val result = HashMap<Long, MutableSet<String>>(uniqueIds.size)
    for (chunk in uniqueIds.chunked(MERGER_CHUNK_SIZE)) {
        val placeholders = chunk.joinToString(",") { "?" }
        collectGuidsFromQuery(
            conn = conn,
            sql = "SELECT id, provider_guid FROM media_entities WHERE id IN ($placeholders) AND provider_guid IS NOT NULL",
            chunk = chunk,
            result = result,
        )
        if (hasGuidsTable) {
            collectGuidsFromQuery(
                conn = conn,
                sql = "SELECT entity_id, provider_guid FROM media_entity_guids WHERE entity_id IN ($placeholders)",
                chunk = chunk,
                result = result,
            )
        }
    }
    return result
}

private fun collectGuidsFromQuery(
    conn: Connection,
    sql: String,
    chunk: List<Long>,
    result: MutableMap<Long, MutableSet<String>>,
) {
    conn.prepareStatement(sql).use { stmt ->
        chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val guid = MediaProviderGuid.normalize(rs.getString(2)) ?: continue
                result.getOrPut(rs.getLong(1)) { LinkedHashSet(2) } += guid
            }
        }
    }
}

internal class EntityUnionFind {
    private val parent = HashMap<Long, Long>()

    fun find(id: Long): Long {
        var root = id
        while (true) {
            val p = parent[root] ?: break
            if (p == root) break
            root = p
        }
        var cur = id
        while (cur != root) {
            val next = parent[cur] ?: break
            parent[cur] = root
            cur = next
        }
        return root
    }

    /** Unions [a] and [b], always keeping the smaller ID as canonical survivor. */
    fun union(
        a: Long,
        b: Long,
    ): Long {
        val ra = find(a)
        val rb = find(b)
        if (ra == rb) return ra
        return if (ra < rb) {
            parent[rb] = ra
            ra
        } else {
            parent[ra] = rb
            rb
        }
    }

    fun toMergeMap(): Map<Long, Long> {
        val result = LinkedHashMap<Long, Long>()
        for (node in parent.keys.sorted()) {
            val root = find(node)
            if (node != root) {
                result[node] = root
            }
        }
        return result
    }
}

private data class MergeEntityMeta(
    val id: Long,
    val mediaType: String,
    val providerGuid: String?,
    val parentEntityId: Long?,
    val thumbPath: String?,
)

/**
 * Atomically merges duplicate `media_entities` rows into their canonical survivor IDs within the
 * active transaction, repointing all referencing tables (`media_entity_keys`, `media_entity_guids`,
 * `media_entities.parent_entity_id`, `history_media_dim`, rollup tables, and `media_requests_cache`),
 * deleting the duplicate rows, and refreshing each survivor's live state.
 */
internal fun mergeDuplicateEntities(
    conn: Connection,
    dialect: SqlDialectOps,
    hasGuidsTable: Boolean,
    rawMergeMap: Map<Long, Long>,
    nowMs: Long,
    hasMediaRequestsTable: Boolean = false,
    hasReportedIssuesTable: Boolean = false,
): Set<Long> {
    if (rawMergeMap.isEmpty()) return emptySet()

    val uf = EntityUnionFind()
    for ((dup, target) in rawMergeMap) {
        if (dup != target) uf.union(dup, target)
    }
    val mergeMap = uf.toMergeMap()
    if (mergeMap.isEmpty()) return emptySet()

    // Acquire the shared rollup rebuild advisory lock FIRST on PostgreSQL so entity-merge updates
    // stay mutually excluded from chunked rebuilds and server deletes without locking
    // stats_rollup_state ahead of media rollup rows (which would invert the tail-of-TX lock order).
    dialect.acquireAdvisoryXactLockShared(conn, ROLLUP_REBUILD_LOCK_KEY)

    val allIds = LinkedHashSet<Long>(mergeMap.size * 2)
    allIds.addAll(mergeMap.keys)
    allIds.addAll(mergeMap.values.sorted())

    val metaById = loadMergeEntityMeta(conn, allIds)
    val guidsToEnsure = ArrayList<Triple<String, String, Long>>()
    val survivorPrimaryFill = LinkedHashMap<Long, Pair<String, String>>()
    val survivorMetadataFill = LinkedHashMap<Long, Pair<Long?, String?>>()

    val existingSurvivorPrimary =
        metaById.values.mapNotNullTo(HashSet()) { meta ->
            if (meta.id !in mergeMap) meta.providerGuid?.let { meta.mediaType to it } else null
        }

    for ((dupId, survivorId) in mergeMap) {
        val dupMeta = metaById[dupId] ?: continue
        val survMeta = metaById[survivorId] ?: continue
        if (hasGuidsTable) {
            survMeta.providerGuid?.let { guidsToEnsure += Triple(survMeta.mediaType, it, survivorId) }
            dupMeta.providerGuid?.let { guidsToEnsure += Triple(dupMeta.mediaType, it, survivorId) }
        }
        if (survMeta.providerGuid == null && dupMeta.providerGuid != null && survivorId !in survivorPrimaryFill) {
            val typeGuid = survMeta.mediaType to dupMeta.providerGuid
            if (existingSurvivorPrimary.add(typeGuid)) {
                survivorPrimaryFill[survivorId] = typeGuid
            }
        }
        val fillParent =
            if (survMeta.parentEntityId == null && dupMeta.parentEntityId != null) {
                val resolvedParent = uf.find(dupMeta.parentEntityId)
                resolvedParent.takeIf { it != survivorId }
            } else {
                null
            }
        val fillThumb = if (survMeta.thumbPath.isNullOrBlank()) dupMeta.thumbPath?.takeIf { it.isNotBlank() } else null
        if (fillParent != null || fillThumb != null) {
            val prev = survivorMetadataFill[survivorId]
            survivorMetadataFill[survivorId] =
                (prev?.first ?: fillParent) to (prev?.second ?: fillThumb)
        }
    }

    repointEntityReferences(
        conn = conn,
        dialect = dialect,
        hasGuidsTable = hasGuidsTable,
        hasMediaRequestsTable = hasMediaRequestsTable,
        hasReportedIssuesTable = hasReportedIssuesTable,
        mergeMap = mergeMap,
    )
    deleteEntitiesByIds(conn, mergeMap.keys)
    applySurvivorEnrichments(
        conn = conn,
        metadataFill = survivorMetadataFill.toSortedMap(),
        primaryFill = survivorPrimaryFill.toSortedMap(),
    )
    if (hasGuidsTable && guidsToEnsure.isNotEmpty()) {
        insertEntityGuids(conn, dialect, guidsToEnsure)
    }

    val survivors = mergeMap.values.sorted().toCollection(LinkedHashSet())
    MediaGraphStore.refreshEntitiesLiveState(conn, dialect, survivors, nowMs)
    return survivors
}

private fun loadMergeEntityMeta(
    conn: Connection,
    ids: Set<Long>,
): Map<Long, MergeEntityMeta> {
    val result = HashMap<Long, MergeEntityMeta>(ids.size)
    for (chunk in ids.chunked(MERGER_CHUNK_SIZE)) {
        val placeholders = chunk.joinToString(",") { "?" }
        val sql =
            "SELECT id, media_type, provider_guid, parent_entity_id, thumb_path " +
                "FROM media_entities WHERE id IN ($placeholders)"
        conn.prepareStatement(sql).use { stmt ->
            chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = rs.getLong(1)
                    result[id] =
                        MergeEntityMeta(
                            id = id,
                            mediaType = rs.getString(2),
                            providerGuid = MediaProviderGuid.normalize(rs.getString(3)),
                            parentEntityId = (rs.getObject(4) as? Number)?.toLong(),
                            thumbPath = rs.getString(5),
                        )
                }
            }
        }
    }
    return result
}

private val MEDIA_ROLLUP_REPOINT_SPECS =
    listOf(
        "monthly_media_rollups" to "r.utc_month, r.server_id, r.user_id, r.media_type, r.media_key",
        "server_monthly_media_rollups" to "r.utc_month, r.server_id, r.media_type, r.media_key",
        "yearly_media_rollups" to "r.utc_year, r.server_id, r.media_type, r.media_key",
    )

private fun repointEntityReferences(
    conn: Connection,
    dialect: SqlDialectOps,
    hasGuidsTable: Boolean,
    hasMediaRequestsTable: Boolean,
    hasReportedIssuesTable: Boolean,
    mergeMap: Map<Long, Long>,
) {
    val preRollupStatements =
        buildList {
            if (hasGuidsTable) {
                add("UPDATE media_entity_guids SET entity_id = ? WHERE entity_id = ?")
            }
            add("UPDATE media_entity_keys SET entity_id = ? WHERE entity_id = ?")
            add("UPDATE history_media_dim SET media_entity_id = ? WHERE media_entity_id = ?")
        }
    for (sql in preRollupStatements) {
        executeRepointBatch(conn, sql, mergeMap)
    }

    for ((tableName, pkOrderColumns) in MEDIA_ROLLUP_REPOINT_SPECS) {
        if (dialect.isPostgres) {
            repointMediaRollupTablePostgres(conn, tableName, pkOrderColumns, mergeMap)
        } else {
            executeRepointBatch(conn, "UPDATE $tableName SET media_entity_id = ? WHERE media_entity_id = ?", mergeMap)
        }
    }

    if (hasMediaRequestsTable) {
        executeRepointBatch(conn, "UPDATE media_requests_cache SET media_entity_id = ? WHERE media_entity_id = ?", mergeMap)
    }
    if (hasReportedIssuesTable) {
        executeRepointBatch(conn, "UPDATE reported_issues_cache SET media_entity_id = ? WHERE media_entity_id = ?", mergeMap)
    }
    val parentSql = "UPDATE media_entities SET parent_entity_id = ? WHERE parent_entity_id = ? AND id != ?"
    for (chunk in mergeMap.entries.chunked(MERGER_CHUNK_SIZE)) {
        conn.prepareStatement(parentSql).use { stmt ->
            for ((dupId, survivorId) in chunk) {
                stmt.setLong(1, survivorId)
                stmt.setLong(2, dupId)
                stmt.setLong(3, survivorId)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }
}

private fun executeRepointBatch(
    conn: Connection,
    sql: String,
    mergeMap: Map<Long, Long>,
) {
    for (chunk in mergeMap.entries.chunked(MERGER_CHUNK_SIZE)) {
        conn.prepareStatement(sql).use { stmt ->
            for ((dupId, survivorId) in chunk) {
                stmt.setLong(1, survivorId)
                stmt.setLong(2, dupId)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }
}

/**
 * Acquires row locks strictly in ascending composite-PK order before updating `media_entity_id`
 * so concurrent entity merges and rollup write-throughs cannot AB-BA deadlock on PostgreSQL.
 */
private fun repointMediaRollupTablePostgres(
    conn: Connection,
    tableName: String,
    pkOrderColumns: String,
    mergeMap: Map<Long, Long>,
) {
    val entries = mergeMap.entries.toList()
    val dupIds = Array(entries.size) { entries[it].key }
    val survivorIds = Array(entries.size) { entries[it].value }
    val sql =
        """
        WITH targets(dup_id, survivor_id) AS (
            SELECT * FROM UNNEST(?::bigint[], ?::bigint[])
        ),
        locked AS (
            SELECT r.ctid, t.survivor_id
            FROM $tableName r
            JOIN targets t ON t.dup_id = r.media_entity_id
            ORDER BY $pkOrderColumns
            FOR UPDATE OF r
        )
        UPDATE $tableName r
        SET media_entity_id = locked.survivor_id
        FROM locked
        WHERE r.ctid = locked.ctid
        """.trimIndent()
    val dupArray = conn.createArrayOf("bigint", dupIds)
    val survivorArray = conn.createArrayOf("bigint", survivorIds)
    try {
        conn.prepareStatement(sql).use { stmt ->
            stmt.setArray(1, dupArray)
            stmt.setArray(2, survivorArray)
            stmt.executeUpdate()
        }
    } finally {
        dupArray.free()
        survivorArray.free()
    }
}

private fun deleteEntitiesByIds(
    conn: Connection,
    duplicateIds: Set<Long>,
) {
    for (chunk in duplicateIds.chunked(MERGER_CHUNK_SIZE)) {
        val placeholders = chunk.joinToString(",") { "?" }
        conn.prepareStatement("DELETE FROM media_entities WHERE id IN ($placeholders)").use { stmt ->
            chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
            stmt.executeUpdate()
        }
    }
}

private fun applySurvivorEnrichments(
    conn: Connection,
    metadataFill: Map<Long, Pair<Long?, String?>>,
    primaryFill: Map<Long, Pair<String, String>>,
) {
    if (metadataFill.isNotEmpty()) {
        val sql =
            "UPDATE media_entities SET " +
                "parent_entity_id = COALESCE(parent_entity_id, ?), " +
                "thumb_path = COALESCE(thumb_path, ?) " +
                "WHERE id = ?"
        conn.prepareStatement(sql).use { stmt ->
            for ((survivorId, pair) in metadataFill) {
                val (parentId, thumb) = pair
                if (parentId == null) stmt.setNull(1, Types.BIGINT) else stmt.setLong(1, parentId)
                if (thumb == null) stmt.setNull(2, Types.VARCHAR) else stmt.setString(2, thumb)
                stmt.setLong(3, survivorId)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }
    if (primaryFill.isNotEmpty()) {
        val sql = "UPDATE media_entities SET provider_guid = COALESCE(provider_guid, ?) WHERE id = ?"
        conn.prepareStatement(sql).use { stmt ->
            for ((survivorId, typeGuid) in primaryFill) {
                stmt.setString(1, typeGuid.second)
                stmt.setLong(2, survivorId)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }
}
