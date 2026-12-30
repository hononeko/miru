package app.hononeko.miru.persistence

import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.exposed.HistoryMediaEntityInput
import app.hononeko.miru.persistence.exposed.MediaGraphStore
import org.flywaydb.core.api.MigrationVersion
import org.flywaydb.core.api.migration.Context
import org.flywaydb.core.api.migration.JavaMigration
import org.slf4j.LoggerFactory
import java.sql.Connection

private const val V59_CACHE_BATCH_SIZE = 2_000
private const val V59_DIM_BATCH_SIZE = 2_000

/**
 * Flyway `V59` Java migration: deterministically backfills `media_entities`, `media_entity_keys`,
 * and `history_media_dim.media_entity_id` from existing `media_items_cache` and `history_media_dim`
 * rows in bounded chunks.
 *
 * Works identically on SQLite and PostgreSQL and exits in O(1) on fresh or already-backfilled DBs.
 */
class BackfillMediaGraphMigration : JavaMigration {
    private val logger = LoggerFactory.getLogger(BackfillMediaGraphMigration::class.java)

    override fun getVersion(): MigrationVersion = MigrationVersion.fromVersion("59")

    override fun getDescription(): String = "backfill canonical media graph"

    override fun getChecksum(): Int? = null

    override fun canExecuteInTransaction(): Boolean = true

    override fun migrate(context: Context) {
        val conn = context.connection
        val nowMs = System.currentTimeMillis()
        val cacheCount = backfillFromMediaItemsCache(conn, nowMs)
        val dimCount = backfillFromHistoryMediaDim(conn, nowMs)
        if (cacheCount > 0 || dimCount > 0) {
            val dialect = SqlDialectOps.forConnection(conn)
            logger.info(
                "V59 backfilled canonical media graph (cacheItems={}, historyMediaDims={}, dialect={})",
                cacheCount,
                dimCount,
                dialect.dialect.name,
            )
        }
    }

    private fun backfillFromMediaItemsCache(
        conn: Connection,
        nowMs: Long,
    ): Int {
        if (!hasRows(conn, "SELECT 1 FROM media_items_cache LIMIT 1")) return 0
        var lastServerId: String? = null
        var lastRatingKey: String? = null
        var total = 0

        while (true) {
            val batch = loadCacheBatch(conn, lastServerId, lastRatingKey)
            if (batch.isEmpty()) break
            MediaGraphStore.syncFromCacheItems(
                conn,
                batch,
                nowMs = nowMs,
                hasGuidsTable = false,
                hasMediaRequestsTable = false,
                hasReportedIssuesTable = false,
            )
            total += batch.size
            val last = batch.last()
            lastServerId = last.serverId
            lastRatingKey = last.ratingKey
            if (batch.size < V59_CACHE_BATCH_SIZE) break
        }
        return total
    }

    private fun backfillFromHistoryMediaDim(
        conn: Connection,
        nowMs: Long,
    ): Int {
        if (!hasRows(conn, "SELECT 1 FROM history_media_dim WHERE media_entity_id IS NULL LIMIT 1")) return 0
        var lastId = 0L
        var total = 0

        while (true) {
            val batch = loadUnlinkedDimBatch(conn, lastId)
            if (batch.isEmpty()) break

            val inputs = batch.map { it.second }
            val entityIdsByFp =
                MediaGraphStore.resolveEntitiesForHistoryMedia(
                    conn,
                    inputs,
                    nowMs = nowMs,
                    hasGuidsTable = false,
                    hasMediaRequestsTable = false,
                    hasReportedIssuesTable = false,
                )
            conn.prepareStatement("UPDATE history_media_dim SET media_entity_id = ? WHERE id = ?").use { stmt ->
                var pending = 0
                for ((dimId, input) in batch) {
                    val entityId = entityIdsByFp[input.fingerprint] ?: continue
                    stmt.setLong(1, entityId)
                    stmt.setLong(2, dimId)
                    stmt.addBatch()
                    pending++
                }
                if (pending > 0) {
                    stmt.executeBatch()
                }
            }
            total += batch.size
            lastId = batch.last().first
            if (batch.size < V59_DIM_BATCH_SIZE) break
        }
        return total
    }

    private fun hasRows(
        conn: Connection,
        sql: String,
    ): Boolean =
        conn.prepareStatement(sql).use { stmt ->
            stmt.executeQuery().use { rs -> rs.next() }
        }

    private fun loadCacheBatch(
        conn: Connection,
        lastServerId: String?,
        lastRatingKey: String?,
    ): List<MediaItemCacheRecord> {
        val whereClause =
            if (lastServerId != null && lastRatingKey != null) {
                "WHERE (server_id > ?) OR (server_id = ? AND rating_key > ?) "
            } else {
                ""
            }
        val sql =
            "SELECT server_id, rating_key, section_key, media_type, title, parent_title, grandparent_title, " +
                "year, thumb_path, duration_ms, added_at_ms, updated_at_ms, grandparent_rating_key, " +
                "provider_guid, grandparent_provider_guid " +
                "FROM media_items_cache " +
                "${whereClause}ORDER BY server_id ASC, rating_key ASC LIMIT $V59_CACHE_BATCH_SIZE"
        val rows = ArrayList<MediaItemCacheRecord>(minOf(V59_CACHE_BATCH_SIZE, 256))
        conn.prepareStatement(sql).use { stmt ->
            if (lastServerId != null && lastRatingKey != null) {
                stmt.setString(1, lastServerId)
                stmt.setString(2, lastServerId)
                stmt.setString(3, lastRatingKey)
            }
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    rows +=
                        MediaItemCacheRecord(
                            serverId = rs.getString(1),
                            ratingKey = rs.getString(2),
                            sectionKey = rs.getString(3),
                            mediaType = rs.getString(4),
                            title = rs.getString(5),
                            parentTitle = rs.getString(6),
                            grandparentTitle = rs.getString(7),
                            year = (rs.getObject(8) as? Number)?.toInt(),
                            thumbPath = rs.getString(9),
                            durationMs = (rs.getObject(10) as? Number)?.toLong(),
                            addedAtMs = rs.getLong(11),
                            updatedAtMs = rs.getLong(12),
                            grandparentRatingKey = rs.getString(13),
                            providerGuid = rs.getString(14),
                            grandparentProviderGuid = rs.getString(15),
                        )
                }
            }
        }
        return rows
    }

    private fun loadUnlinkedDimBatch(
        conn: Connection,
        lastId: Long,
    ): List<Pair<Long, HistoryMediaEntityInput>> {
        val sql =
            "SELECT id, fingerprint, server_id, rating_key, media_type, title, grandparent_title, year, thumb_path " +
                "FROM history_media_dim " +
                "WHERE id > ? AND media_entity_id IS NULL " +
                "ORDER BY id ASC LIMIT $V59_DIM_BATCH_SIZE"
        val rows = ArrayList<Pair<Long, HistoryMediaEntityInput>>(minOf(V59_DIM_BATCH_SIZE, 256))
        conn.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, lastId)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = rs.getLong(1)
                    rows +=
                        id to
                            HistoryMediaEntityInput(
                                fingerprint = rs.getString(2),
                                serverId = rs.getString(3),
                                ratingKey = rs.getString(4),
                                mediaType = rs.getString(5),
                                title = rs.getString(6),
                                grandparentTitle = rs.getString(7),
                                year = (rs.getObject(8) as? Number)?.toInt(),
                                thumbPath = rs.getString(9),
                            )
                }
            }
        }
        return rows
    }
}
