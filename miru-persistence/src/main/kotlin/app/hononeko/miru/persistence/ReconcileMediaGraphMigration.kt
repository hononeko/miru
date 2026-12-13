package app.hononeko.miru.persistence

import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.persistence.repository.EntityUnionFind
import app.hononeko.miru.persistence.repository.buildFallbackCanonicalKey
import app.hononeko.miru.persistence.repository.guidsConflict
import app.hononeko.miru.persistence.repository.insertEntityGuids
import app.hononeko.miru.persistence.repository.isPostgresJdbc
import app.hononeko.miru.persistence.repository.mergeDuplicateEntities
import kotlinx.serialization.SerializationException
import org.flywaydb.core.api.MigrationVersion
import org.flywaydb.core.api.migration.Context
import org.flywaydb.core.api.migration.JavaMigration
import org.slf4j.LoggerFactory
import java.sql.Connection

private const val V64_CACHE_BATCH_SIZE = 2_000
private val PARENT_MEDIA_TYPES = setOf("show", "artist")

private data class ReconcileEntityNode(
    val id: Long,
    val mediaType: String,
    val normTitle: String,
    val normParentTitle: String?,
    val year: Int?,
    var parentEntityId: Long?,
    val guids: MutableSet<String>,
) {
    val fallbackKey: String =
        buildFallbackCanonicalKey(
            mediaType = mediaType,
            normTitle = normTitle,
            normParentTitle = normParentTitle,
            year = year,
        )
}

/**
 * Flyway `V64` Java migration: backfills `media_entity_guids` from `media_entities.provider_guid`
 * and `media_items_cache.external_guids_json`, and merges existing duplicate `media_entities` rows
 * created when servers reported different primary provider GUIDs (e.g. Plex `tmdb://` vs. Jellyfin
 * `tvdb://` vs. guidless Silo episodes) so cross-server bundles deduplicate storage accurately.
 *
 * Works identically on SQLite and PostgreSQL and exits in O(1) on fresh empty databases.
 */
class ReconcileMediaGraphMigration : JavaMigration {
    private val logger = LoggerFactory.getLogger(ReconcileMediaGraphMigration::class.java)

    override fun getVersion(): MigrationVersion = MigrationVersion.fromVersion("64")

    override fun getDescription(): String = "reconcile canonical media graph duplicates"

    override fun getChecksum(): Int? = null

    override fun canExecuteInTransaction(): Boolean = true

    override fun migrate(context: Context) {
        val conn = context.connection
        if (!hasRows(conn, "SELECT 1 FROM media_entities LIMIT 1")) return

        val isPostgres = isPostgresJdbc(conn)
        val nowMs = System.currentTimeMillis()
        val nodesById = loadAllEntityNodes(conn)
        if (nodesById.isEmpty()) return

        enrichNodeGuidsFromCache(conn, nodesById)

        // Pass 1: merge parent entities (shows, artists) first so child parent_entity_id converges.
        val parentNodes = nodesById.values.filter { it.mediaType in PARENT_MEDIA_TYPES }
        val parentMergeMap = computeTypeGroupMerges(parentNodes, useEpisodeParentKey = false)
        if (parentMergeMap.isNotEmpty()) {
            mergeDuplicateEntities(conn, isPostgres, hasGuidsTable = true, rawMergeMap = parentMergeMap, nowMs = nowMs)
            applyMergeMapToInMemoryNodes(nodesById, parentMergeMap)
        }

        // Pass 2: merge leaf/other entities (movies, episodes, tracks, etc.) using converged parent IDs.
        val childNodes = nodesById.values.filter { it.mediaType !in PARENT_MEDIA_TYPES }
        val childMergeMap = computeTypeGroupMerges(childNodes, useEpisodeParentKey = true)
        if (childMergeMap.isNotEmpty()) {
            mergeDuplicateEntities(conn, isPostgres, hasGuidsTable = true, rawMergeMap = childMergeMap, nowMs = nowMs)
            applyMergeMapToInMemoryNodes(nodesById, childMergeMap)
        }

        val allGuidRows = ArrayList<Triple<String, String, Long>>(nodesById.size)
        for (node in nodesById.values) {
            for (g in node.guids) {
                allGuidRows += Triple(node.mediaType, g, node.id)
            }
        }
        insertEntityGuids(conn, isPostgres, allGuidRows)

        val mergedTotal = parentMergeMap.size + childMergeMap.size
        if (allGuidRows.isNotEmpty() || mergedTotal > 0) {
            logger.info(
                "V64 reconciled canonical media graph (guidsIndexed={}, entitiesMerged={}, dialect={})",
                allGuidRows.size,
                mergedTotal,
                if (isPostgres) "POSTGRES" else "SQLITE",
            )
        }
    }

    private fun hasRows(
        conn: Connection,
        sql: String,
    ): Boolean =
        conn.prepareStatement(sql).use { stmt ->
            stmt.executeQuery().use { rs -> rs.next() }
        }

    private fun loadAllEntityNodes(conn: Connection): LinkedHashMap<Long, ReconcileEntityNode> {
        val nodes = LinkedHashMap<Long, ReconcileEntityNode>()
        val sql =
            "SELECT id, media_type, provider_guid, norm_title, norm_parent_title, year, parent_entity_id " +
                "FROM media_entities ORDER BY id ASC"
        conn.prepareStatement(sql).use { stmt ->
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = rs.getLong(1)
                    val guids = LinkedHashSet<String>(2)
                    MediaProviderGuid.normalize(rs.getString(3))?.let { guids += it }
                    nodes[id] =
                        ReconcileEntityNode(
                            id = id,
                            mediaType = rs.getString(2),
                            normTitle = rs.getString(4),
                            normParentTitle = rs.getString(5),
                            year = (rs.getObject(6) as? Number)?.toInt(),
                            parentEntityId = (rs.getObject(7) as? Number)?.toLong(),
                            guids = guids,
                        )
                }
            }
        }
        return nodes
    }

    private fun enrichNodeGuidsFromCache(
        conn: Connection,
        nodesById: Map<Long, ReconcileEntityNode>,
    ) {
        var cursor: Pair<String, String>? = null
        while (true) {
            val next = readCacheGuidBatch(conn, nodesById, cursor) ?: break
            cursor = next
        }
    }

    private fun readCacheGuidBatch(
        conn: Connection,
        nodesById: Map<Long, ReconcileEntityNode>,
        cursor: Pair<String, String>?,
    ): Pair<String, String>? {
        val whereClause =
            if (cursor != null) {
                "WHERE (m.server_id > ?) OR (m.server_id = ? AND m.rating_key > ?) "
            } else {
                ""
            }
        val sql =
            "SELECT m.server_id, m.rating_key, m.provider_guid, m.external_guids_json, " +
                "m.grandparent_provider_guid, mek.entity_id " +
                "FROM media_items_cache m " +
                "JOIN media_entity_keys mek ON mek.server_id = m.server_id AND mek.rating_key = m.rating_key " +
                "${whereClause}ORDER BY m.server_id ASC, m.rating_key ASC LIMIT $V64_CACHE_BATCH_SIZE"
        var count = 0
        var lastCursor: Pair<String, String>? = null
        conn.prepareStatement(sql).use { stmt ->
            if (cursor != null) {
                stmt.setString(1, cursor.first)
                stmt.setString(2, cursor.first)
                stmt.setString(3, cursor.second)
            }
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    count++
                    lastCursor = rs.getString(1) to rs.getString(2)
                    applyCacheRowGuids(rs, nodesById)
                }
            }
        }
        return if (count < V64_CACHE_BATCH_SIZE) null else lastCursor
    }

    private fun applyCacheRowGuids(
        rs: java.sql.ResultSet,
        nodesById: Map<Long, ReconcileEntityNode>,
    ) {
        val entityId = rs.getLong(6)
        val node = nodesById[entityId] ?: return
        MediaProviderGuid.normalize(rs.getString(3))?.let { node.guids += it }
        decodeExternalGuids(rs.getString(4)).forEach { node.guids += it }
        val gpGuid = MediaProviderGuid.normalize(rs.getString(5))
        if (gpGuid != null && node.parentEntityId != null) {
            nodesById[node.parentEntityId]?.guids?.add(gpGuid)
        }
    }

    private fun decodeExternalGuids(rawJson: String?): List<String> {
        val text = rawJson?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val parsed =
            try {
                MiruJson.decodeFromString<List<String>>(text)
            } catch (_: SerializationException) {
                return emptyList()
            } catch (_: IllegalArgumentException) {
                return emptyList()
            }
        return MediaProviderGuid.normalizeAll(parsed)
    }

    private fun computeTypeGroupMerges(
        nodes: List<ReconcileEntityNode>,
        useEpisodeParentKey: Boolean,
    ): Map<Long, Long> {
        if (nodes.size < 2) return emptyMap()
        val uf = EntityUnionFind()
        val byType = nodes.groupBy { it.mediaType }

        for ((mediaType, group) in byType) {
            if (group.size < 2) continue
            val nodeById = group.associateBy { it.id }

            // 1. Exact shared external GUID within the same media_type always links the same entity.
            val firstByGuid = HashMap<String, Long>(group.size)
            for (node in group) {
                for (g in node.guids) {
                    val existing = firstByGuid.putIfAbsent(g, node.id)
                    if (existing != null) {
                        uf.union(existing, node.id)
                    }
                }
            }

            // 2. Same normalized fallback tuple with mutually non-conflicting GUIDs across schemes.
            mergeNonConflictingBuckets(group.groupBy { it.fallbackKey }.values, nodeById, uf)

            // 3. Episodes sharing the same converged parent show entity + norm_title (handles "Show (US)" vs "Show").
            if (useEpisodeParentKey && mediaType == "episode") {
                val epBuckets =
                    group
                        .mapNotNull { node -> node.parentEntityId?.let { pid -> (pid to node.normTitle) to node } }
                        .groupBy({ it.first }, { it.second })
                        .values
                mergeNonConflictingBuckets(epBuckets, nodeById, uf)
            }
        }
        return uf.toMergeMap()
    }

    private fun mergeNonConflictingBuckets(
        buckets: Collection<List<ReconcileEntityNode>>,
        nodeById: Map<Long, ReconcileEntityNode>,
        uf: EntityUnionFind,
    ) {
        val rootGuidsCache = HashMap<Long, MutableSet<String>>()
        fun guidsForRoot(rootId: Long): MutableSet<String> =
            rootGuidsCache.getOrPut(rootId) {
                LinkedHashSet(nodeById[rootId]?.guids.orEmpty())
            }

        for (node in nodeById.values) {
            val root = uf.find(node.id)
            if (root != node.id) {
                guidsForRoot(root).addAll(node.guids)
            }
        }

        for (bucket in buckets) {
            if (bucket.size < 2) continue
            val distinctRoots = bucket.mapTo(LinkedHashSet()) { uf.find(it.id) }.sorted()
            if (distinctRoots.size < 2) continue
            if (!hasAnyPairwiseConflict(distinctRoots, ::guidsForRoot)) {
                val target = distinctRoots.first()
                val targetGuids = guidsForRoot(target)
                for (i in 1 until distinctRoots.size) {
                    val dup = distinctRoots[i]
                    val newRoot = uf.union(target, dup)
                    val dupGuids = guidsForRoot(dup)
                    if (newRoot == target) {
                        targetGuids.addAll(dupGuids)
                    } else {
                        guidsForRoot(newRoot).addAll(targetGuids)
                        guidsForRoot(newRoot).addAll(dupGuids)
                    }
                }
            }
        }
    }

    private fun hasAnyPairwiseConflict(
        roots: List<Long>,
        guidsForRoot: (Long) -> Set<String>,
    ): Boolean {
        for (i in roots.indices) {
            val guidsA = guidsForRoot(roots[i])
            if (guidsA.isEmpty()) continue
            for (j in i + 1 until roots.size) {
                if (guidsConflict(guidsA, guidsForRoot(roots[j]))) return true
            }
        }
        return false
    }

    private fun applyMergeMapToInMemoryNodes(
        nodesById: MutableMap<Long, ReconcileEntityNode>,
        mergeMap: Map<Long, Long>,
    ) {
        for ((dupId, survivorId) in mergeMap) {
            val dup = nodesById.remove(dupId) ?: continue
            val surv = nodesById[survivorId] ?: continue
            surv.guids.addAll(dup.guids)
            if (surv.parentEntityId == null && dup.parentEntityId != null && dup.parentEntityId != survivorId) {
                surv.parentEntityId = mergeMap[dup.parentEntityId] ?: dup.parentEntityId
            }
        }
        for (node in nodesById.values) {
            val pid = node.parentEntityId ?: continue
            mergeMap[pid]?.let { node.parentEntityId = it }
        }
    }
}
