package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.analytics.rollup.topTrackCandidateComparator
import app.hononeko.miru.domain.MOVIE_KEY_YEAR_SEPARATOR
import app.hononeko.miru.domain.foldTitleForGraph
import app.hononeko.miru.domain.normalizeTrackKey
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.buildWhere
import app.hononeko.miru.persistence.jdbcConnection
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopMusicStatsRollup
import app.hononeko.miru.persistence.model.TopTrackRollupCandidate
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection

private data class RankedTrackKey(
    val key: String,
    val playCount: Long,
    val listenDurationSec: Long,
    val uniqueListeners: Int?,
)

private data class RankedTrackRollupResult(
    val totalPlays: Long,
    val totalListenDurationSec: Long,
    val uniqueTracksCount: Int,
    val topTracks: List<RankedTrackKey>,
)

private data class LatestTrackMeta(
    val serverId: String,
    val ratingKey: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val thumbServerId: String?,
    val thumbRatingKey: String?,
    val thumbPath: String?,
)

private data class DatedLatestTrackMeta(
    val stoppedAtMs: Long,
    val playId: String,
    val meta: LatestTrackMeta,
)

private data class TrackDimIdBuckets(
    val allIds: MutableList<Long> = ArrayList(),
    val albumIds: MutableList<Long> = ArrayList(),
    val thumbIds: MutableList<Long> = ArrayList(),
)

private fun parseTrackKey(trackKey: String): Pair<String, String> {
    val sepIdx = trackKey.indexOf(MOVIE_KEY_YEAR_SEPARATOR)
    return if (sepIdx >= 0) {
        trackKey.substring(0, sepIdx) to trackKey.substring(sepIdx + 1)
    } else {
        "" to trackKey
    }
}

private fun topTrackKeyComparator(metric: TopMediaSortMetric): Comparator<RankedTrackKey> =
    when (metric) {
        TopMediaSortMetric.PLAYS ->
            compareByDescending<RankedTrackKey> { it.playCount }.thenByDescending { it.listenDurationSec }
        TopMediaSortMetric.DURATION ->
            compareByDescending<RankedTrackKey> { it.listenDurationSec }.thenByDescending { it.playCount }
    }

/**
 * Aggregates music (`media_type = 'track'`) plays across [scope] into listening totals and ranked top tracks,
 * using `monthly_media_rollups` for full UTC months and `playback_history` only for boundary partial months,
 * then resolving latest track metadata (title, artist, album, artwork) only for the winning top tracks.
 */
internal fun queryTopMusicTracks(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    metric: TopMediaSortMetric,
    limit: Int,
): TopMusicStatsRollup {
    val split = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    if (split.isEmpty) return TopMusicStatsRollup.EMPTY

    val jdbc = tx.jdbcConnection()
    val dialect = SqlDialectOps.forConnection(jdbc)
    val isPersonal = scope.userIds != null
    val safeLimit = limit.coerceAtLeast(0)

    val ranked =
        if (split.isFullMonthsOnly && safeLimit > 0) {
            queryFullMonthlyTracksRankedSql(jdbc, dialect, scope, split, isPersonal, metric, safeLimit)
        } else {
            queryMixedMonthlyTracksRollup(jdbc, dialect, scope, split, isPersonal, metric, safeLimit)
        }

    if (ranked.uniqueTracksCount == 0) return TopMusicStatsRollup.EMPTY
    if (safeLimit == 0 || ranked.topTracks.isEmpty()) {
        return TopMusicStatsRollup(
            totalPlays = ranked.totalPlays,
            totalListenDurationSec = ranked.totalListenDurationSec,
            uniqueTracksCount = ranked.uniqueTracksCount,
            topTracks = emptyList(),
        )
    }

    val metaByKey = lookupLatestTrackMetadataFromDims(jdbc, scope, ranked.topTracks.map { it.key })
    val resolvedTracks =
        ranked.topTracks
            .mapNotNull { candidate ->
                val meta = metaByKey[candidate.key] ?: return@mapNotNull null
                val resolvedServerId = meta.thumbServerId ?: meta.serverId
                val resolvedRatingKey = meta.thumbRatingKey ?: meta.ratingKey
                TopTrackRollupCandidate(
                    ratingKey = resolvedRatingKey,
                    title = meta.title,
                    artist = meta.artist,
                    album = meta.album,
                    playCount = candidate.playCount,
                    listenDurationSec = candidate.listenDurationSec,
                    thumbPath = meta.thumbPath,
                    serverId = resolvedServerId,
                    uniqueListeners = candidate.uniqueListeners,
                )
            }.sortedWith(topTrackCandidateComparator(metric))
            .take(safeLimit)

    return TopMusicStatsRollup(
        totalPlays = ranked.totalPlays,
        totalListenDurationSec = ranked.totalListenDurationSec,
        uniqueTracksCount = ranked.uniqueTracksCount,
        topTracks = resolvedTracks,
    )
}

private fun queryFullMonthlyTracksRankedSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    isPersonal: Boolean,
    metric: TopMediaSortMetric,
    limit: Int,
): RankedTrackRollupResult {
    val cast = dialect.bigintCastSuffix
    val where =
        buildWhere(dialect) {
            andRaw("r.media_type = 'track'")
            andMonthlyRollupScope(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth, prefix = SqlColumnPrefix.R)
        }
    val orderSql =
        when (metric) {
            TopMediaSortMetric.PLAYS -> "pc DESC, wd DESC"
            TopMediaSortMetric.DURATION -> "wd DESC, pc DESC"
        }
    val query =
        buildSql(dialect) {
            if (isPersonal) {
                append(
                    """
                    WITH agg AS (
                        SELECT r.media_key,
                               SUM(r.play_count)$cast AS pc,
                               SUM(r.watch_duration_sec)$cast AS wd
                        FROM monthly_media_rollups r
                    """.trimIndent(),
                )
                append("\n")
                appendQuery(where)
                append(
                    """

                        GROUP BY r.media_key
                    ),
                    ranked AS (
                        SELECT media_key, pc, wd,
                               COUNT(*) OVER () AS unique_count,
                               SUM(pc) OVER ()$cast AS grand_plays,
                               SUM(wd) OVER ()$cast AS grand_duration,
                               RANK() OVER (ORDER BY $orderSql) AS rnk
                        FROM agg
                    )
                    SELECT media_key, pc, wd, unique_count, grand_plays, grand_duration
                    FROM ranked
                    WHERE rnk <= 
                    """.trimIndent(),
                )
                param(limit)
            } else {
                append(
                    """
                    WITH agg AS (
                        SELECT r.media_key,
                               SUM(r.play_count)$cast AS pc,
                               SUM(r.watch_duration_sec)$cast AS wd,
                               COUNT(DISTINCT COALESCE(amu.account_id, r.user_id)) AS ul
                        FROM monthly_media_rollups r
                        LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id
                    """.trimIndent(),
                )
                append("\n")
                appendQuery(where)
                append(
                    """

                        GROUP BY r.media_key
                    ),
                    ranked AS (
                        SELECT media_key, pc, wd, ul,
                               COUNT(*) OVER () AS unique_count,
                               SUM(pc) OVER ()$cast AS grand_plays,
                               SUM(wd) OVER ()$cast AS grand_duration,
                               RANK() OVER (ORDER BY $orderSql) AS rnk
                        FROM agg
                    )
                    SELECT media_key, pc, wd, ul, unique_count, grand_plays, grand_duration
                    FROM ranked
                    WHERE rnk <= 
                    """.trimIndent(),
                )
                param(limit)
            }
        }

    var totalPlays = 0L
    var totalDuration = 0L
    var uniqueCount = 0
    val candidates = ArrayList<RankedTrackKey>()
    query.forEachRow(jdbc, dialect) { rs ->
        val key = rs.getString(1)
        val plays = rs.getLong(2)
        val duration = rs.getLong(3)
        if (isPersonal) {
            uniqueCount = rs.getInt(4)
            totalPlays = rs.getLong(5)
            totalDuration = rs.getLong(6)
            candidates += RankedTrackKey(key, plays, duration, uniqueListeners = null)
        } else {
            val listeners = rs.getInt(4)
            uniqueCount = rs.getInt(5)
            totalPlays = rs.getLong(6)
            totalDuration = rs.getLong(7)
            candidates += RankedTrackKey(key, plays, duration, uniqueListeners = listeners)
        }
    }
    return RankedTrackRollupResult(totalPlays, totalDuration, uniqueCount, candidates)
}

private fun queryMixedMonthlyTracksRollup(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    isPersonal: Boolean,
    metric: TopMediaSortMetric,
    limit: Int,
): RankedTrackRollupResult {
    val totals = HashMap<String, LongArray>()
    val listenersByTrack = if (isPersonal) null else HashMap<String, MutableSet<String>>()

    if (split.hasFullMonths) {
        foldFullMonthlyTracksSql(jdbc, dialect, scope, split, isPersonal, totals, listenersByTrack)
    }
    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialMonthlyTracksSql(jdbc, dialect, scope, partial, isPersonal, totals, listenersByTrack)
    }
    if (totals.isEmpty()) {
        return RankedTrackRollupResult(0L, 0L, 0, emptyList())
    }

    var totalPlays = 0L
    var totalDuration = 0L
    val all = ArrayList<RankedTrackKey>(totals.size)
    for ((key, vals) in totals) {
        totalPlays += vals[0]
        totalDuration += vals[1]
        if (limit > 0) {
            all +=
                RankedTrackKey(
                    key = key,
                    playCount = vals[0],
                    listenDurationSec = vals[1],
                    uniqueListeners = listenersByTrack?.get(key)?.size,
                )
        }
    }
    val top = if (limit > 0) selectTopKeysWithTies(all, topTrackKeyComparator(metric), limit) else emptyList()
    return RankedTrackRollupResult(totalPlays, totalDuration, totals.size, top)
}

private fun foldFullMonthlyTracksSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    isPersonal: Boolean,
    totals: MutableMap<String, LongArray>,
    listenersByTrack: MutableMap<String, MutableSet<String>>?,
) {
    val cast = dialect.bigintCastSuffix
    val where =
        buildWhere(dialect) {
            andRaw("r.media_type = 'track'")
            andMonthlyRollupScope(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth, prefix = SqlColumnPrefix.R)
        }
    val query =
        buildSql(dialect) {
            if (isPersonal) {
                append(
                    "SELECT r.media_key, SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast " +
                        "FROM monthly_media_rollups r ",
                )
                appendQuery(where)
                append(" GROUP BY r.media_key")
            } else {
                append(
                    "SELECT r.media_key, COALESCE(amu.account_id, r.user_id), " +
                        "SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast " +
                        "FROM monthly_media_rollups r " +
                        "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id ",
                )
                appendQuery(where)
                append(" GROUP BY r.media_key, COALESCE(amu.account_id, r.user_id)")
            }
        }
    query.forEachRow(jdbc, dialect) { rs ->
        val key = rs.getString(1)
        if (isPersonal) {
            addDimensionCounts(totals, key, rs.getLong(2), rs.getLong(3))
        } else {
            val viewerId = rs.getString(2)
            addDimensionCounts(totals, key, rs.getLong(3), rs.getLong(4))
            listenersByTrack?.getOrPut(key) { HashSet() }?.add(viewerId)
        }
    }
}

private fun foldPartialMonthlyTracksSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    partial: TimeRange,
    isPersonal: Boolean,
    totals: MutableMap<String, LongArray>,
    listenersByTrack: MutableMap<String, MutableSet<String>>?,
) {
    val where =
        buildWhere(dialect) {
            andRaw("LOWER(m.media_type) = 'track'")
            andHistoryScope(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), prefix = SqlColumnPrefix.P)
        }
    val query =
        buildSql(dialect) {
            if (isPersonal) {
                append(
                    "SELECT m.title, m.grandparent_title, p.watched_duration_sec " +
                        "FROM playback_history p " +
                        "JOIN history_media_dim m ON m.id = p.media_dim_id ",
                )
            } else {
                append(
                    "SELECT m.title, m.grandparent_title, p.watched_duration_sec, COALESCE(amu.account_id, p.user_id) " +
                        "FROM playback_history p " +
                        "JOIN history_media_dim m ON m.id = p.media_dim_id " +
                        "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = p.user_id ",
                )
            }
            appendQuery(where)
        }
    query.forEachRow(jdbc, dialect) { rs ->
        val title = rs.getString(1)
        val artist = rs.getString(2)?.trim()?.takeIf { it.isNotEmpty() }
        val listenSec = rs.getInt(3).coerceAtLeast(0).toLong()
        val key = normalizeTrackKey(artist, title)
        addDimensionCounts(totals, key, 1L, listenSec)
        if (!isPersonal) {
            listenersByTrack?.getOrPut(key) { HashSet() }?.add(rs.getString(4))
        }
    }
}

private fun lookupLatestTrackMetadataFromDims(
    jdbc: Connection,
    scope: StatsQueryScope,
    trackKeys: List<String>,
): Map<String, LatestTrackMeta> {
    if (trackKeys.isEmpty()) return emptyMap()
    val targetKeys = LinkedHashSet(trackKeys)
    val bucketsByKey = HashMap<String, TrackDimIdBuckets>(targetKeys.size)
    val foldedTitles = LinkedHashSet<String>(targetKeys.size)
    for (key in targetKeys) {
        val (_, title) = parseTrackKey(key)
        val foldedTitle = foldTitleForGraph(title)
        if (foldedTitle.isNotEmpty()) {
            foldedTitles += foldedTitle
        }
    }
    val matchedEntityIds = collectTrackDimBucketsByFoldedTitles(jdbc, foldedTitles, targetKeys, bucketsByKey)

    val missingAfterGraph = targetKeys.filterTo(LinkedHashSet()) { it !in bucketsByKey }
    if (missingAfterGraph.isNotEmpty()) {
        val rollupEntityIds = lookupMediaEntityIdsFromRollups(jdbc, "track", missingAfterGraph) - matchedEntityIds
        if (rollupEntityIds.isNotEmpty()) {
            collectTrackDimBucketsByEntityIds(jdbc, rollupEntityIds, missingAfterGraph, bucketsByKey)
        }
        val stillMissing = missingAfterGraph.filterTo(LinkedHashSet()) { it !in bucketsByKey }
        if (stillMissing.isNotEmpty()) {
            collectUnlinkedTrackDimBuckets(jdbc, stillMissing, bucketsByKey)
        }
    }

    val result = HashMap<String, LatestTrackMeta>(targetKeys.size)
    resolveTrackMetaBuckets(jdbc, scope, bucketsByKey, result)

    val unresolvedKeys = targetKeys.filterTo(LinkedHashSet()) { it !in result }
    if (unresolvedKeys.isNotEmpty()) {
        val fallbackBuckets = HashMap<String, TrackDimIdBuckets>(unresolvedKeys.size)
        val rollupEntityIds = lookupMediaEntityIdsFromRollups(jdbc, "track", unresolvedKeys) - matchedEntityIds
        if (rollupEntityIds.isNotEmpty()) {
            collectTrackDimBucketsByEntityIds(jdbc, rollupEntityIds, unresolvedKeys, fallbackBuckets)
        }
        collectUnlinkedTrackDimBuckets(jdbc, unresolvedKeys, fallbackBuckets)
        if (fallbackBuckets.isNotEmpty()) {
            resolveTrackMetaBuckets(jdbc, scope, fallbackBuckets, result)
        }
        val stillUnresolved = unresolvedKeys.filterTo(LinkedHashSet()) { it !in result }
        if (stillUnresolved.isNotEmpty()) {
            val allFallbackBuckets = HashMap<String, TrackDimIdBuckets>(stillUnresolved.size)
            collectAllTrackDimBuckets(jdbc, scope.serverId, stillUnresolved, allFallbackBuckets)
            if (allFallbackBuckets.isNotEmpty()) {
                resolveTrackMetaBuckets(jdbc, scope, allFallbackBuckets, result)
            }
        }
    }
    return result
}

private fun resolveTrackMetaBuckets(
    jdbc: Connection,
    scope: StatsQueryScope,
    bucketsByKey: Map<String, TrackDimIdBuckets>,
    result: MutableMap<String, LatestTrackMeta>,
) {
    if (SqlDialectOps.forConnection(jdbc).supportsArrayUnnest) {
        resolveTrackMetaBatchPg(jdbc, scope, bucketsByKey, result)
    } else {
        resolveTrackMetaPerKey(jdbc, scope, bucketsByKey, result)
    }
}

private fun collectAllTrackDimBuckets(
    jdbc: Connection,
    serverId: String?,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, TrackDimIdBuckets>,
) {
    val sql =
        if (serverId != null) {
            "SELECT id, grandparent_title, title, parent_title, thumb_path FROM history_media_dim " +
                "WHERE server_id = ? AND LOWER(media_type) = 'track'"
        } else {
            "SELECT id, grandparent_title, title, parent_title, thumb_path FROM history_media_dim " +
                "WHERE LOWER(media_type) = 'track'"
        }
    jdbc.prepareStatement(sql).use { stmt ->
        if (serverId != null) stmt.setString(1, serverId)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = normalizeTrackKey(rs.getString(2), rs.getString(3))
                if (key !in targetKeys) continue
                addTrackDimBucket(bucketsByKey, key, rs.getLong(1), rs.getString(4), rs.getString(5))
            }
        }
    }
}

private fun collectTrackDimBucketsByFoldedTitles(
    jdbc: Connection,
    foldedTitles: Set<String>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, TrackDimIdBuckets>,
): Set<Long> {
    if (foldedTitles.isEmpty()) return emptySet()
    val entityIds = LinkedHashSet<Long>(foldedTitles.size)
    for (chunk in foldedTitles.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        collectTrackDimBucketsByTitleChunk(jdbc, chunk, targetKeys, bucketsByKey, entityIds)
    }
    return entityIds
}

private fun collectTrackDimBucketsByTitleChunk(
    jdbc: Connection,
    chunk: List<String>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, TrackDimIdBuckets>,
    entityIds: MutableSet<Long>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val sql =
        "SELECT d.id, d.grandparent_title, d.title, d.parent_title, d.thumb_path, e.id " +
            "FROM media_entities e " +
            "JOIN history_media_dim d ON d.media_entity_id = e.id " +
            "WHERE e.media_type = 'track' AND e.norm_title IN ($placeholders) AND LOWER(d.media_type) = 'track'"
    jdbc.prepareStatement(sql).use { stmt ->
        chunk.forEachIndexed { idx, title -> stmt.setString(idx + 1, title) }
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                entityIds += rs.getLong(6)
                val key = normalizeTrackKey(rs.getString(2), rs.getString(3))
                if (key !in targetKeys) continue
                addTrackDimBucket(bucketsByKey, key, rs.getLong(1), rs.getString(4), rs.getString(5))
            }
        }
    }
}

private fun addTrackDimBucket(
    bucketsByKey: MutableMap<String, TrackDimIdBuckets>,
    trackKey: String,
    id: Long,
    rawAlbum: String?,
    rawThumb: String?,
) {
    val album = rawAlbum?.trim()?.takeIf { it.isNotEmpty() }
    val thumb = rawThumb?.trim()?.takeIf { it.isNotEmpty() }
    val bucket = bucketsByKey.getOrPut(trackKey) { TrackDimIdBuckets() }
    bucket.allIds += id
    if (album != null) bucket.albumIds += id
    if (thumb != null) bucket.thumbIds += id
}

private fun collectTrackDimBucketsByEntityIds(
    jdbc: Connection,
    entityIds: Set<Long>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, TrackDimIdBuckets>,
) {
    if (entityIds.isEmpty()) return
    for (chunk in entityIds.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        collectTrackDimBucketsChunk(jdbc, chunk, targetKeys, bucketsByKey)
    }
}

private fun collectTrackDimBucketsChunk(
    jdbc: Connection,
    chunk: List<Long>,
    targetKeys: Set<String>,
    bucketsByKey: MutableMap<String, TrackDimIdBuckets>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val sql =
        "SELECT id, grandparent_title, title, parent_title, thumb_path FROM history_media_dim " +
            "WHERE media_entity_id IN ($placeholders) AND LOWER(media_type) = 'track'"
    jdbc.prepareStatement(sql).use { stmt ->
        chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = normalizeTrackKey(rs.getString(2), rs.getString(3))
                if (key !in targetKeys) continue
                addTrackDimBucket(bucketsByKey, key, rs.getLong(1), rs.getString(4), rs.getString(5))
            }
        }
    }
}

private fun collectUnlinkedTrackDimBuckets(
    jdbc: Connection,
    fallbackKeys: Set<String>,
    bucketsByKey: MutableMap<String, TrackDimIdBuckets>,
) {
    val sql =
        "SELECT id, grandparent_title, title, parent_title, thumb_path FROM history_media_dim " +
            "WHERE media_entity_id IS NULL AND LOWER(media_type) = 'track'"
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = normalizeTrackKey(rs.getString(2), rs.getString(3))
                if (key !in fallbackKeys) continue
                addTrackDimBucket(bucketsByKey, key, rs.getLong(1), rs.getString(4), rs.getString(5))
            }
        }
    }
}

private fun resolveTrackMetaPerKey(
    jdbc: Connection,
    scope: StatsQueryScope,
    bucketsByKey: Map<String, TrackDimIdBuckets>,
    result: MutableMap<String, LatestTrackMeta>,
) {
    for ((key, bucket) in bucketsByKey) {
        var meta = findLatestTrackMetaForDimIds(jdbc, scope, bucket.allIds) ?: continue
        if (meta.album == null && bucket.albumIds.isNotEmpty()) {
            val albumMeta = findLatestTrackMetaForDimIds(jdbc, scope, bucket.albumIds)
            if (albumMeta?.album != null) {
                meta = meta.copy(album = albumMeta.album)
            }
        }
        if (meta.thumbPath == null && bucket.thumbIds.isNotEmpty()) {
            val thumbMeta = findLatestTrackMetaForDimIds(jdbc, scope, bucket.thumbIds)
            if (thumbMeta?.thumbPath != null) {
                meta =
                    meta.copy(
                        thumbServerId = thumbMeta.serverId,
                        thumbRatingKey = thumbMeta.ratingKey,
                        thumbPath = thumbMeta.thumbPath,
                    )
            }
        }
        result[key] = meta
    }
}

private fun resolveTrackMetaBatchPg(
    jdbc: Connection,
    scope: StatsQueryScope,
    bucketsByKey: Map<String, TrackDimIdBuckets>,
    result: MutableMap<String, LatestTrackMeta>,
) {
    val latestPairs = ArrayList<Pair<String, Long>>()
    for ((key, bucket) in bucketsByKey) {
        for (id in bucket.allIds) latestPairs += key to id
    }
    if (latestPairs.isNotEmpty()) {
        result.putAll(queryLatestTrackMetaBatchPg(jdbc, scope, latestPairs))
    }

    val albumPairs = ArrayList<Pair<String, Long>>()
    for ((key, bucket) in bucketsByKey) {
        val existing = result[key] ?: continue
        if (existing.album == null && bucket.albumIds.isNotEmpty()) {
            for (id in bucket.albumIds) albumPairs += key to id
        }
    }
    if (albumPairs.isNotEmpty()) {
        for ((key, albumMeta) in queryLatestTrackMetaBatchPg(jdbc, scope, albumPairs)) {
            val existing = result[key] ?: continue
            if (albumMeta.album != null) {
                result[key] = existing.copy(album = albumMeta.album)
            }
        }
    }

    val thumbPairs = ArrayList<Pair<String, Long>>()
    for ((key, bucket) in bucketsByKey) {
        val existing = result[key] ?: continue
        if (existing.thumbPath == null && bucket.thumbIds.isNotEmpty()) {
            for (id in bucket.thumbIds) thumbPairs += key to id
        }
    }
    if (thumbPairs.isNotEmpty()) {
        for ((key, thumbMeta) in queryLatestTrackMetaBatchPg(jdbc, scope, thumbPairs)) {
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

private fun queryLatestTrackMetaBatchPg(
    jdbc: Connection,
    scope: StatsQueryScope,
    keyDimPairs: List<Pair<String, Long>>,
): Map<String, LatestTrackMeta> {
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
                       m.rating_key, m.title, m.grandparent_title, m.parent_title, m.thumb_path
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
    val out = HashMap<String, LatestTrackMeta>()
    query.forEachRow(jdbc, dialect) { rs ->
        out[rs.getString(1)] = readDatedLatestTrackMeta(rs, startCol = 2).meta
    }
    return out
}

private fun findLatestTrackMetaForDimIds(
    jdbc: Connection,
    scope: StatsQueryScope,
    mediaDimIds: List<Long>,
): LatestTrackMeta? {
    if (mediaDimIds.isEmpty()) return null
    var best: DatedLatestTrackMeta? = null
    for (chunk in mediaDimIds.chunked(MEDIA_DIM_LOOKUP_CHUNK_SIZE)) {
        val candidate = queryChunkLatestTrackMeta(jdbc, scope, chunk) ?: continue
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

private fun queryChunkLatestTrackMeta(
    jdbc: Connection,
    scope: StatsQueryScope,
    chunk: List<Long>,
): DatedLatestTrackMeta? {
    val dialect = SqlDialectOps.forConnection(jdbc)
    val where =
        buildWhere(dialect) {
            and { inLongs("p.media_dim_id", chunk) }
            andHistoryScope(scope, prefix = SqlColumnPrefix.P)
        }
    val query =
        buildSql(dialect) {
            append(
                "SELECT p.stopped_at_ms, p.id, p.server_id, m.rating_key, m.title, " +
                    "m.grandparent_title, m.parent_title, m.thumb_path " +
                    "FROM playback_history p " +
                    "JOIN history_media_dim m ON m.id = p.media_dim_id ",
            )
            appendQuery(where)
            append(" ORDER BY p.stopped_at_ms DESC, p.id DESC LIMIT 1")
        }
    return query.query(jdbc, dialect) { rs ->
        if (!rs.next()) null else readDatedLatestTrackMeta(rs)
    }
}

private fun readDatedLatestTrackMeta(
    rs: java.sql.ResultSet,
    startCol: Int = 1,
): DatedLatestTrackMeta {
    val sid = rs.getString(startCol + 2)
    val rk = rs.getString(startCol + 3)
    val title = rs.getString(startCol + 4)
    val artist = rs.getString(startCol + 5)?.trim()?.takeIf { it.isNotEmpty() }
    val album = rs.getString(startCol + 6)?.trim()?.takeIf { it.isNotEmpty() }
    val thumb = rs.getString(startCol + 7)?.trim()?.takeIf { it.isNotEmpty() }
    return DatedLatestTrackMeta(
        stoppedAtMs = rs.getLong(startCol),
        playId = rs.getString(startCol + 1),
        meta =
            LatestTrackMeta(
                serverId = sid,
                ratingKey = rk,
                title = title,
                artist = artist,
                album = album,
                thumbServerId = if (thumb != null) sid else null,
                thumbRatingKey = if (thumb != null) rk else null,
                thumbPath = thumb,
            ),
    )
}

