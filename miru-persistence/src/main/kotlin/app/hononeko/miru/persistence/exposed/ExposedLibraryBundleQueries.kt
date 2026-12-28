package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.BundleHygieneSummaryRecord
import app.hononeko.miru.persistence.model.BundleServerWatchShareRecord
import app.hononeko.miru.persistence.model.BundleStorageRoiBucketRecord
import app.hononeko.miru.persistence.model.BundleStorageRoiQueryResult
import app.hononeko.miru.persistence.model.BundledLibrarySummaryRecord
import app.hononeko.miru.persistence.model.BundledRecentMediaItemRecord
import app.hononeko.miru.persistence.model.BundledStaleMediaItemRecord
import app.hononeko.miru.persistence.model.BundledStaleMediaReportRecord
import app.hononeko.miru.persistence.model.LibraryBundleOverlapPairRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.StaleMediaSort
import arrow.core.Either
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.ResultSet

/**
 * Dual-DB (SQLite + PostgreSQL) Canonical Media Graph aggregation queries for Cross-Server Library Bundles.
 *
 * Every bundled query deduplicates items via:
 *   `item_key = COALESCE('e:' || CAST(mek.entity_id AS TEXT), 'k:' || m.server_id || ':' || m.rating_key)`
 * so items matched across Plex/Jellyfin/Silo collapse onto one canonical disk footprint while plays across
 * all member servers sum cleanly with strictly zero play fan-out.
 */
internal class ExposedLibraryBundleQueries(
    private val readDatabase: Database,
) {
    suspend fun summarizeBundledCatalog(
        bundleSpecs: List<Triple<String, String, Set<Pair<String, String>>>>,
    ): Either<MiruError.PersistenceError, Map<String, BundledLibrarySummaryRecord>> =
        readDatabase.exposedReadQuery("library_bundle_summarize_catalog") {
            val nonEmpty = bundleSpecs.filter { it.third.isNotEmpty() }
            if (nonEmpty.isEmpty()) return@exposedReadQuery emptyMap()
            val results = LinkedHashMap<String, BundledLibrarySummaryRecord>(nonEmpty.size)
            nonEmpty.forEach { (bundleId, _, _) -> results[bundleId] = emptyCatalogSummary(bundleId) }
            val (batchedChunks, oversized) = packWholeBundles(nonEmpty) { it.third.size }
            for (chunk in batchedChunks) {
                results.putAll(
                    if (chunk.size == 1) {
                        val (id, type, members) = chunk.single()
                        executeCatalogSummaryQuery(id, type, members, batchSpecs = null)
                    } else {
                        executeCatalogSummaryQuery("", "", emptySet(), batchSpecs = chunk)
                    },
                )
            }
            for ((id, type, members) in oversized) {
                results.putAll(executeCatalogSummaryQuery(id, type, members, batchSpecs = null))
            }
            results
        }

    private fun JdbcTransaction.executeCatalogSummaryQuery(
        singleBundleId: String,
        singleSectionType: String,
        singleMembers: Set<Pair<String, String>>,
        batchSpecs: List<Triple<String, String, Set<Pair<String, String>>>>?,
    ): Map<String, BundledLibrarySummaryRecord> {
        val args = ArrayList<Pair<IColumnType<*>, Any?>>()
        val cteSql: String
        val sourceSql: String
        val groupBySql: String
        val whereSql: String
        val bundleIdSelect: String
        val isHierExpr: String
        if (batchSpecs != null) {
            val memberRows = ArrayList<String>()
            for ((bundleId, sectionType, members) in batchSpecs) {
                val hier = if (isHierarchicalType(sectionType)) 1 else 0
                for ((serverId, sectionKey) in members) {
                    args +=
                        listOf(
                            TextColumnType() to bundleId,
                            TextColumnType() to serverId,
                            TextColumnType() to sectionKey,
                            IntegerColumnType() to hier,
                        )
                    memberRows +=
                        "SELECT CAST(? AS TEXT) AS bundle_id, CAST(? AS TEXT) AS server_id, " +
                        "CAST(? AS TEXT) AS section_key, CAST(? AS INTEGER) AS is_hierarchical"
                }
            }
            cteSql = "bundle_members AS (${memberRows.joinToString(" UNION ALL ")}),\n"
            sourceSql = "bundle_members bm JOIN media_items_cache m ON m.server_id = bm.server_id AND m.section_key = bm.section_key"
            whereSql = ""
            groupBySql = "bm.bundle_id, $ITEM_KEY_EXPR"
            bundleIdSelect = "bm.bundle_id"
            isHierExpr = "MAX(bm.is_hierarchical)"
        } else {
            val (memberPredicate, memberArgs) = buildMemberPairPredicate("m", singleMembers)
            args += TextColumnType() to singleBundleId
            args += memberArgs
            cteSql = ""
            sourceSql = "media_items_cache m"
            whereSql = "WHERE $memberPredicate"
            groupBySql = ITEM_KEY_EXPR
            bundleIdSelect = "CAST(? AS TEXT) AS bundle_id"
            isHierExpr = if (isHierarchicalType(singleSectionType)) "1" else "0"
        }
        val sql =
            """
            WITH ${cteSql}deduped AS (
                SELECT
                    $bundleIdSelect, $isHierExpr AS is_hierarchical, $ITEM_KEY_EXPR AS item_key,
                    MAX(CASE WHEN m.file_size_bytes > 0 THEN m.file_size_bytes ELSE 0 END) AS size_bytes,
                    MAX(CASE WHEN m.duration_ms > 0 THEN m.duration_ms ELSE 0 END) AS duration_ms,
                    MIN(CASE WHEN mek.entity_id IS NULL THEN 1 ELSE 0 END) AS is_unmatched,
                    MAX(me.parent_entity_id) AS parent_entity_id,
                    MAX(COALESCE(NULLIF(TRIM(m.grandparent_title), ''), NULLIF(TRIM(m.parent_title), ''))) AS fallback_parent_title,
                    MAX(NULLIF(TRIM(m.parent_title), '')) AS child_title, MAX(m.updated_at_ms) AS max_updated_at_ms
                FROM $sourceSql
                LEFT JOIN media_entity_keys mek ON mek.server_id = m.server_id AND mek.rating_key = m.rating_key
                LEFT JOIN media_entities me ON me.id = mek.entity_id
                $whereSql
                GROUP BY $groupBySql
            )
            SELECT
                bundle_id,
                CASE WHEN MAX(is_hierarchical) = 1 THEN COUNT(DISTINCT COALESCE('e:' || CAST(parent_entity_id AS TEXT),
                    't:' || LOWER(COALESCE(fallback_parent_title, item_key)))) ELSE COUNT(*) END AS item_count,
                CASE WHEN MAX(is_hierarchical) = 1 THEN COUNT(DISTINCT COALESCE('e:' || CAST(parent_entity_id AS TEXT),
                    't:' || LOWER(COALESCE(fallback_parent_title, ''))) || '|' || LOWER(COALESCE(child_title, '')))
                    ELSE 0 END AS child_count,
                COUNT(*) AS leaf_count, COALESCE(SUM(size_bytes), 0) AS total_size_bytes,
                COALESCE(SUM(duration_ms), 0) AS total_duration_ms,
                COALESCE(SUM(is_unmatched), 0) AS unmatched_item_count, MAX(max_updated_at_ms) AS last_synced_at_ms
            FROM deduped GROUP BY bundle_id
            """.trimIndent()
        val out = LinkedHashMap<String, BundledLibrarySummaryRecord>()
        exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val id = rs.getString("bundle_id")
                val rawSynced = rs.getLong("last_synced_at_ms")
                out[id] =
                    BundledLibrarySummaryRecord(
                        bundleId = id, itemCount = rs.getInt("item_count"), childCount = rs.getInt("child_count"),
                        leafCount = rs.getInt("leaf_count"), totalSizeBytes = rs.getLong("total_size_bytes"),
                        totalDurationMs = rs.getLong("total_duration_ms"),
                        unmatchedItemCount = rs.getInt("unmatched_item_count"),
                        lastSyncedAtMs = if (rs.wasNull()) null else rawSynced,
                    )
            }
        }
        return out
    }

    private fun isHierarchicalType(sectionType: String): Boolean =
        sectionType.equals("show", ignoreCase = true) || sectionType.equals("artist", ignoreCase = true)

    suspend fun summarizeBundleStorageRoi(
        members: Set<Pair<String, String>>,
        fromMs: Long?,
    ): Either<MiruError.PersistenceError, BundleStorageRoiQueryResult> =
        readDatabase.exposedReadQuery("library_bundle_summarize_storage_roi") {
            if (members.isEmpty()) {
                return@exposedReadQuery BundleStorageRoiQueryResult(emptyList(), emptyList())
            }
            val buckets = queryBundleRoiBuckets(members, fromMs)
            val shares = queryBundleServerWatchShares(members, fromMs)
            BundleStorageRoiQueryResult(buckets = buckets, serverShares = shares)
        }

    private fun JdbcTransaction.queryBundleRoiBuckets(
        members: Set<Pair<String, String>>,
        fromMs: Long?,
    ): List<BundleStorageRoiBucketRecord> {
        val args = mutableListOf<Pair<IColumnType<*>, Any?>>()
        val (memberPredicate, memberArgs) = buildMemberPairPredicate("m", members)
        args += memberArgs

        val videoTranscodeExpr =
            "LOWER(COALESCE(NULLIF(TRIM(sp.video_decision), ''), sp.stream_decision, '')) = 'transcode'"
        val downscaledExpr =
            "$videoTranscodeExpr AND (${resolutionRankSql("sp.video_resolution")}) > " +
                "(${resolutionRankSql("sp.transcode_video_resolution")})"
        val windowFilter = if (fromMs != null) "ph.stopped_at_ms >= ? AND " else ""
        val windowPlayExpr =
            if (fromMs != null) {
                repeat(4) { args += LongColumnType() to fromMs }
                "SUM(CASE WHEN ph.stopped_at_ms >= ? THEN 1 ELSE 0 END)"
            } else {
                "COUNT(*)"
            }
        val watchDurationExpr =
            "COALESCE(SUM(CASE WHEN ${windowFilter}ph.watched_duration_sec > 0 " +
                "THEN ph.watched_duration_sec ELSE 0 END), 0)"
        val transcodePlayExpr = "SUM(CASE WHEN ${windowFilter}$videoTranscodeExpr THEN 1 ELSE 0 END)"
        val downscaledPlayExpr = "SUM(CASE WHEN ${windowFilter}$downscaledExpr THEN 1 ELSE 0 END)"

        val sql =
            """
            WITH bundle_items AS (
                SELECT
                    m.server_id,
                    m.rating_key,
                    m.file_size_bytes,
                    ${resolutionRankSql("m.video_resolution")} AS res_rank,
                    $ITEM_KEY_EXPR AS item_key
                FROM media_items_cache m
                LEFT JOIN media_entity_keys mek
                    ON mek.server_id = m.server_id AND mek.rating_key = m.rating_key
                WHERE $memberPredicate
            ),
            item_plays AS (
                SELECT
                    bi.item_key,
                    COUNT(*) AS all_time_play_count,
                    $windowPlayExpr AS window_play_count,
                    $watchDurationExpr AS watch_duration_sec,
                    $transcodePlayExpr AS video_transcode_play_count,
                    $downscaledPlayExpr AS downscaled_play_count
                FROM bundle_items bi
                JOIN playback_history ph
                    ON ph.server_id = bi.server_id AND ph.rating_key = bi.rating_key
                JOIN history_stream_profile_dim sp ON sp.id = ph.stream_profile_dim_id
                GROUP BY bi.item_key
            ),
            dedup_items AS (
                SELECT
                    item_key,
                    MAX(CASE WHEN file_size_bytes > 0 THEN file_size_bytes ELSE 0 END) AS size_bytes,
                    MAX(res_rank) AS best_res_rank
                FROM bundle_items
                GROUP BY item_key
            )
            SELECT
                d.best_res_rank,
                COUNT(*) AS item_count,
                COALESCE(SUM(d.size_bytes), 0) AS total_size_bytes,
                COALESCE(SUM(CASE WHEN COALESCE(p.window_play_count, 0) > 0 THEN d.size_bytes ELSE 0 END), 0) AS active_size_bytes,
                COALESCE(
                    SUM(
                        CASE
                            WHEN COALESCE(p.window_play_count, 0) = 0 AND COALESCE(p.all_time_play_count, 0) > 0
                            THEN d.size_bytes
                            ELSE 0
                        END
                    ),
                    0
                ) AS archive_size_bytes,
                COALESCE(
                    SUM(CASE WHEN COALESCE(p.all_time_play_count, 0) = 0 THEN d.size_bytes ELSE 0 END),
                    0
                ) AS never_played_size_bytes,
                COALESCE(SUM(COALESCE(p.window_play_count, 0)), 0) AS play_count,
                COALESCE(SUM(COALESCE(p.watch_duration_sec, 0)), 0) AS watch_duration_sec,
                COALESCE(SUM(COALESCE(p.video_transcode_play_count, 0)), 0) AS video_transcode_play_count,
                COALESCE(SUM(COALESCE(p.downscaled_play_count, 0)), 0) AS downscaled_play_count
            FROM dedup_items d
            LEFT JOIN item_plays p ON p.item_key = d.item_key
            GROUP BY d.best_res_rank
            ORDER BY COALESCE(d.best_res_rank, -1) DESC
            """.trimIndent()

        return exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            val buckets = mutableListOf<BundleStorageRoiBucketRecord>()
            while (rs.next()) {
                val rawRank = rs.getInt("best_res_rank")
                val rank = if (rs.wasNull()) null else rawRank
                val archiveBytes = rs.getLong("archive_size_bytes")
                val neverPlayedBytes = rs.getLong("never_played_size_bytes")
                buckets +=
                    BundleStorageRoiBucketRecord(
                        videoResolution = rankToResolutionLabel(rank),
                        itemCount = rs.getInt("item_count"),
                        totalSizeBytes = rs.getLong("total_size_bytes"),
                        activeSizeBytes = rs.getLong("active_size_bytes"),
                        archiveSizeBytes = archiveBytes,
                        neverPlayedSizeBytes = neverPlayedBytes,
                        dormantSizeBytes = archiveBytes + neverPlayedBytes,
                        playCount = rs.getLong("play_count"),
                        watchDurationSec = rs.getLong("watch_duration_sec"),
                        videoTranscodePlayCount = rs.getLong("video_transcode_play_count"),
                        downscaledPlayCount = rs.getLong("downscaled_play_count"),
                    )
            }
            buckets
        }.orEmpty()
    }

    private fun JdbcTransaction.queryBundleServerWatchShares(
        members: Set<Pair<String, String>>,
        fromMs: Long?,
    ): List<BundleServerWatchShareRecord> {
        val args = mutableListOf<Pair<IColumnType<*>, Any?>>()
        val (memberPredicate, memberArgs) = buildMemberPairPredicate("m", members)
        val serverIds = members.mapTo(LinkedHashSet()) { it.first }
        val serverPlaceholders = serverIds.joinToString(", ") { "?" }
        serverIds.forEach { args += TextColumnType() to it }
        val historyPredicates = mutableListOf("ph.server_id IN ($serverPlaceholders)")
        if (fromMs != null) {
            args += LongColumnType() to fromMs
            historyPredicates += "ph.stopped_at_ms >= ?"
        }
        val windowFilter = "WHERE ${historyPredicates.joinToString(" AND ")}"
        args += memberArgs

        val sql =
            """
            SELECT
                m.server_id,
                m.section_key,
                COUNT(*) AS item_count,
                COALESCE(SUM(CASE WHEN m.file_size_bytes > 0 THEN m.file_size_bytes ELSE 0 END), 0) AS total_size_bytes,
                COALESCE(SUM(COALESCE(p.play_count, 0)), 0) AS play_count,
                COALESCE(SUM(COALESCE(p.watch_duration_sec, 0)), 0) AS watch_duration_sec
            FROM media_items_cache m
            LEFT JOIN (
                SELECT
                    ph.server_id,
                    ph.rating_key,
                    COUNT(*) AS play_count,
                    COALESCE(SUM(CASE WHEN ph.watched_duration_sec > 0 THEN ph.watched_duration_sec ELSE 0 END), 0) AS watch_duration_sec
                FROM playback_history ph
                $windowFilter
                GROUP BY ph.server_id, ph.rating_key
            ) p ON p.server_id = m.server_id AND p.rating_key = m.rating_key
            WHERE $memberPredicate
            GROUP BY m.server_id, m.section_key
            ORDER BY watch_duration_sec DESC, play_count DESC, m.server_id ASC, m.section_key ASC
            """.trimIndent()

        return exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            val rows = mutableListOf<BundleServerWatchShareRecord>()
            while (rs.next()) {
                rows +=
                    BundleServerWatchShareRecord(
                        serverId = rs.getString("server_id"),
                        sectionKey = rs.getString("section_key"),
                        playCount = rs.getLong("play_count"),
                        watchDurationSec = rs.getLong("watch_duration_sec"),
                        itemCount = rs.getInt("item_count"),
                        totalSizeBytes = rs.getLong("total_size_bytes"),
                    )
            }
            rows
        }.orEmpty()
    }

    suspend fun summarizeBundledStaleMedia(
        bundleMembers: Map<String, Set<Pair<String, String>>>,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
    ): Either<MiruError.PersistenceError, Map<String, BundleHygieneSummaryRecord>> =
        readDatabase.exposedReadQuery("library_bundle_summarize_stale_media") {
            val nonEmpty = bundleMembers.entries.filter { it.value.isNotEmpty() }.map { it.key to it.value }
            if (nonEmpty.isEmpty()) return@exposedReadQuery emptyMap()
            val results = LinkedHashMap<String, BundleHygieneSummaryRecord>(nonEmpty.size)
            nonEmpty.forEach { (bundleId, _) -> results[bundleId] = BundleHygieneSummaryRecord(bundleId, 0, 0L, 0) }
            val (batchedChunks, oversized) = packWholeBundles(nonEmpty) { it.second.size }
            for (chunk in batchedChunks) {
                results.putAll(
                    if (chunk.size == 1) {
                        val (id, members) = chunk.single()
                        executeStaleSummaryQuery(id, members, null, unwatchedCutoffMs, neverPlayedOnly)
                    } else {
                        executeStaleSummaryQuery("", emptySet(), chunk, unwatchedCutoffMs, neverPlayedOnly)
                    },
                )
            }
            for ((id, members) in oversized) {
                results.putAll(executeStaleSummaryQuery(id, members, null, unwatchedCutoffMs, neverPlayedOnly))
            }
            results
        }

    private fun JdbcTransaction.executeStaleSummaryQuery(
        singleBundleId: String,
        singleMembers: Set<Pair<String, String>>,
        batchEntries: List<Pair<String, Set<Pair<String, String>>>>?,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
    ): Map<String, BundleHygieneSummaryRecord> {
        val args = ArrayList<Pair<IColumnType<*>, Any?>>()
        val cteSql: String
        val sourceSql: String
        val whereSql: String
        val bundleIdSelect: String
        if (batchEntries != null) {
            val memberRows = ArrayList<String>()
            for ((bundleId, members) in batchEntries) {
                for ((serverId, sectionKey) in members) {
                    args += listOf(TextColumnType() to bundleId, TextColumnType() to serverId, TextColumnType() to sectionKey)
                    memberRows += "SELECT CAST(? AS TEXT) AS bundle_id, CAST(? AS TEXT) AS server_id, CAST(? AS TEXT) AS section_key"
                }
            }
            cteSql = "bundle_members AS (${memberRows.joinToString(" UNION ALL ")}),\n"
            sourceSql = "bundle_members bm JOIN media_items_cache m ON m.server_id = bm.server_id AND m.section_key = bm.section_key"
            whereSql = ""
            bundleIdSelect = "bm.bundle_id"
        } else {
            val (memberPredicate, memberArgs) = buildMemberPairPredicate("m", singleMembers)
            args += TextColumnType() to singleBundleId
            args += memberArgs
            cteSql = ""
            sourceSql = "media_items_cache m"
            whereSql = "WHERE $memberPredicate"
            bundleIdSelect = "CAST(? AS TEXT) AS bundle_id"
        }
        val stalePredicate =
            when {
                neverPlayedOnly -> "(p.play_count IS NULL OR p.play_count = 0 OR p.last_played_at_ms IS NULL)"
                unwatchedCutoffMs != null -> {
                    args += LongColumnType() to unwatchedCutoffMs
                    "(p.last_played_at_ms IS NULL OR p.last_played_at_ms <= ?)"
                }
                else -> "(p.last_played_at_ms IS NULL)"
            }
        val sql =
            """
            WITH ${cteSql}bundle_items AS (
                SELECT $bundleIdSelect, m.server_id, m.rating_key, m.file_size_bytes, $ITEM_KEY_EXPR AS item_key
                FROM $sourceSql
                LEFT JOIN media_entity_keys mek ON mek.server_id = m.server_id AND mek.rating_key = m.rating_key
                $whereSql
            ),
            item_plays AS (
                SELECT bi.bundle_id, bi.item_key, COUNT(*) AS play_count, MAX(ph.stopped_at_ms) AS last_played_at_ms
                FROM bundle_items bi JOIN playback_history ph ON ph.server_id = bi.server_id AND ph.rating_key = bi.rating_key
                GROUP BY bi.bundle_id, bi.item_key
            ),
            dedup_items AS (
                SELECT bundle_id, item_key, MAX(CASE WHEN file_size_bytes > 0 THEN file_size_bytes ELSE 0 END) AS size_bytes
                FROM bundle_items GROUP BY bundle_id, item_key
            )
            SELECT
                d.bundle_id, COUNT(*) AS stale_count, COALESCE(SUM(d.size_bytes), 0) AS reclaimable_bytes,
                COALESCE(SUM(CASE WHEN p.play_count IS NULL OR p.play_count = 0 OR p.last_played_at_ms IS NULL THEN 1 ELSE 0 END), 0)
                    AS never_played_count
            FROM dedup_items d LEFT JOIN item_plays p ON p.bundle_id = d.bundle_id AND p.item_key = d.item_key
            WHERE $stalePredicate GROUP BY d.bundle_id
            """.trimIndent()
        val out = LinkedHashMap<String, BundleHygieneSummaryRecord>()
        exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val id = rs.getString("bundle_id")
                out[id] =
                    BundleHygieneSummaryRecord(
                        id, rs.getInt("stale_count"), rs.getLong("reclaimable_bytes"), rs.getInt("never_played_count"),
                    )
            }
        }
        return out
    }

    private fun <T> packWholeBundles(
        items: List<T>,
        memberCount: (T) -> Int,
    ): Pair<List<List<T>>, List<T>> {
        val chunks = ArrayList<List<T>>()
        val oversized = ArrayList<T>()
        val current = ArrayList<T>()
        var currentMembers = 0
        for (item in items) {
            val count = memberCount(item)
            if (count > MAX_BATCHED_MEMBER_PAIRS) {
                oversized += item
                continue
            }
            if (current.isNotEmpty() && currentMembers + count > MAX_BATCHED_MEMBER_PAIRS) {
                chunks += current.toList()
                current.clear()
                currentMembers = 0
            }
            current += item
            currentMembers += count
        }
        if (current.isNotEmpty()) chunks += current.toList()
        return chunks to oversized
    }

    suspend fun findBundledStaleMedia(
        members: Set<Pair<String, String>>,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
        sort: StaleMediaSort,
        limit: Int,
        offset: Int,
    ): Either<MiruError.PersistenceError, BundledStaleMediaReportRecord> =
        readDatabase.exposedReadQuery("library_bundle_find_stale_media") {
            val emptyReport = BundledStaleMediaReportRecord(emptyList(), 0, 0L, 0)
            if (members.isEmpty()) return@exposedReadQuery emptyReport

            val safeLimit = limit.coerceAtLeast(0)
            val safeOffset = offset.coerceAtLeast(0)
            val (memberPredicate, memberArgs) = buildMemberPairPredicate("m", members)
            val filterArgs = memberArgs.toMutableList()
            val stalePredicate =
                when {
                    neverPlayedOnly -> "(p.play_count IS NULL OR p.play_count = 0 OR p.last_played_at_ms IS NULL)"
                    unwatchedCutoffMs != null -> {
                        filterArgs += LongColumnType() to unwatchedCutoffMs
                        "(p.last_played_at_ms IS NULL OR p.last_played_at_ms <= ?)"
                    }
                    else -> "(p.last_played_at_ms IS NULL)"
                }

            val orderByClause = bundledStaleOrderByClause(sort)
            val sql = buildBundledStaleMediaSql(memberPredicate, stalePredicate, orderByClause)

            val pageArgs = filterArgs + (IntegerColumnType() to maxOf(safeLimit, 1)) + (IntegerColumnType() to safeOffset)
            val rows = mutableListOf<Pair<String, BundledStaleMediaItemRecord>>()
            var totalStaleCount = 0
            var totalReclaimableBytes = 0L
            var neverPlayedCount = 0
            exec(sql, args = pageArgs, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    if (rows.isEmpty()) {
                        totalStaleCount = rs.getInt("total_stale_count")
                        totalReclaimableBytes = rs.getLong("total_reclaimable_bytes")
                        neverPlayedCount = rs.getInt("never_played_count")
                    }
                    val itemKey = rs.getString("item_key")
                    val rawLastPlayed = rs.getLong("last_played_at_ms")
                    val lastPlayedAtMs = if (rs.wasNull()) null else rawLastPlayed
                    val record = rs.toMediaItemCacheRecord()
                    rows +=
                        itemKey to
                        BundledStaleMediaItemRecord(
                            item = record,
                            serverIds = listOf(record.serverId),
                            lastPlayedAtMs = lastPlayedAtMs,
                            playCount = rs.getLong("play_count"),
                        )
                }
            }

            if (safeOffset > 0 && rows.isEmpty() && totalStaleCount == 0) {
                val summaryArgs = filterArgs + (IntegerColumnType() to 1) + (IntegerColumnType() to 0)
                exec(sql, args = summaryArgs, explicitStatementType = StatementType.SELECT) { rs ->
                    if (rs.next()) {
                        totalStaleCount = rs.getInt("total_stale_count")
                        totalReclaimableBytes = rs.getLong("total_reclaimable_bytes")
                        neverPlayedCount = rs.getInt("never_played_count")
                    }
                }
                return@exposedReadQuery BundledStaleMediaReportRecord(
                    items = emptyList(),
                    totalStaleCount = totalStaleCount,
                    totalReclaimableBytes = totalReclaimableBytes,
                    neverPlayedCount = neverPlayedCount,
                )
            }

            if (safeLimit == 0 || rows.isEmpty()) {
                return@exposedReadQuery BundledStaleMediaReportRecord(
                    items = emptyList(),
                    totalStaleCount = totalStaleCount,
                    totalReclaimableBytes = totalReclaimableBytes,
                    neverPlayedCount = neverPlayedCount,
                )
            }

            val serversByItemKey = fetchHoldingServersByItemKey(members, rows.map { it.first }.toSet())
            val enriched =
                rows.map { (itemKey, entry) ->
                    entry.copy(serverIds = serversByItemKey[itemKey] ?: entry.serverIds)
                }
            BundledStaleMediaReportRecord(
                items = enriched,
                totalStaleCount = totalStaleCount,
                totalReclaimableBytes = totalReclaimableBytes,
                neverPlayedCount = neverPlayedCount,
            )
        }

    suspend fun findBundledRecentlyAdded(
        standaloneSections: Set<Pair<String, String>>,
        bundleMembersByBundleId: Map<String, Set<Pair<String, String>>>,
        limit: Int,
        includeHoldingServers: Boolean = true,
    ): Either<MiruError.PersistenceError, List<BundledRecentMediaItemRecord>> =
        readDatabase.exposedReadQuery("library_bundle_find_recently_added") {
            val safeLimit = limit.coerceAtLeast(0)
            if (safeLimit == 0) return@exposedReadQuery emptyList()

            val bundleByMember = LinkedHashMap<Pair<String, String>, String>()
            for ((bundleId, members) in bundleMembersByBundleId) {
                for (member in members) {
                    bundleByMember[member] = bundleId
                }
            }
            val allMembers = LinkedHashSet<Pair<String, String>>(standaloneSections.size + bundleByMember.size)
            allMembers += standaloneSections
            allMembers += bundleByMember.keys
            if (allMembers.isEmpty()) return@exposedReadQuery emptyList()

            val winnersByPartitionKey = LinkedHashMap<String, RecentWinner>()
            val bundledSectionStates = LinkedHashMap<Pair<String, String>, BundledSectionFetchState>()

            val initialRows = fetchPerSectionRecentCandidates(allMembers.toList(), safeLimit)
            recordRecentCandidates(
                candidates = initialRows,
                bundleByMember = bundleByMember,
                winnersByPartitionKey = winnersByPartitionKey,
                bundledSectionStates = bundledSectionStates,
                batchLimit = safeLimit,
            )

            refillBundledSectionsIfNeeded(
                bundleByMember = bundleByMember,
                winnersByPartitionKey = winnersByPartitionKey,
                bundledSectionStates = bundledSectionStates,
                safeLimit = safeLimit,
            )

            if (winnersByPartitionKey.isEmpty()) return@exposedReadQuery emptyList()

            val topWinners =
                winnersByPartitionKey.values
                    .sortedWith(RECENT_WINNER_COMPARATOR)
                    .take(safeLimit)

            val holdingByBundleAndEntity =
                if (includeHoldingServers) {
                    loadHoldingServersForRecentWinners(topWinners, bundleMembersByBundleId)
                } else {
                    emptyMap()
                }

            topWinners.map { winner ->
                val serverIds =
                    if (includeHoldingServers && winner.bundleId != null && winner.entityId != null) {
                        holdingByBundleAndEntity[winner.bundleId to winner.entityId] ?: listOf(winner.record.serverId)
                    } else {
                        listOf(winner.record.serverId)
                    }
                BundledRecentMediaItemRecord(
                    item = winner.record,
                    bundleId = winner.bundleId,
                    serverIds = serverIds,
                )
            }
        }

    private fun JdbcTransaction.fetchPerSectionRecentCandidates(
        members: List<Pair<String, String>>,
        perSectionLimit: Int,
    ): List<RecentCandidateRow> {
        val candidates = ArrayList<RecentCandidateRow>(members.size * perSectionLimit)
        for (chunk in members.chunked(RECENT_UNION_CHUNK_SIZE)) {
            val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size * 3)
            val branches =
                chunk.mapIndexed { idx, (serverId, sectionKey) ->
                    args += TextColumnType() to serverId
                    args += TextColumnType() to sectionKey
                    args += IntegerColumnType() to perSectionLimit
                    """
                    SELECT * FROM (
                        SELECT
                            $RECENT_CACHE_SELECT_COLUMNS
                        FROM media_items_cache m
                        WHERE m.server_id = ? AND m.section_key = ?
                        ORDER BY m.added_at_ms DESC, m.rating_key ASC
                        LIMIT ?
                    ) AS s$idx
                    """.trimIndent()
                }
            val sql =
                """
                WITH candidates AS (
                    ${branches.joinToString("\nUNION ALL\n")}
                )
                SELECT
                    $RECENT_CANDIDATE_SELECT_COLUMNS,
                    mek.entity_id
                FROM candidates c
                LEFT JOIN media_entity_keys mek
                    ON mek.server_id = c.server_id AND mek.rating_key = c.rating_key
                """.trimIndent()
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    val rawEntityId = rs.getLong("entity_id")
                    val entityId = if (rs.wasNull()) null else rawEntityId
                    candidates += RecentCandidateRow(record = rs.toMediaItemCacheRecord(), entityId = entityId)
                }
            }
        }
        return candidates
    }

    private fun JdbcTransaction.fetchSectionRecentContinuation(
        serverId: String,
        sectionKey: String,
        cursor: MediaItemCacheRecord,
        batchLimit: Int,
    ): List<RecentCandidateRow> {
        val args =
            listOf<Pair<IColumnType<*>, Any?>>(
                TextColumnType() to serverId,
                TextColumnType() to sectionKey,
                LongColumnType() to cursor.addedAtMs,
                LongColumnType() to cursor.addedAtMs,
                TextColumnType() to cursor.ratingKey,
                IntegerColumnType() to batchLimit,
            )
        val sql =
            """
            SELECT
                $RECENT_CANDIDATE_SELECT_COLUMNS,
                mek.entity_id
            FROM (
                SELECT
                    $RECENT_CACHE_SELECT_COLUMNS
                FROM media_items_cache m
                WHERE m.server_id = ?
                  AND m.section_key = ?
                  AND m.added_at_ms <= ?
                  AND (m.added_at_ms < ? OR m.rating_key > ?)
                ORDER BY m.added_at_ms DESC, m.rating_key ASC
                LIMIT ?
            ) AS c
            LEFT JOIN media_entity_keys mek
                ON mek.server_id = c.server_id AND mek.rating_key = c.rating_key
            """.trimIndent()
        val rows = ArrayList<RecentCandidateRow>(batchLimit)
        exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val rawEntityId = rs.getLong("entity_id")
                val entityId = if (rs.wasNull()) null else rawEntityId
                rows += RecentCandidateRow(record = rs.toMediaItemCacheRecord(), entityId = entityId)
            }
        }
        return rows
    }

    private fun recordRecentCandidates(
        candidates: List<RecentCandidateRow>,
        bundleByMember: Map<Pair<String, String>, String>,
        winnersByPartitionKey: MutableMap<String, RecentWinner>,
        bundledSectionStates: MutableMap<Pair<String, String>, BundledSectionFetchState>,
        batchLimit: Int,
    ) {
        val batchCountBySection = HashMap<Pair<String, String>, Int>()
        val oldestBySection = HashMap<Pair<String, String>, MediaItemCacheRecord>()
        for (candidate in candidates) {
            val record = candidate.record
            val member = record.serverId to record.sectionKey
            val bundleId = bundleByMember[member]
            val itemKey = candidate.itemKey
            val partitionKey =
                if (bundleId != null) {
                    "b:$bundleId:$itemKey"
                } else {
                    "s:${record.serverId}:${record.sectionKey}:${record.ratingKey}"
                }
            val existing = winnersByPartitionKey[partitionKey]
            if (existing == null || RECENT_RECORD_COMPARATOR.compare(record, existing.record) < 0) {
                winnersByPartitionKey[partitionKey] =
                    RecentWinner(
                        bundleId = bundleId,
                        entityId = candidate.entityId,
                        record = record,
                    )
            }
            if (bundleId != null) {
                batchCountBySection[member] = (batchCountBySection[member] ?: 0) + 1
                val prevOldest = oldestBySection[member]
                if (prevOldest == null || RECENT_RECORD_COMPARATOR.compare(record, prevOldest) > 0) {
                    oldestBySection[member] = record
                }
                val state = bundledSectionStates.getOrPut(member) { BundledSectionFetchState() }
                state.distinctItemKeys.add(itemKey)
            }
        }
        for ((member, count) in batchCountBySection) {
            val state = bundledSectionStates.getValue(member)
            state.lastBatchCount = count
            state.lastBatchLimit = batchLimit
            state.lastRecord = oldestBySection[member]
        }
    }

    private fun JdbcTransaction.refillBundledSectionsIfNeeded(
        bundleByMember: Map<Pair<String, String>, String>,
        winnersByPartitionKey: MutableMap<String, RecentWinner>,
        bundledSectionStates: MutableMap<Pair<String, String>, BundledSectionFetchState>,
        safeLimit: Int,
    ) {
        while (true) {
            val globalCutoff =
                if (winnersByPartitionKey.size >= safeLimit) {
                    winnersByPartitionKey.values
                        .sortedWith(RECENT_WINNER_COMPARATOR)[safeLimit - 1]
                        .record
                } else {
                    null
                }
            val toRefill =
                bundledSectionStates.entries.filter { (_, state) ->
                    val cursor = state.lastRecord ?: return@filter false
                    state.lastBatchCount >= state.lastBatchLimit &&
                        state.distinctItemKeys.size < safeLimit &&
                        (globalCutoff == null || RECENT_RECORD_COMPARATOR.compare(cursor, globalCutoff) < 0)
                }
            if (toRefill.isEmpty()) return

            for ((member, state) in toRefill) {
                val cursor = state.lastRecord ?: continue
                val nextLimit = (state.lastBatchLimit * 2).coerceAtMost(MAX_RECENT_REFILL_BATCH)
                val more =
                    fetchSectionRecentContinuation(
                        serverId = member.first,
                        sectionKey = member.second,
                        cursor = cursor,
                        batchLimit = nextLimit,
                    )
                if (more.isEmpty()) {
                    state.lastBatchCount = 0
                    continue
                }
                recordRecentCandidates(
                    candidates = more,
                    bundleByMember = bundleByMember,
                    winnersByPartitionKey = winnersByPartitionKey,
                    bundledSectionStates = bundledSectionStates,
                    batchLimit = nextLimit,
                )
            }
        }
    }

    private fun JdbcTransaction.loadHoldingServersForRecentWinners(
        winners: List<RecentWinner>,
        bundleMembersByBundleId: Map<String, Set<Pair<String, String>>>,
    ): Map<Pair<String, Long>, List<String>> {
        val entityIdsByBundle = LinkedHashMap<String, MutableSet<Long>>()
        for (winner in winners) {
            val bundleId = winner.bundleId ?: continue
            val entityId = winner.entityId ?: continue
            entityIdsByBundle.getOrPut(bundleId) { linkedSetOf() }.add(entityId)
        }
        if (entityIdsByBundle.isEmpty()) return emptyMap()

        val holdingByBundleAndEntity = HashMap<Pair<String, Long>, List<String>>()
        for ((bundleId, entityIds) in entityIdsByBundle) {
            val members = bundleMembersByBundleId[bundleId].orEmpty()
            if (members.isEmpty()) continue
            val serversByEntity = fetchHoldingServersByEntityIds(members, entityIds)
            for ((entityId, serverIds) in serversByEntity) {
                holdingByBundleAndEntity[bundleId to entityId] = serverIds
            }
        }
        return holdingByBundleAndEntity
    }

    private fun buildBundledStaleMediaSql(
        memberPredicate: String,
        stalePredicate: String,
        orderByClause: String,
    ): String =
        """
        WITH bundle_items AS (
            SELECT
                m.server_id,
                m.rating_key,
                m.section_key,
                m.media_type,
                m.title,
                m.parent_title,
                m.grandparent_title,
                m.year,
                m.thumb_path,
                m.duration_ms,
                m.file_size_bytes,
                m.video_resolution,
                m.video_codec,
                m.audio_codec,
                m.added_at_ms,
                m.updated_at_ms,
                $ITEM_KEY_EXPR AS item_key
            FROM media_items_cache m
            LEFT JOIN media_entity_keys mek
                ON mek.server_id = m.server_id AND mek.rating_key = m.rating_key
            WHERE $memberPredicate
        ),
        item_plays AS (
            SELECT
                bi.item_key,
                COUNT(*) AS play_count,
                MAX(ph.stopped_at_ms) AS last_played_at_ms
            FROM bundle_items bi
            JOIN playback_history ph
                ON ph.server_id = bi.server_id AND ph.rating_key = bi.rating_key
            GROUP BY bi.item_key
        ),
        ranked_items AS (
            SELECT
                bi.*,
                ROW_NUMBER() OVER (
                    PARTITION BY bi.item_key
                    ORDER BY COALESCE(bi.file_size_bytes, 0) DESC, bi.added_at_ms DESC, bi.server_id ASC, bi.rating_key ASC
                ) AS rn,
                MAX(CASE WHEN bi.file_size_bytes > 0 THEN bi.file_size_bytes ELSE 0 END)
                    OVER (PARTITION BY bi.item_key) AS dedup_size_bytes
            FROM bundle_items bi
        )
        SELECT
            r.item_key,
            r.server_id,
            r.rating_key,
            r.section_key,
            r.media_type,
            r.title,
            r.parent_title,
            r.grandparent_title,
            r.year,
            r.thumb_path,
            r.duration_ms,
            r.dedup_size_bytes AS file_size_bytes,
            r.video_resolution,
            r.video_codec,
            r.audio_codec,
            r.added_at_ms,
            r.updated_at_ms,
            COALESCE(p.play_count, 0) AS play_count,
            p.last_played_at_ms,
            COUNT(*) OVER () AS total_stale_count,
            SUM(r.dedup_size_bytes) OVER () AS total_reclaimable_bytes,
            SUM(
                CASE WHEN p.play_count IS NULL OR p.play_count = 0 OR p.last_played_at_ms IS NULL THEN 1 ELSE 0 END
            ) OVER () AS never_played_count
        FROM ranked_items r
        LEFT JOIN item_plays p ON p.item_key = r.item_key
        WHERE r.rn = 1 AND $stalePredicate
        $orderByClause
        LIMIT ? OFFSET ?
        """.trimIndent()

    suspend fun findBundleOverlapPairs(
        candidateSections: List<Triple<String, String, String>>,
    ): Either<MiruError.PersistenceError, List<LibraryBundleOverlapPairRecord>> =
        readDatabase.exposedReadQuery("library_bundle_find_overlap_pairs") {
            if (candidateSections.size < 2) return@exposedReadQuery emptyList()

            val byType = candidateSections.groupBy { it.third.lowercase() }
            val pairs = mutableListOf<LibraryBundleOverlapPairRecord>()
            for ((sectionType, sections) in byType) {
                val distinctServers = sections.map { it.first }.toSet()
                if (distinctServers.size < 2) continue

                val memberSet = sections.map { it.first to it.second }.toSet()
                val (memberPredicate, memberArgs) = buildMemberPairPredicate("m", memberSet)
                val sql =
                    """
                    WITH section_entities AS (
                        SELECT DISTINCT
                            m.server_id,
                            m.section_key,
                            mek.entity_id
                        FROM media_items_cache m
                        JOIN media_entity_keys mek
                            ON mek.server_id = m.server_id AND mek.rating_key = m.rating_key
                        WHERE $memberPredicate
                    ),
                    section_counts AS (
                        SELECT server_id, section_key, COUNT(*) AS entity_count
                        FROM section_entities
                        GROUP BY server_id, section_key
                    )
                    SELECT
                        a.server_id AS server_id_a,
                        a.section_key AS section_key_a,
                        b.server_id AS server_id_b,
                        b.section_key AS section_key_b,
                        COUNT(*) AS shared_entity_count,
                        ca.entity_count AS total_entities_a,
                        cb.entity_count AS total_entities_b
                    FROM section_entities a
                    JOIN section_entities b
                        ON a.entity_id = b.entity_id
                       AND a.server_id < b.server_id
                    JOIN section_counts ca
                        ON ca.server_id = a.server_id AND ca.section_key = a.section_key
                    JOIN section_counts cb
                        ON cb.server_id = b.server_id AND cb.section_key = b.section_key
                    GROUP BY
                        a.server_id, a.section_key,
                        b.server_id, b.section_key,
                        ca.entity_count, cb.entity_count
                    ORDER BY shared_entity_count DESC, a.server_id ASC, b.server_id ASC
                    """.trimIndent()

                exec(sql, args = memberArgs, explicitStatementType = StatementType.SELECT) { rs ->
                    while (rs.next()) {
                        pairs +=
                            LibraryBundleOverlapPairRecord(
                                serverIdA = rs.getString("server_id_a"),
                                sectionKeyA = rs.getString("section_key_a"),
                                serverIdB = rs.getString("server_id_b"),
                                sectionKeyB = rs.getString("section_key_b"),
                                sectionType = sectionType,
                                sharedEntityCount = rs.getInt("shared_entity_count"),
                                totalEntitiesA = rs.getInt("total_entities_a"),
                                totalEntitiesB = rs.getInt("total_entities_b"),
                            )
                    }
                }
            }
            pairs
        }

    private fun JdbcTransaction.fetchHoldingServersByItemKey(
        members: Set<Pair<String, String>>,
        itemKeys: Set<String>,
    ): Map<String, List<String>> {
        if (members.isEmpty() || itemKeys.isEmpty()) return emptyMap()
        // Only `e:<entityId>` keys can span multiple servers; `k:<serverId>:<ratingKey>` keys encode
        // a single server in the key itself, so callers fall back to `listOf(record.serverId)`.
        val entityIds =
            itemKeys
                .asSequence()
                .filter { it.startsWith("e:") }
                .mapNotNull { it.removePrefix("e:").toLongOrNull() }
                .toCollection(LinkedHashSet())
        if (entityIds.isEmpty()) return emptyMap()
        val byEntityId = fetchHoldingServersByEntityIds(members, entityIds)
        val map = LinkedHashMap<String, List<String>>(byEntityId.size)
        for ((entityId, serverIds) in byEntityId) {
            map["e:$entityId"] = serverIds
        }
        return map
    }

    private fun JdbcTransaction.fetchHoldingServersByEntityIds(
        members: Set<Pair<String, String>>,
        entityIds: Set<Long>,
    ): Map<Long, List<String>> {
        if (members.isEmpty() || entityIds.isEmpty()) return emptyMap()
        val (memberPredicate, memberArgs) = buildMemberPairPredicate("m", members)
        val serverSetsByEntity = LinkedHashMap<Long, MutableSet<String>>(entityIds.size)
        for (chunk in entityIds.chunked(ENTITY_LOOKUP_BATCH_SIZE)) {
            val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size + memberArgs.size)
            val entityPlaceholders = chunk.joinToString(", ") { "?" }
            chunk.forEach { args += LongColumnType() to it }
            args += memberArgs

            val sql =
                """
                SELECT DISTINCT
                    mek.entity_id,
                    m.server_id
                FROM media_entity_keys mek
                JOIN media_items_cache m
                    ON m.server_id = mek.server_id AND m.rating_key = mek.rating_key
                WHERE mek.entity_id IN ($entityPlaceholders)
                  AND $memberPredicate
                ORDER BY m.server_id ASC
                """.trimIndent()

            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    val entityId = rs.getLong("entity_id")
                    val serverId = rs.getString("server_id")
                    serverSetsByEntity.getOrPut(entityId) { linkedSetOf() }.add(serverId)
                }
            }
        }
        return serverSetsByEntity.mapValues { (_, servers) -> servers.sorted() }
    }

    private fun buildMemberPairPredicate(
        alias: String,
        members: Set<Pair<String, String>>,
    ): Pair<String, List<Pair<IColumnType<*>, Any?>>> {
        val args = ArrayList<Pair<IColumnType<*>, Any?>>(members.size * 2)
        val clauses =
            members.map { (serverId, sectionKey) ->
                args += TextColumnType() to serverId
                args += TextColumnType() to sectionKey
                "($alias.server_id = ? AND $alias.section_key = ?)"
            }
        return "(${clauses.joinToString(" OR ")})" to args
    }

    private fun bundledStaleOrderByClause(sort: StaleMediaSort): String =
        when (sort) {
            StaleMediaSort.SIZE_DESC ->
                "ORDER BY COALESCE(r.dedup_size_bytes, 0) DESC, r.added_at_ms ASC, r.title ASC, r.rating_key ASC"
            StaleMediaSort.SIZE_ASC ->
                "ORDER BY COALESCE(r.dedup_size_bytes, 0) ASC, r.added_at_ms ASC, r.title ASC, r.rating_key ASC"
            StaleMediaSort.AGE_DESC ->
                "ORDER BY r.added_at_ms ASC, COALESCE(r.dedup_size_bytes, 0) DESC, r.title ASC, r.rating_key ASC"
            StaleMediaSort.AGE_ASC ->
                "ORDER BY r.added_at_ms DESC, COALESCE(r.dedup_size_bytes, 0) DESC, r.title ASC, r.rating_key ASC"
        }

    private fun ResultSet.toMediaItemCacheRecord(): MediaItemCacheRecord {
        val rawYear = getInt("year")
        val year = if (wasNull()) null else rawYear
        val rawDuration = getLong("duration_ms")
        val durationMs = if (wasNull()) null else rawDuration
        val rawFileSize = getLong("file_size_bytes")
        val fileSizeBytes = if (wasNull()) null else rawFileSize
        return MediaItemCacheRecord(
            serverId = getString("server_id"),
            ratingKey = getString("rating_key"),
            sectionKey = getString("section_key"),
            mediaType = getString("media_type"),
            title = getString("title"),
            parentTitle = getString("parent_title"),
            grandparentTitle = getString("grandparent_title"),
            year = year,
            thumbPath = getString("thumb_path"),
            durationMs = durationMs,
            tech =
                MediaItemTechRecord(
                    fileSizeBytes = fileSizeBytes,
                    videoResolution = getString("video_resolution"),
                    videoCodec = getString("video_codec"),
                    audioCodec = getString("audio_codec"),
                ),
            addedAtMs = getLong("added_at_ms"),
            updatedAtMs = getLong("updated_at_ms"),
        )
    }

    private fun resolutionRankSql(column: String): String =
        "CASE LOWER(TRIM(COALESCE($column, ''))) " +
            "WHEN '8k' THEN 4320 WHEN '4320' THEN 4320 WHEN '4320p' THEN 4320 " +
            "WHEN '4k' THEN 2160 WHEN 'uhd' THEN 2160 WHEN '2160' THEN 2160 WHEN '2160p' THEN 2160 " +
            "WHEN '1440' THEN 1440 WHEN '1440p' THEN 1440 WHEN '2k' THEN 1440 " +
            "WHEN '1080' THEN 1080 WHEN '1080p' THEN 1080 WHEN '1080i' THEN 1080 " +
            "WHEN '720' THEN 720 WHEN '720p' THEN 720 WHEN '720i' THEN 720 " +
            "WHEN '576' THEN 576 WHEN '576p' THEN 576 WHEN '576i' THEN 576 " +
            "WHEN '540' THEN 540 WHEN '540p' THEN 540 " +
            "WHEN '480' THEN 480 WHEN '480p' THEN 480 WHEN '480i' THEN 480 WHEN 'sd' THEN 480 " +
            "WHEN '360' THEN 360 WHEN '360p' THEN 360 WHEN '240' THEN 240 WHEN '240p' THEN 240 " +
            "ELSE NULL END"

    private fun rankToResolutionLabel(rank: Int?): String? =
        when {
            rank == null -> null
            rank >= 2160 -> "4k"
            rank >= 1440 -> "1440"
            rank >= 1080 -> "1080"
            rank >= 720 -> "720"
            else -> "480"
        }

    private fun emptyCatalogSummary(bundleId: String): BundledLibrarySummaryRecord =
        BundledLibrarySummaryRecord(bundleId, 0, 0, 0, 0L, 0L, 0, null)

    private data class RecentCandidateRow(
        val record: MediaItemCacheRecord,
        val entityId: Long?,
    ) {
        val itemKey: String
            get() = entityId?.let { "e:$it" } ?: "k:${record.serverId}:${record.ratingKey}"
    }

    private data class RecentWinner(
        val bundleId: String?,
        val entityId: Long?,
        val record: MediaItemCacheRecord,
    )

    private class BundledSectionFetchState {
        val distinctItemKeys: MutableSet<String> = HashSet()
        var lastBatchCount: Int = 0
        var lastBatchLimit: Int = 0
        var lastRecord: MediaItemCacheRecord? = null
    }

    private companion object {
        const val ITEM_KEY_EXPR = "COALESCE('e:' || CAST(mek.entity_id AS TEXT), 'k:' || m.server_id || ':' || m.rating_key)"
        const val RECENT_UNION_CHUNK_SIZE = 50
        const val MAX_BATCHED_MEMBER_PAIRS = 200
        const val MAX_RECENT_REFILL_BATCH = 1_000
        const val ENTITY_LOOKUP_BATCH_SIZE = 500
        val RECENT_COLUMNS =
            listOf(
                "server_id", "rating_key", "section_key", "media_type", "title", "parent_title",
                "grandparent_title", "year", "thumb_path", "duration_ms", "file_size_bytes",
                "video_resolution", "video_codec", "audio_codec", "added_at_ms", "updated_at_ms",
            )
        val RECENT_CACHE_SELECT_COLUMNS = RECENT_COLUMNS.joinToString(", ") { "m.$it" }
        val RECENT_CANDIDATE_SELECT_COLUMNS = RECENT_COLUMNS.joinToString(", ") { "c.$it" }
        val RECENT_RECORD_COMPARATOR: Comparator<MediaItemCacheRecord> =
            compareByDescending<MediaItemCacheRecord> { it.addedAtMs }
                .thenBy { it.serverId }
                .thenBy { it.ratingKey }
        val RECENT_WINNER_COMPARATOR: Comparator<RecentWinner> = compareBy(RECENT_RECORD_COMPARATOR) { it.record }
    }
}
