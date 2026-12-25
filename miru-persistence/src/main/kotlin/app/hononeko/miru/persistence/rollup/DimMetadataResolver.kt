package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.domain.foldTitleForGraph
import app.hononeko.miru.domain.normalizeLiveTvChannelKey
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.domain.normalizeShowKey
import app.hononeko.miru.domain.normalizeShowTitle
import app.hononeko.miru.domain.parseMovieKey
import app.hononeko.miru.persistence.SqlDialectOps
import java.sql.Connection
import java.sql.PreparedStatement

private const val RECENT_META_SCAN_LIMIT = 2_500
private const val RECENT_META_FETCH_SIZE = 250
private const val SERVER_RATING_KEY_SEPARATOR = '\u0000'

internal fun lookupLatestChannelMetadataFromDims(
    jdbc: Connection,
    scope: StatsQueryScope,
    channelKeys: List<String>,
): Map<String, LatestPlayMeta> {
    if (channelKeys.isEmpty()) return emptyMap()
    val targetKeys = LinkedHashSet(channelKeys)
    val bucketsByKey = HashMap<String, DimIdBuckets>(targetKeys.size)
    val sql =
        "SELECT id, title, grandparent_title, thumb_path FROM history_media_dim " +
            "WHERE LOWER(media_type) = 'live_tv'"
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = normalizeLiveTvChannelKey(rs.getString(3), rs.getString(2))
                if (key !in targetKeys) continue
                val id = rs.getLong(1)
                val thumb = rs.getString(4)?.takeIf { it.isNotBlank() }
                val bucket = bucketsByKey.getOrPut(key) { DimIdBuckets() }
                bucket.allIds += id
                if (thumb != null) bucket.thumbIds += id
            }
        }
    }
    if (bucketsByKey.isEmpty()) return emptyMap()
    val result = HashMap<String, LatestPlayMeta>(targetKeys.size)
    resolveUnresolvedWithThumbFallback(
        jdbc = jdbc,
        scope = scope,
        bucketsByKey = bucketsByKey,
        isShow = true,
        result = result,
        remainingLatest = targetKeys,
        remainingThumb = targetKeys,
    )
    return result
}


internal fun encodeServerRatingKey(
    serverId: String,
    ratingKey: String,
): String = "$serverId$SERVER_RATING_KEY_SEPARATOR$ratingKey"

internal fun decodeServerRatingKey(scopedKey: String): Pair<String, String> {
    val sep = scopedKey.indexOf(SERVER_RATING_KEY_SEPARATOR)
    return if (sep >= 0) {
        scopedKey.substring(0, sep) to scopedKey.substring(sep + 1)
    } else {
        "" to scopedKey
    }
}

internal fun lookupLatestScopedRatingKeyMetadata(
    jdbc: Connection,
    scope: StatsQueryScope,
    scopedKeys: List<String>,
    mediaTypeLower: String?,
    excludeMovie: Boolean = false,
): Map<String, LatestPlayMeta> {
    if (scopedKeys.isEmpty()) return emptyMap()
    val decoded = scopedKeys.map { it to decodeServerRatingKey(it) }
    val clauses = mutableListOf("p.server_id = ?", "p.rating_key = ?")
    val baseParams = mutableListOf<Any>()
    if (mediaTypeLower != null) {
        clauses += "LOWER(m.media_type) = ?"
        baseParams += mediaTypeLower
    } else if (excludeMovie) {
        clauses += "LOWER(m.media_type) NOT IN ('movie', 'track', 'live_tv')"
    }
    appendHistoryScopeClauses(clauses, baseParams, scope, prefix = SqlColumnPrefix.P)
    val baseWhere = clauses.joinToString(" AND ")

    val result = HashMap<String, LatestPlayMeta>(scopedKeys.size)
    if (SqlDialectOps.forConnection(jdbc).isPostgres) {
        lookupLatestScopedRatingKeysLateralPg(jdbc, decoded, mediaTypeLower, excludeMovie, scope, result)
    } else {
        lookupLatestScopedRatingKeysPerKey(jdbc, baseWhere, baseParams, decoded, result)
    }
    val missing = decoded.filter { (key, _) -> result[key]?.thumbPath == null && key in result }
    fillMissingScopedThumbs(jdbc, baseWhere, baseParams, missing, result)
    return result
}

private fun lookupLatestScopedRatingKeysPerKey(
    jdbc: Connection,
    baseWhere: String,
    baseParams: List<Any>,
    decodedKeys: List<Pair<String, Pair<String, String>>>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val latestSql =
        "SELECT p.server_id, p.rating_key, m.media_type, m.title, m.grandparent_title, m.thumb_path " +
            "FROM playback_history p " +
            "JOIN history_media_dim m ON m.id = p.media_dim_id " +
            "WHERE $baseWhere ORDER BY p.stopped_at_ms DESC, p.id DESC LIMIT 1"
    jdbc.prepareStatement(latestSql).use { latestStmt ->
        for ((key, pair) in decodedKeys) {
            latestStmt.setString(1, pair.first)
            latestStmt.setString(2, pair.second)
            bindParams(latestStmt, baseParams, startIndex = 3)
            latestStmt.executeQuery().use { rs ->
                if (rs.next()) {
                    val sid = rs.getString(1)
                    val rk = rs.getString(2)
                    val thumb = rs.getString(6)?.takeIf { it.isNotBlank() }
                    result[key] =
                        LatestPlayMeta(
                            serverId = sid,
                            ratingKey = rk,
                            mediaType = rs.getString(3),
                            title = rs.getString(4),
                            grandparentTitle = rs.getString(5),
                            thumbServerId = if (thumb != null) sid else null,
                            thumbRatingKey = if (thumb != null) rk else null,
                            thumbPath = thumb,
                        )
                }
            }
        }
    }
}

private fun fillMissingScopedThumbs(
    jdbc: Connection,
    baseWhere: String,
    baseParams: List<Any>,
    missingKeys: List<Pair<String, Pair<String, String>>>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    if (missingKeys.isEmpty()) return
    val thumbSql =
        "SELECT p.server_id, p.rating_key, m.thumb_path " +
            "FROM playback_history p " +
            "JOIN history_media_dim m ON m.id = p.media_dim_id " +
            "WHERE $baseWhere AND m.thumb_path IS NOT NULL AND TRIM(m.thumb_path) <> '' " +
            "ORDER BY p.stopped_at_ms DESC, p.id DESC"
    jdbc.prepareStatement(thumbSql).use { thumbStmt ->
        for ((key, pair) in missingKeys) {
            thumbStmt.setString(1, pair.first)
            thumbStmt.setString(2, pair.second)
            bindParams(thumbStmt, baseParams, startIndex = 3)
            val foundThumb = findFirstNonBlankThumb(thumbStmt)
            if (foundThumb != null) {
                val existing = result.getValue(key)
                result[key] =
                    existing.copy(
                        thumbServerId = foundThumb.first,
                        thumbRatingKey = foundThumb.second,
                        thumbPath = foundThumb.third,
                    )
            }
        }
    }
}

private fun lookupLatestScopedRatingKeysLateralPg(
    jdbc: Connection,
    decodedKeys: List<Pair<String, Pair<String, String>>>,
    mediaTypeLower: String?,
    excludeMovie: Boolean,
    scope: StatsQueryScope,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val clauses = mutableListOf("p.server_id = k.sid", "p.rating_key = k.rk")
    val params = mutableListOf<Any>()
    if (mediaTypeLower != null) {
        clauses += "LOWER(m.media_type) = ?"
        params += mediaTypeLower
    } else if (excludeMovie) {
        clauses += "LOWER(m.media_type) NOT IN ('movie', 'track', 'live_tv')"
    }
    appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.P)
    val sql =
        """
        SELECT k.sid, k.rk, latest.server_id, latest.rating_key, latest.media_type,
               latest.title, latest.grandparent_title, latest.thumb_path
        FROM UNNEST(?::text[], ?::text[]) AS k(sid, rk)
        CROSS JOIN LATERAL (
            SELECT p.server_id,
                   p.rating_key,
                   m.media_type,
                   m.title,
                   m.grandparent_title,
                   m.thumb_path
            FROM playback_history p
            JOIN history_media_dim m ON m.id = p.media_dim_id
            WHERE ${clauses.joinToString(" AND ")}
            ORDER BY p.stopped_at_ms DESC, p.id DESC
            LIMIT 1
        ) latest
        """.trimIndent()
    val sidsArr = jdbc.createArrayOf("text", decodedKeys.map { it.second.first }.toTypedArray())
    val rksArr = jdbc.createArrayOf("text", decodedKeys.map { it.second.second }.toTypedArray())
    try {
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.setArray(1, sidsArr)
            stmt.setArray(2, rksArr)
            bindParams(stmt, params, startIndex = 3)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val key = encodeServerRatingKey(rs.getString(1), rs.getString(2))
                    val sid = rs.getString(3)
                    val rk = rs.getString(4)
                    val thumb = rs.getString(8)?.takeIf { it.isNotBlank() }
                    result[key] =
                        LatestPlayMeta(
                            serverId = sid,
                            ratingKey = rk,
                            mediaType = rs.getString(5),
                            title = rs.getString(6),
                            grandparentTitle = rs.getString(7),
                            thumbServerId = if (thumb != null) sid else null,
                            thumbRatingKey = if (thumb != null) rk else null,
                            thumbPath = thumb,
                        )
                }
            }
        }
    } finally {
        sidsArr.free()
        rksArr.free()
    }
}

internal fun lookupLatestShowMetadata(
    jdbc: Connection,
    scope: StatsQueryScope,
    showKeys: List<String>,
): Map<String, LatestPlayMeta> =
    if (showKeys.isEmpty()) emptyMap() else lookupLatestShowMetadataFromDims(jdbc, scope, showKeys)

private data class DimIdBuckets(
    val allIds: MutableList<Long> = ArrayList(),
    val thumbIds: MutableList<Long> = ArrayList(),
)

internal fun lookupMediaEntityIdsFromRollups(
    jdbc: Connection,
    rollupMediaType: String,
    mediaKeys: Set<String>,
): Set<Long> {
    if (mediaKeys.isEmpty()) return emptySet()
    val ids = LinkedHashSet<Long>(mediaKeys.size)
    for (chunk in mediaKeys.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        val placeholders = chunk.joinToString(",") { "?" }
        val sql =
            "SELECT DISTINCT media_entity_id FROM monthly_media_rollups " +
                "WHERE media_type = ? AND media_key IN ($placeholders) AND media_entity_id IS NOT NULL"
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.setString(1, rollupMediaType)
            chunk.forEachIndexed { idx, key -> stmt.setString(idx + 2, key) }
            stmt.executeQuery().use { rs ->
                while (rs.next()) ids += rs.getLong(1)
            }
        }
    }
    return ids
}

private data class RecentScanTracker(
    val targetKeys: Set<String>,
    val bestPlay: HashMap<String, Pair<Long, String>> = HashMap(targetKeys.size),
    val bestThumb: HashMap<String, Pair<Long, String>> = HashMap(targetKeys.size),
    val result: MutableMap<String, LatestPlayMeta>,
) {
    fun canStopEarly(currentStoppedAtMs: Long): Boolean {
        if (bestPlay.size < targetKeys.size || bestThumb.size < targetKeys.size) return false
        for ((ts, _) in bestPlay.values) {
            if (ts <= currentStoppedAtMs) return false
        }
        for ((ts, _) in bestThumb.values) {
            if (ts <= currentStoppedAtMs) return false
        }
        return true
    }
}

private fun scanRecentMediaMetadataFromDims(
    jdbc: Connection,
    scope: StatsQueryScope,
    isShow: Boolean,
    remainingLatest: MutableSet<String>,
    remainingThumb: MutableSet<String>,
    result: MutableMap<String, LatestPlayMeta>,
    scanLimit: Int,
) {
    if (scanLimit <= 0 || remainingLatest.isEmpty()) return
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.P)
    val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")} "
    // ORDER BY stopped_at_ms DESC (no id tie-break in SQL) streams directly off idx_playback_history_stopped_at,
    // idx_playback_history_user_stopped, or idx_playback_history_server_stopped with zero sort; exact id DESC
    // tie-breaking on identical timestamps is resolved while streaming.
    val sql =
        "SELECT p.stopped_at_ms, p.id, p.server_id, m.rating_key, m.media_type, " +
            "m.title, m.grandparent_title, m.thumb_path, m.year " +
            "FROM playback_history p " +
            "JOIN history_media_dim m ON m.id = p.media_dim_id " +
            "${whereSql}ORDER BY p.stopped_at_ms DESC LIMIT ?"
    val tracker = RecentScanTracker(targetKeys = HashSet(remainingLatest), result = result)
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.fetchSize = RECENT_META_FETCH_SIZE
        val nextIdx = bindParams(stmt, params, startIndex = 1)
        stmt.setInt(nextIdx, scanLimit)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val stoppedAtMs = rs.getLong(1)
                if (tracker.canStopEarly(stoppedAtMs)) break
                applyRecentDimMetaRow(rs, stoppedAtMs, isShow, tracker)
            }
        }
    }
    remainingLatest.removeAll(tracker.bestPlay.keys)
    remainingThumb.removeAll(tracker.bestThumb.keys)
}

private fun applyRecentDimMetaRow(
    rs: java.sql.ResultSet,
    stoppedAtMs: Long,
    isShow: Boolean,
    tracker: RecentScanTracker,
) {
    val mediaType = rs.getString(5)
    val expectedType = if (isShow) "episode" else "movie"
    if (!mediaType.equals(expectedType, ignoreCase = true)) return
    val rawTitle = rs.getString(6)
    val gp = rs.getString(7)
    val year = rs.getObject(9)?.let { (it as Number).toInt() }
    val key = if (isShow) normalizeShowKey(gp, rawTitle) else normalizeMovieKey(rawTitle, year)
    if (key !in tracker.targetKeys) return

    val playId = rs.getString(2)
    val sid = rs.getString(3)
    val rk = rs.getString(4)
    val thumb = rs.getString(8)?.takeIf { it.isNotBlank() }

    val prevPlay = tracker.bestPlay[key]
    val isBetterPlay = prevPlay == null || (stoppedAtMs == prevPlay.first && playId > prevPlay.second)
    if (isBetterPlay) {
        val existingThumb = tracker.result[key]
        val keepThumb = thumb == null && existingThumb?.thumbPath != null
        tracker.bestPlay[key] = stoppedAtMs to playId
        tracker.result[key] =
            LatestPlayMeta(
                serverId = sid,
                ratingKey = rk,
                mediaType = mediaType,
                title = if (isShow) normalizeShowTitle(gp, rawTitle) else rawTitle,
                grandparentTitle = gp,
                thumbServerId = if (keepThumb) existingThumb.thumbServerId else if (thumb != null) sid else null,
                thumbRatingKey = if (keepThumb) existingThumb.thumbRatingKey else if (thumb != null) rk else null,
                thumbPath = if (keepThumb) existingThumb.thumbPath else thumb,
                year = if (isShow) null else year,
            )
    }
    if (thumb != null) {
        val prevThumb = tracker.bestThumb[key]
        val isBetterThumb = prevThumb == null || (stoppedAtMs == prevThumb.first && playId > prevThumb.second)
        if (isBetterThumb) {
            tracker.bestThumb[key] = stoppedAtMs to playId
            tracker.result[key]?.let { existing ->
                tracker.result[key] = existing.copy(thumbServerId = sid, thumbRatingKey = rk, thumbPath = thumb)
            }
        }
    }
}

private fun resolveUnresolvedWithThumbFallback(
    jdbc: Connection,
    scope: StatsQueryScope,
    bucketsByKey: Map<String, DimIdBuckets>,
    isShow: Boolean,
    result: MutableMap<String, LatestPlayMeta>,
    remainingLatest: Set<String>,
    remainingThumb: Set<String>,
) {
    if (SqlDialectOps.forConnection(jdbc).isPostgres) {
        resolveUnresolvedBatchPg(jdbc, scope, bucketsByKey, isShow, result, remainingLatest, remainingThumb)
        return
    }
    for ((key, bucket) in bucketsByKey) {
        if (key in remainingLatest) {
            val latest = findLatestPlayMetaForMediaDimIds(jdbc, scope, bucket.allIds, isShow) ?: continue
            result[key] = latest
        }
        val existing = result[key] ?: continue
        if (key in remainingThumb && existing.thumbPath == null && bucket.thumbIds.isNotEmpty()) {
            val thumbMeta = findLatestPlayMetaForMediaDimIds(jdbc, scope, bucket.thumbIds, isShow)
            if (thumbMeta?.thumbPath != null) {
                result[key] =
                    existing.copy(
                        thumbServerId = thumbMeta.serverId,
                        thumbRatingKey = thumbMeta.ratingKey,
                        thumbPath = thumbMeta.thumbPath,
                    )
            }
        }
    }
}

private fun resolveUnresolvedBatchPg(
    jdbc: Connection,
    scope: StatsQueryScope,
    bucketsByKey: Map<String, DimIdBuckets>,
    isShow: Boolean,
    result: MutableMap<String, LatestPlayMeta>,
    remainingLatest: Set<String>,
    remainingThumb: Set<String>,
) {
    val latestPairs = ArrayList<Pair<String, Long>>()
    for ((key, bucket) in bucketsByKey) {
        if (key in remainingLatest) {
            for (id in bucket.allIds) latestPairs += key to id
        }
    }
    if (latestPairs.isNotEmpty()) {
        val resolvedLatest = queryLatestPlayMetaBatchPg(jdbc, scope, latestPairs, isShow)
        result.putAll(resolvedLatest)
    }

    val thumbPairs = ArrayList<Pair<String, Long>>()
    for ((key, bucket) in bucketsByKey) {
        val existing = result[key] ?: continue
        if (key in remainingThumb && existing.thumbPath == null && bucket.thumbIds.isNotEmpty()) {
            for (id in bucket.thumbIds) thumbPairs += key to id
        }
    }
    if (thumbPairs.isNotEmpty()) {
        val resolvedThumbs = queryLatestPlayMetaBatchPg(jdbc, scope, thumbPairs, isShow)
        for ((key, thumbMeta) in resolvedThumbs) {
            val existing = result[key] ?: continue
            if (thumbMeta.thumbPath != null) {
                result[key] =
                    existing.copy(
                        thumbServerId = thumbMeta.serverId,
                        thumbRatingKey = thumbMeta.ratingKey,
                        thumbPath = thumbMeta.thumbPath,
                    )
            }
        }
    }
}

private fun queryLatestPlayMetaBatchPg(
    jdbc: Connection,
    scope: StatsQueryScope,
    keyDimPairs: List<Pair<String, Long>>,
    isShow: Boolean,
): Map<String, LatestPlayMeta> {
    val clauses = mutableListOf("p.media_dim_id = d.id")
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.P)
    val sql =
        """
        SELECT DISTINCT ON (d.k)
               d.k, latest.stopped_at_ms, latest.id, latest.server_id,
               m.rating_key, m.media_type, m.title, m.grandparent_title, m.thumb_path, m.year
        FROM UNNEST(?::text[], ?::bigint[]) AS d(k, id)
        CROSS JOIN LATERAL (
            SELECT p.stopped_at_ms, p.id, p.server_id, p.media_dim_id
            FROM playback_history p
            WHERE ${clauses.joinToString(" AND ")}
            ORDER BY p.stopped_at_ms DESC, p.id DESC
            LIMIT 1
        ) latest
        JOIN history_media_dim m ON m.id = latest.media_dim_id
        ORDER BY d.k, latest.stopped_at_ms DESC, latest.id DESC
        """.trimIndent()
    val keysArr = jdbc.createArrayOf("text", keyDimPairs.map { it.first }.toTypedArray())
    val idsArr = jdbc.createArrayOf("bigint", keyDimPairs.map { it.second }.toTypedArray())
    val out = HashMap<String, LatestPlayMeta>()
    try {
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.setArray(1, keysArr)
            stmt.setArray(2, idsArr)
            bindParams(stmt, params, startIndex = 3)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    out[rs.getString(1)] = readDatedLatestPlayMeta(rs, isShow, startCol = 2).meta
                }
            }
        }
    } finally {
        keysArr.free()
        idsArr.free()
    }
    return out
}

fun lookupLatestShowMetadataFromDims(
    jdbc: Connection,
    scope: StatsQueryScope,
    showKeys: List<String>,
    recentScanLimit: Int = RECENT_META_SCAN_LIMIT,
): Map<String, LatestPlayMeta> {
    val result = HashMap<String, LatestPlayMeta>(showKeys.size)
    val remainingLatest = LinkedHashSet(showKeys)
    val remainingThumb = LinkedHashSet(showKeys)
    scanRecentMediaMetadataFromDims(jdbc, scope, isShow = true, remainingLatest, remainingThumb, result, recentScanLimit)
    val unresolved = remainingLatest + remainingThumb
    if (unresolved.isEmpty()) return result

    val bucketsByKey = HashMap<String, DimIdBuckets>(unresolved.size)
    val foldedTitles = unresolved.mapNotNullTo(LinkedHashSet()) { foldTitleForGraph(it).takeIf(String::isNotEmpty) }
    val matchedEntityIds = collectShowDimBucketsByFoldedTitles(jdbc, foldedTitles, unresolved, bucketsByKey)

    val missingAfterGraph = unresolved.filterTo(LinkedHashSet()) { it !in bucketsByKey }
    if (missingAfterGraph.isNotEmpty()) {
        val rollupEntityIds = lookupMediaEntityIdsFromRollups(jdbc, "episode", missingAfterGraph) - matchedEntityIds
        if (rollupEntityIds.isNotEmpty()) {
            collectShowDimBucketsByEntityIds(jdbc, rollupEntityIds, missingAfterGraph, bucketsByKey)
        }
        val stillMissing = missingAfterGraph.filterTo(LinkedHashSet()) { it !in bucketsByKey }
        if (stillMissing.isNotEmpty()) {
            collectUnlinkedShowDimBuckets(jdbc, stillMissing, bucketsByKey)
        }
    }

    resolveUnresolvedWithThumbFallback(jdbc, scope, bucketsByKey, isShow = true, result, remainingLatest, remainingThumb)
    return result
}

private fun collectShowDimBucketsByFoldedTitles(
    jdbc: Connection,
    foldedTitles: Set<String>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
): Set<Long> {
    if (foldedTitles.isEmpty()) return emptySet()
    val entityIds = LinkedHashSet<Long>(foldedTitles.size)
    for (chunk in foldedTitles.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        collectShowDimBucketsByTitleChunk(jdbc, chunk, targetKeys, bucketsByKey, entityIds)
    }
    return entityIds
}

private fun collectShowDimBucketsByTitleChunk(
    jdbc: Connection,
    chunk: List<String>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
    entityIds: MutableSet<Long>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val sql =
        "SELECT d.id, d.title, d.grandparent_title, d.thumb_path, e.id " +
            "FROM media_entities e " +
            "JOIN history_media_dim d ON d.media_entity_id = e.id " +
            "WHERE e.media_type = 'show' AND e.norm_title IN ($placeholders) AND LOWER(d.media_type) = 'episode'"
    jdbc.prepareStatement(sql).use { stmt ->
        chunk.forEachIndexed { idx, title -> stmt.setString(idx + 1, title) }
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                entityIds += rs.getLong(5)
                val key = normalizeShowKey(rs.getString(3), rs.getString(2))
                if (key !in targetKeys) continue
                val id = rs.getLong(1)
                val thumb = rs.getString(4)?.takeIf { it.isNotBlank() }
                val bucket = bucketsByKey.getOrPut(key) { DimIdBuckets() }
                bucket.allIds += id
                if (thumb != null) bucket.thumbIds += id
            }
        }
    }
}

private fun collectShowDimBucketsByEntityIds(
    jdbc: Connection,
    entityIds: Set<Long>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
    if (entityIds.isEmpty()) return
    for (chunk in entityIds.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        collectShowDimBucketsChunk(jdbc, chunk, targetKeys, bucketsByKey)
    }
}

private fun collectShowDimBucketsChunk(
    jdbc: Connection,
    chunk: List<Long>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val sql =
        "SELECT id, title, grandparent_title, thumb_path FROM history_media_dim " +
            "WHERE media_entity_id IN ($placeholders) AND LOWER(media_type) = 'episode'"
    jdbc.prepareStatement(sql).use { stmt ->
        chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = normalizeShowKey(rs.getString(3), rs.getString(2))
                if (key !in targetKeys) continue
                val id = rs.getLong(1)
                val thumb = rs.getString(4)?.takeIf { it.isNotBlank() }
                val bucket = bucketsByKey.getOrPut(key) { DimIdBuckets() }
                bucket.allIds += id
                if (thumb != null) bucket.thumbIds += id
            }
        }
    }
}

private fun collectUnlinkedShowDimBuckets(
    jdbc: Connection,
    fallbackKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
    val sql =
        "SELECT id, title, grandparent_title, thumb_path FROM history_media_dim " +
            "WHERE media_entity_id IS NULL AND LOWER(media_type) = 'episode'"
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = normalizeShowKey(rs.getString(3), rs.getString(2))
                if (key !in fallbackKeys) continue
                val id = rs.getLong(1)
                val thumb = rs.getString(4)?.takeIf { it.isNotBlank() }
                val bucket = bucketsByKey.getOrPut(key) { DimIdBuckets() }
                bucket.allIds += id
                if (thumb != null) bucket.thumbIds += id
            }
        }
    }
}

private data class DatedLatestPlayMeta(
    val stoppedAtMs: Long,
    val playId: String,
    val meta: LatestPlayMeta,
)

private fun readDatedLatestPlayMeta(
    rs: java.sql.ResultSet,
    isShow: Boolean,
    startCol: Int = 1,
): DatedLatestPlayMeta {
    val sid = rs.getString(startCol + 2)
    val rk = rs.getString(startCol + 3)
    val rawTitle = rs.getString(startCol + 5)
    val gp = rs.getString(startCol + 6)
    val thumb = rs.getString(startCol + 7)?.takeIf { it.isNotBlank() }
    val year = rs.getObject(startCol + 8)?.let { (it as Number).toInt() }
    return DatedLatestPlayMeta(
        stoppedAtMs = rs.getLong(startCol),
        playId = rs.getString(startCol + 1),
        meta =
            LatestPlayMeta(
                serverId = sid,
                ratingKey = rk,
                mediaType = rs.getString(startCol + 4),
                title = if (isShow) normalizeShowTitle(gp, rawTitle) else rawTitle,
                grandparentTitle = gp,
                thumbServerId = if (thumb != null) sid else null,
                thumbRatingKey = if (thumb != null) rk else null,
                thumbPath = thumb,
                year = if (isShow) null else year,
            ),
    )
}

private fun queryChunkLatestPlayMeta(
    jdbc: Connection,
    scope: StatsQueryScope,
    chunk: List<Long>,
    isShow: Boolean,
): DatedLatestPlayMeta? {
    val placeholders = chunk.joinToString(",") { "?" }
    val clauses = mutableListOf("p.media_dim_id IN ($placeholders)")
    val params = ArrayList<Any>(chunk.size + 4)
    params.addAll(chunk)
    appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.P)
    val sql =
        "SELECT p.stopped_at_ms, p.id, p.server_id, m.rating_key, m.media_type, " +
            "m.title, m.grandparent_title, m.thumb_path, m.year " +
            "FROM playback_history p " +
            "JOIN history_media_dim m ON m.id = p.media_dim_id " +
            "WHERE ${clauses.joinToString(" AND ")} " +
            "ORDER BY p.stopped_at_ms DESC, p.id DESC LIMIT 1"
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return null
            return readDatedLatestPlayMeta(rs, isShow)
        }
    }
}

private fun findLatestPlayMetaForMediaDimIds(
    jdbc: Connection,
    scope: StatsQueryScope,
    mediaDimIds: List<Long>,
    isShow: Boolean,
): LatestPlayMeta? {
    if (mediaDimIds.isEmpty()) return null
    var best: DatedLatestPlayMeta? = null
    for (chunk in mediaDimIds.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        val candidate = queryChunkLatestPlayMeta(jdbc, scope, chunk, isShow) ?: continue
        val current = best
        val isNewer =
            current == null ||
                candidate.stoppedAtMs > current.stoppedAtMs ||
                (candidate.stoppedAtMs == current.stoppedAtMs && candidate.playId > current.playId)
        if (isNewer) {
            best = candidate
        }
    }
    return best?.meta
}

internal fun lookupLatestMovieMetadata(
    jdbc: Connection,
    scope: StatsQueryScope,
    movieKeys: List<String>,
): Map<String, LatestPlayMeta> =
    if (movieKeys.isEmpty()) emptyMap() else lookupLatestMovieMetadataFromDims(jdbc, scope, movieKeys)

fun lookupLatestMovieMetadataFromDims(
    jdbc: Connection,
    scope: StatsQueryScope,
    movieKeys: List<String>,
    recentScanLimit: Int = RECENT_META_SCAN_LIMIT,
): Map<String, LatestPlayMeta> {
    val result = HashMap<String, LatestPlayMeta>(movieKeys.size)
    val remainingLatest = LinkedHashSet(movieKeys)
    val remainingThumb = LinkedHashSet(movieKeys)
    // Movies have 1..2 media_dim rows per entity, so batched graph lookup on PostgreSQL avoids scanning recent plays.
    if (!SqlDialectOps.forConnection(jdbc).isPostgres) {
        scanRecentMediaMetadataFromDims(jdbc, scope, isShow = false, remainingLatest, remainingThumb, result, recentScanLimit)
    }
    val unresolved = remainingLatest + remainingThumb
    if (unresolved.isEmpty()) return result

    val bucketsByKey = HashMap<String, DimIdBuckets>(unresolved.size)
    val foldedTitles = LinkedHashSet<String>(unresolved.size)
    for (key in unresolved) {
        val (title, _) = parseMovieKey(key)
        val folded = foldTitleForGraph(title)
        if (folded.isNotEmpty()) {
            foldedTitles += folded
        }
    }
    val matchedEntityIds = collectMovieDimBucketsByFoldedTitles(jdbc, foldedTitles, unresolved, bucketsByKey)

    val missingAfterGraph = unresolved.filterTo(LinkedHashSet()) { it !in bucketsByKey }
    if (missingAfterGraph.isNotEmpty()) {
        val rollupEntityIds = lookupMediaEntityIdsFromRollups(jdbc, "movie", missingAfterGraph) - matchedEntityIds
        if (rollupEntityIds.isNotEmpty()) {
            collectMovieDimBucketsByEntityIds(jdbc, rollupEntityIds, missingAfterGraph, bucketsByKey)
        }
        val stillMissing = missingAfterGraph.filterTo(LinkedHashSet()) { it !in bucketsByKey }
        if (stillMissing.isNotEmpty()) {
            collectUnlinkedMovieDimBuckets(jdbc, stillMissing, bucketsByKey)
        }
    }

    resolveUnresolvedWithThumbFallback(jdbc, scope, bucketsByKey, isShow = false, result, remainingLatest, remainingThumb)
    return result
}

private fun collectMovieDimBucketsByFoldedTitles(
    jdbc: Connection,
    foldedTitles: Set<String>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
): Set<Long> {
    if (foldedTitles.isEmpty()) return emptySet()
    val entityIds = LinkedHashSet<Long>(foldedTitles.size)
    for (chunk in foldedTitles.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        collectMovieDimBucketsByTitleChunk(jdbc, chunk, targetKeys, bucketsByKey, entityIds)
    }
    return entityIds
}

private fun collectMovieDimBucketsByTitleChunk(
    jdbc: Connection,
    chunk: List<String>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
    entityIds: MutableSet<Long>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val sql =
        "SELECT d.id, d.title, d.year, d.thumb_path, e.id " +
            "FROM media_entities e " +
            "JOIN history_media_dim d ON d.media_entity_id = e.id " +
            "WHERE e.media_type = 'movie' AND e.norm_title IN ($placeholders) AND LOWER(d.media_type) = 'movie'"
    jdbc.prepareStatement(sql).use { stmt ->
        chunk.forEachIndexed { idx, title -> stmt.setString(idx + 1, title) }
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                entityIds += rs.getLong(5)
                val year = rs.getObject(3)?.let { (it as Number).toInt() }
                val key = normalizeMovieKey(rs.getString(2), year)
                if (key !in targetKeys) continue
                val id = rs.getLong(1)
                val thumb = rs.getString(4)?.takeIf { it.isNotBlank() }
                val bucket = bucketsByKey.getOrPut(key) { DimIdBuckets() }
                bucket.allIds += id
                if (thumb != null) bucket.thumbIds += id
            }
        }
    }
}

private fun collectMovieDimBucketsByEntityIds(
    jdbc: Connection,
    entityIds: Set<Long>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
    if (entityIds.isEmpty()) return
    for (chunk in entityIds.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        collectMovieDimBucketsChunk(jdbc, chunk, targetKeys, bucketsByKey)
    }
}

private fun collectMovieDimBucketsChunk(
    jdbc: Connection,
    chunk: List<Long>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val sql =
        "SELECT id, title, year, thumb_path FROM history_media_dim " +
            "WHERE media_entity_id IN ($placeholders) AND LOWER(media_type) = 'movie'"
    jdbc.prepareStatement(sql).use { stmt ->
        chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val year = rs.getObject(3)?.let { (it as Number).toInt() }
                val key = normalizeMovieKey(rs.getString(2), year)
                if (key !in targetKeys) continue
                val id = rs.getLong(1)
                val thumb = rs.getString(4)?.takeIf { it.isNotBlank() }
                val bucket = bucketsByKey.getOrPut(key) { DimIdBuckets() }
                bucket.allIds += id
                if (thumb != null) bucket.thumbIds += id
            }
        }
    }
}

private fun collectUnlinkedMovieDimBuckets(
    jdbc: Connection,
    fallbackKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
    val sql =
        "SELECT id, title, year, thumb_path FROM history_media_dim " +
            "WHERE media_entity_id IS NULL AND LOWER(media_type) = 'movie'"
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val year = rs.getObject(3)?.let { (it as Number).toInt() }
                val key = normalizeMovieKey(rs.getString(2), year)
                if (key !in fallbackKeys) continue
                val id = rs.getLong(1)
                val thumb = rs.getString(4)?.takeIf { it.isNotBlank() }
                val bucket = bucketsByKey.getOrPut(key) { DimIdBuckets() }
                bucket.allIds += id
                if (thumb != null) bucket.thumbIds += id
            }
        }
    }
}

private fun findFirstNonBlankThumb(stmt: PreparedStatement): Triple<String, String, String>? {
    stmt.executeQuery().use { rs ->
        while (rs.next()) {
            val sid = rs.getString(1)
            val rk = rs.getString(2)
            val thumb = rs.getString(3)
            if (!thumb.isNullOrBlank()) {
                return Triple(sid, rk, thumb)
            }
        }
    }
    return null
}

