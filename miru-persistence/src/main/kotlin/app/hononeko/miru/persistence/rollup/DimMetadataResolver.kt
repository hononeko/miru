package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.domain.foldTitleForGraph
import app.hononeko.miru.domain.normalizeLiveTvChannelKey
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.domain.normalizeShowKey
import app.hononeko.miru.domain.normalizeShowTitle
import app.hononeko.miru.domain.parseMovieKey
import app.hononeko.miru.persistence.PreparedQuery
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.buildWhere
import java.sql.Connection
import java.sql.PreparedStatement

private const val RECENT_META_SCAN_LIMIT = 2_500
private const val RECENT_META_FETCH_SIZE = 250
private const val SCOPED_KEY_UNION_CHUNK_SIZE = 100
private const val DIM_BUCKET_UNION_KEY_LIMIT = 100
private const val DIM_BUCKET_UNION_PARAM_LIMIT = 500
private const val SERVER_RATING_KEY_SEPARATOR = '\u0000'
private const val ASCII_MAX_CODE = 127

internal fun lookupLatestChannelMetadataFromDims(
    jdbc: Connection,
    scope: StatsQueryScope,
    channelKeys: List<String>,
): Map<String, LatestPlayMeta> {
    if (channelKeys.isEmpty()) return emptyMap()
    val targetKeys = LinkedHashSet(channelKeys)
    val bucketsByKey = HashMap<String, DimIdBuckets>(targetKeys.size)
    val dialect = SqlDialectOps.forConnection(jdbc)
    val canPushDownKeys = dialect.isPostgres || targetKeys.all { key -> key.all { ch -> ch.code <= ASCII_MAX_CODE } }
    if (canPushDownKeys) {
        for (chunk in targetKeys.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql =
                "SELECT id, title, grandparent_title, thumb_path FROM history_media_dim " +
                    "WHERE LOWER(media_type) = 'live_tv' " +
                    "AND LOWER(COALESCE(NULLIF(TRIM(grandparent_title), ''), TRIM(title))) IN ($placeholders)"
            jdbc.prepareStatement(sql).use { stmt ->
                chunk.forEachIndexed { idx, key -> stmt.setString(idx + 1, key) }
                readChannelDimBuckets(stmt, targetKeys, bucketsByKey)
            }
        }
    } else {
        val sql =
            "SELECT id, title, grandparent_title, thumb_path FROM history_media_dim " +
                "WHERE LOWER(media_type) = 'live_tv'"
        jdbc.prepareStatement(sql).use { stmt ->
            readChannelDimBuckets(stmt, targetKeys, bucketsByKey)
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

private fun readChannelDimBuckets(
    stmt: PreparedStatement,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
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
    val dialect = SqlDialectOps.forConnection(jdbc)
    val decoded = scopedKeys.map { it to decodeServerRatingKey(it) }
    val extraWhere =
        buildWhere(dialect, prefix = "") {
            if (mediaTypeLower != null) {
                and {
                    append("LOWER(m.media_type) = ")
                    param(mediaTypeLower)
                }
            } else if (excludeMovie) {
                andRaw("LOWER(m.media_type) NOT IN ('movie', 'track', 'live_tv')")
            }
            andHistoryScope(scope, prefix = SqlColumnPrefix.P)
        }
    val baseWhere =
        if (extraWhere.sql.isBlank()) {
            "p.server_id = ? AND p.rating_key = ?"
        } else {
            "p.server_id = ? AND p.rating_key = ? AND ${extraWhere.sql}"
        }

    val result = HashMap<String, LatestPlayMeta>(scopedKeys.size)
    if (dialect.supportsArrayUnnest) {
        lookupLatestScopedRatingKeysLateralPg(jdbc, dialect, decoded, extraWhere, result)
    } else {
        lookupLatestScopedRatingKeysBatchedSqlite(jdbc, dialect, baseWhere, extraWhere, decoded, result)
    }
    val missing = decoded.filter { (key, _) -> result[key]?.thumbPath == null && key in result }
    fillMissingScopedThumbs(jdbc, dialect, baseWhere, extraWhere, missing, result)
    return result
}

private fun lookupLatestScopedRatingKeysBatchedSqlite(
    jdbc: Connection,
    dialect: SqlDialectOps,
    baseWhere: String,
    extraWhere: PreparedQuery,
    decodedKeys: List<Pair<String, Pair<String, String>>>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    for (chunk in decodedKeys.chunked(SCOPED_KEY_UNION_CHUNK_SIZE)) {
        val branches =
            chunk.indices.joinToString("\nUNION ALL\n") { idx ->
                "SELECT k_sid, k_rk, server_id, rating_key, media_type, title, grandparent_title, thumb_path FROM (" +
                    "SELECT ? AS k_sid, ? AS k_rk, p.server_id, p.rating_key, m.media_type, " +
                    "m.title, m.grandparent_title, m.thumb_path " +
                    "FROM playback_history p " +
                    "JOIN history_media_dim m ON m.id = p.media_dim_id " +
                    "WHERE $baseWhere ORDER BY p.stopped_at_ms DESC, p.id DESC LIMIT 1" +
                    ") AS k$idx"
            }
        jdbc.prepareStatement(branches).use { stmt ->
            var paramIdx = 1
            for ((_, pair) in chunk) {
                stmt.setString(paramIdx++, pair.first)
                stmt.setString(paramIdx++, pair.second)
                stmt.setString(paramIdx++, pair.first)
                stmt.setString(paramIdx++, pair.second)
                extraWhere.bindTo(stmt, dialect, startIndex = paramIdx)
                paramIdx += extraWhere.params.size
            }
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
    }
}

private fun fillMissingScopedThumbs(
    jdbc: Connection,
    dialect: SqlDialectOps,
    baseWhere: String,
    extraWhere: PreparedQuery,
    missingKeys: List<Pair<String, Pair<String, String>>>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    if (missingKeys.isEmpty()) return
    if (dialect.supportsArrayUnnest) {
        fillMissingScopedThumbsLateralPg(jdbc, dialect, missingKeys, extraWhere, result)
    } else {
        fillMissingScopedThumbsBatchedSqlite(jdbc, dialect, baseWhere, extraWhere, missingKeys, result)
    }
}

private fun fillMissingScopedThumbsLateralPg(
    jdbc: Connection,
    dialect: SqlDialectOps,
    missingKeys: List<Pair<String, Pair<String, String>>>,
    extraWhere: PreparedQuery,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val lateralWhere =
        buildWhere(dialect) {
            andRaw("p.server_id = k.sid")
            andRaw("p.rating_key = k.rk")
            andQuery(extraWhere)
            andRaw("m.thumb_path IS NOT NULL AND TRIM(m.thumb_path) <> ''")
        }
    val query =
        buildSql(dialect) {
            append(
                """
                SELECT k.sid, k.rk, latest.server_id, latest.rating_key, latest.thumb_path
                FROM UNNEST(
                """.trimIndent(),
            )
            textArrayParam(missingKeys.map { it.second.first })
            append("::text[], ")
            textArrayParam(missingKeys.map { it.second.second })
            append(
                """
                ::text[]) AS k(sid, rk)
                CROSS JOIN LATERAL (
                    SELECT p.server_id, p.rating_key, m.thumb_path
                    FROM playback_history p
                    JOIN history_media_dim m ON m.id = p.media_dim_id
                """.trimIndent(),
            )
            append("\n    ")
            appendQuery(lateralWhere)
            append(
                """

                    ORDER BY p.stopped_at_ms DESC, p.id DESC
                    LIMIT 1
                ) latest
                """.trimIndent(),
            )
        }
    query.forEachRow(jdbc, dialect) { rs ->
        val key = encodeServerRatingKey(rs.getString(1), rs.getString(2))
        val existing = result[key] ?: return@forEachRow
        val thumb = rs.getString(5)?.takeIf { it.isNotBlank() } ?: return@forEachRow
        result[key] =
            existing.copy(
                thumbServerId = rs.getString(3),
                thumbRatingKey = rs.getString(4),
                thumbPath = thumb,
            )
    }
}

private fun fillMissingScopedThumbsBatchedSqlite(
    jdbc: Connection,
    dialect: SqlDialectOps,
    baseWhere: String,
    extraWhere: PreparedQuery,
    missingKeys: List<Pair<String, Pair<String, String>>>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    for (chunk in missingKeys.chunked(SCOPED_KEY_UNION_CHUNK_SIZE)) {
        val branches =
            chunk.indices.joinToString("\nUNION ALL\n") { idx ->
                "SELECT k_sid, k_rk, server_id, rating_key, thumb_path FROM (" +
                    "SELECT ? AS k_sid, ? AS k_rk, p.server_id, p.rating_key, m.thumb_path " +
                    "FROM playback_history p " +
                    "JOIN history_media_dim m ON m.id = p.media_dim_id " +
                    "WHERE $baseWhere AND m.thumb_path IS NOT NULL AND TRIM(m.thumb_path) <> '' " +
                    "ORDER BY p.stopped_at_ms DESC, p.id DESC LIMIT 1" +
                    ") AS t$idx"
            }
        jdbc.prepareStatement(branches).use { stmt ->
            var paramIdx = 1
            for ((_, pair) in chunk) {
                stmt.setString(paramIdx++, pair.first)
                stmt.setString(paramIdx++, pair.second)
                stmt.setString(paramIdx++, pair.first)
                stmt.setString(paramIdx++, pair.second)
                extraWhere.bindTo(stmt, dialect, startIndex = paramIdx)
                paramIdx += extraWhere.params.size
            }
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val key = encodeServerRatingKey(rs.getString(1), rs.getString(2))
                    val existing = result[key] ?: continue
                    val thumb = rs.getString(5)?.takeIf { it.isNotBlank() } ?: continue
                    result[key] =
                        existing.copy(
                            thumbServerId = rs.getString(3),
                            thumbRatingKey = rs.getString(4),
                            thumbPath = thumb,
                        )
                }
            }
        }
    }
}

private fun lookupLatestScopedRatingKeysLateralPg(
    jdbc: Connection,
    dialect: SqlDialectOps,
    decodedKeys: List<Pair<String, Pair<String, String>>>,
    extraWhere: PreparedQuery,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val lateralWhere =
        buildWhere(dialect) {
            andRaw("p.server_id = k.sid")
            andRaw("p.rating_key = k.rk")
            andQuery(extraWhere)
        }
    val query =
        buildSql(dialect) {
            append(
                """
                SELECT k.sid, k.rk, latest.server_id, latest.rating_key, latest.media_type,
                       latest.title, latest.grandparent_title, latest.thumb_path
                FROM UNNEST(
                """.trimIndent(),
            )
            textArrayParam(decodedKeys.map { it.second.first })
            append("::text[], ")
            textArrayParam(decodedKeys.map { it.second.second })
            append(
                """
                ::text[]) AS k(sid, rk)
                CROSS JOIN LATERAL (
                    SELECT p.server_id,
                           p.rating_key,
                           m.media_type,
                           m.title,
                           m.grandparent_title,
                           m.thumb_path
                    FROM playback_history p
                    JOIN history_media_dim m ON m.id = p.media_dim_id
                """.trimIndent(),
            )
            append("\n    ")
            appendQuery(lateralWhere)
            append(
                """

                    ORDER BY p.stopped_at_ms DESC, p.id DESC
                    LIMIT 1
                ) latest
                """.trimIndent(),
            )
        }
    query.forEachRow(jdbc, dialect) { rs ->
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
    val dialect = SqlDialectOps.forConnection(jdbc)
    val where = buildHistoryWhereQuery(scope, SqlColumnPrefix.P, dialect)
    // ORDER BY stopped_at_ms DESC (no id tie-break in SQL) streams directly off idx_playback_history_stopped_at,
    // idx_playback_history_user_stopped, or idx_playback_history_server_stopped with zero sort; exact id DESC
    // tie-breaking on identical timestamps is resolved while streaming.
    val query =
        buildSql(dialect) {
            append(
                "SELECT p.stopped_at_ms, p.id, p.server_id, m.rating_key, m.media_type, " +
                    "m.title, m.grandparent_title, m.thumb_path, m.year " +
                    "FROM playback_history p " +
                    "JOIN history_media_dim m ON m.id = p.media_dim_id ",
            )
            appendQuery(where)
            append(" ORDER BY p.stopped_at_ms DESC LIMIT ")
            param(scanLimit)
        }
    val tracker = RecentScanTracker(targetKeys = HashSet(remainingLatest), result = result)
    query.query(jdbc, dialect, fetchSize = RECENT_META_FETCH_SIZE) { rs ->
        while (rs.next()) {
            val stoppedAtMs = rs.getLong(1)
            if (tracker.canStopEarly(stoppedAtMs)) break
            applyRecentDimMetaRow(rs, stoppedAtMs, isShow, tracker)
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
    if (SqlDialectOps.forConnection(jdbc).supportsArrayUnnest) {
        resolveUnresolvedBatchPg(jdbc, scope, bucketsByKey, isShow, result, remainingLatest, remainingThumb)
        return
    }
    resolveUnresolvedBatchSqlite(jdbc, scope, bucketsByKey, isShow, result, remainingLatest, remainingThumb)
}

private fun resolveUnresolvedBatchSqlite(
    jdbc: Connection,
    scope: StatsQueryScope,
    bucketsByKey: Map<String, DimIdBuckets>,
    isShow: Boolean,
    result: MutableMap<String, LatestPlayMeta>,
    remainingLatest: Set<String>,
    remainingThumb: Set<String>,
) {
    val latestEntries =
        bucketsByKey.entries
            .filter { (key, bucket) -> key in remainingLatest && bucket.allIds.isNotEmpty() }
            .map { (key, bucket) -> key to bucket.allIds }
    if (latestEntries.isNotEmpty()) {
        result.putAll(queryLatestPlayMetaBatchSqlite(jdbc, scope, latestEntries, isShow))
    }

    val thumbEntries =
        bucketsByKey.entries
            .filter { (key, bucket) ->
                val existing = result[key]
                key in remainingThumb && existing != null && existing.thumbPath == null && bucket.thumbIds.isNotEmpty()
            }.map { (key, bucket) -> key to bucket.thumbIds }
    if (thumbEntries.isNotEmpty()) {
        val resolvedThumbs = queryLatestPlayMetaBatchSqlite(jdbc, scope, thumbEntries, isShow)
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

private fun queryLatestPlayMetaBatchSqlite(
    jdbc: Connection,
    scope: StatsQueryScope,
    entries: List<Pair<String, List<Long>>>,
    isShow: Boolean,
): Map<String, LatestPlayMeta> {
    val dialect = SqlDialectOps.forConnection(jdbc)
    val scopeWhere =
        buildWhere(dialect, prefix = "") {
            andHistoryScope(scope, prefix = SqlColumnPrefix.P)
        }
    val out = HashMap<String, LatestPlayMeta>(entries.size)
    val batch = ArrayList<Pair<String, List<Long>>>()
    var batchParams = 0
    val scopeParamCount = scopeWhere.params.size

    fun flushBatch() {
        if (batch.isEmpty()) return
        if (batch.size == 1) {
            val (key, ids) = batch.single()
            findLatestPlayMetaForMediaDimIds(jdbc, scope, ids, isShow)?.let { out[key] = it }
            batch.clear()
            batchParams = 0
            return
        }
        val branches =
            batch.mapIndexed { idx, (_, ids) ->
                val idPlaceholders = ids.joinToString(",") { "?" }
                val scopeClause = if (scopeWhere.sql.isBlank()) "" else " AND ${scopeWhere.sql}"
                "SELECT k, stopped_at_ms, id, server_id, rating_key, media_type, " +
                    "title, grandparent_title, thumb_path, year FROM (" +
                    "SELECT ? AS k, p.stopped_at_ms, p.id, p.server_id, m.rating_key, m.media_type, " +
                    "m.title, m.grandparent_title, m.thumb_path, m.year " +
                    "FROM playback_history p " +
                    "JOIN history_media_dim m ON m.id = p.media_dim_id " +
                    "WHERE p.media_dim_id IN ($idPlaceholders)$scopeClause " +
                    "ORDER BY p.stopped_at_ms DESC, p.id DESC LIMIT 1" +
                    ") AS d$idx"
            }.joinToString("\nUNION ALL\n")
        jdbc.prepareStatement(branches).use { stmt ->
            var paramIdx = 1
            for ((key, ids) in batch) {
                stmt.setString(paramIdx++, key)
                for (id in ids) {
                    stmt.setLong(paramIdx++, id)
                }
                if (scopeParamCount > 0) {
                    scopeWhere.bindTo(stmt, dialect, startIndex = paramIdx)
                    paramIdx += scopeParamCount
                }
            }
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    out[rs.getString(1)] = readDatedLatestPlayMeta(rs, isShow, startCol = 2).meta
                }
            }
        }
        batch.clear()
        batchParams = 0
    }

    for ((key, ids) in entries) {
        val entryParams = 1 + ids.size + scopeParamCount
        if (ids.size > MEDIA_DIM_LOOKUP_CHUNK_SIZE || entryParams > DIM_BUCKET_UNION_PARAM_LIMIT) {
            findLatestPlayMetaForMediaDimIds(jdbc, scope, ids, isShow)?.let { out[key] = it }
            continue
        }
        if (batch.isNotEmpty() && (batch.size >= DIM_BUCKET_UNION_KEY_LIMIT || batchParams + entryParams > DIM_BUCKET_UNION_PARAM_LIMIT)) {
            flushBatch()
        }
        batch += key to ids
        batchParams += entryParams
    }
    flushBatch()
    return out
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
    val dialect = SqlDialectOps.forConnection(jdbc)
    val where =
        buildWhere(dialect) {
            andRaw("p.media_dim_id = d.id")
            andHistoryScope(scope, prefix = SqlColumnPrefix.P)
        }
    val query =
        buildSql(dialect) {
            append(
                """
                SELECT DISTINCT ON (d.k)
                       d.k, latest.stopped_at_ms, latest.id, latest.server_id,
                       m.rating_key, m.media_type, m.title, m.grandparent_title, m.thumb_path, m.year
                FROM UNNEST(
                """.trimIndent(),
            )
            textArrayParam(keyDimPairs.map { it.first })
            append("::text[], ")
            bigIntArrayParam(keyDimPairs.map { it.second })
            append(
                """
                ::bigint[]) AS d(k, id)
                CROSS JOIN LATERAL (
                    SELECT p.stopped_at_ms, p.id, p.server_id, p.media_dim_id
                    FROM playback_history p
                """.trimIndent(),
            )
            append("\n    ")
            appendQuery(where)
            append(
                """

                    ORDER BY p.stopped_at_ms DESC, p.id DESC
                    LIMIT 1
                ) latest
                JOIN history_media_dim m ON m.id = latest.media_dim_id
                ORDER BY d.k, latest.stopped_at_ms DESC, latest.id DESC
                """.trimIndent(),
            )
        }
    val out = HashMap<String, LatestPlayMeta>()
    query.forEachRow(jdbc, dialect) { rs ->
        out[rs.getString(1)] = readDatedLatestPlayMeta(rs, isShow, startCol = 2).meta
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
    val dialect = SqlDialectOps.forConnection(jdbc)
    val where =
        buildWhere(dialect) {
            and { inLongs("p.media_dim_id", chunk) }
            andHistoryScope(scope, prefix = SqlColumnPrefix.P)
        }
    val query =
        buildSql(dialect) {
            append(
                "SELECT p.stopped_at_ms, p.id, p.server_id, m.rating_key, m.media_type, " +
                    "m.title, m.grandparent_title, m.thumb_path, m.year " +
                    "FROM playback_history p " +
                    "JOIN history_media_dim m ON m.id = p.media_dim_id ",
            )
            appendQuery(where)
            append(" ORDER BY p.stopped_at_ms DESC, p.id DESC LIMIT 1")
        }
    return query.query(jdbc, dialect) { rs ->
        if (!rs.next()) null else readDatedLatestPlayMeta(rs, isShow)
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
    if (!SqlDialectOps.forConnection(jdbc).supportsArrayUnnest) {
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



