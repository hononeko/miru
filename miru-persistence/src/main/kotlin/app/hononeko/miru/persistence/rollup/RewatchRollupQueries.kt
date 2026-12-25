package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.analytics.rollup.effectiveCompletions
import app.hononeko.miru.analytics.rollup.rewatchedCandidateComparator
import app.hononeko.miru.analytics.rollup.watchRatioToBp
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.sql.PreparedStatement

private const val REWATCH_RATING_KEY_CHUNK_SIZE = 500

internal fun queryMostRewatched(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    metric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
): List<RewatchedMediaRollupCandidate> {
    if (limit <= 0) return emptyList()
    if (scope.fromMs != null && scope.toMs != null && scope.fromMs > scope.toMs) return emptyList()

    val jdbc = tx.connection.connection as Connection
    val cast = SqlDialectOps.forConnection(jdbc).bigintCastSuffix
    val allCandidates = ArrayList<RankedRewatchKey>()
    allCandidates += collectRewatchedMovies(jdbc, cast, scope, watchedThresholdPercent)
    allCandidates += collectRewatchedNonMovies(jdbc, scope, watchedThresholdPercent)
    if (allCandidates.isEmpty()) return emptyList()

    val keyComp = rewatchKeyComparator(metric)
    val selected = selectTopRewatchKeysWithTies(allCandidates, keyComp, limit)
    val movieKeys = selected.filter { it.isMovie }.map { it.key }
    val nonMovieKeys = selected.filter { !it.isMovie }.map { it.key }

    val movieMeta = if (movieKeys.isEmpty()) emptyMap() else lookupLatestMovieMetadata(jdbc, scope, movieKeys)
    val nonMovieMeta =
        if (nonMovieKeys.isEmpty()) {
            emptyMap()
        } else {
            lookupLatestScopedRatingKeyMetadata(jdbc, scope, nonMovieKeys, mediaTypeLower = null, excludeMovie = true)
        }

    return selected
        .mapNotNull { candidate ->
            val meta = (if (candidate.isMovie) movieMeta[candidate.key] else nonMovieMeta[candidate.key]) ?: return@mapNotNull null
            val resolvedRatingKey = meta.thumbRatingKey ?: meta.ratingKey
            val resolvedServerId = if (meta.thumbRatingKey != null) meta.thumbServerId ?: meta.serverId else meta.serverId
            RewatchedMediaRollupCandidate(
                ratingKey = resolvedRatingKey,
                mediaType = meta.mediaType,
                title = meta.title,
                grandparentTitle = meta.grandparentTitle,
                playCount = candidate.playCount,
                watchDurationSec = candidate.watchDurationSec,
                thumbPath = meta.thumbPath,
                serverId = resolvedServerId,
                completedPlayCount = candidate.completedPlayCount,
                rewatchCount = candidate.rewatchCount,
                uniqueRewatchers = candidate.uniqueRewatchers,
            )
        }.sortedWith(rewatchedCandidateComparator(metric))
        .take(limit)
}

private fun collectRewatchedMovies(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    watchedThresholdPercent: Int,
): List<RankedRewatchKey> {
    val split = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    if (split.isEmpty) return emptyList()
    val isPersonal = scope.userIds != null
    val movieByKeyAndViewer = HashMap<String, MutableMap<String, LongArray>>()

    if (split.hasFullMonths) {
        foldFullMonthlyRewatchMoviesSql(jdbc, cast, scope, split, isPersonal, movieByKeyAndViewer)
    }
    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialRewatchMoviesSql(jdbc, scope, partial, isPersonal, movieByKeyAndViewer)
    }

    return buildRewatchKeysFromViewerMap(movieByKeyAndViewer, isMovie = true, isPersonal = isPersonal, watchedThresholdPercent)
}

private fun foldFullMonthlyRewatchMoviesSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    isPersonal: Boolean,
    target: MutableMap<String, MutableMap<String, LongArray>>,
) {
    val clauses = mutableListOf("r.media_type = 'movie'")
    val params = mutableListOf<Any>()
    scope.serverId?.let {
        clauses += "r.server_id = ?"
        params += it
    }
    appendUserFilter(clauses, params, scope.userIds, prefix = SqlColumnPrefix.R)
    split.fullFromMonth?.let {
        clauses += "r.utc_month >= ?"
        params += it
    }
    split.fullToMonth?.let {
        clauses += "r.utc_month <= ?"
        params += it
    }
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        if (isPersonal) {
            "SELECT r.media_key, SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast, " +
                "SUM(r.completed_plays)$cast, SUM(r.watch_ratio_bp)$cast " +
                "FROM monthly_media_rollups r $whereSql GROUP BY r.media_key " +
                if (split.isFullMonthsOnly) "HAVING SUM(r.completed_plays) >= 2" else ""
        } else {
            "SELECT r.media_key, COALESCE(amu.account_id, r.user_id), " +
                "SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast, " +
                "SUM(r.completed_plays)$cast, SUM(r.watch_ratio_bp)$cast " +
                "FROM monthly_media_rollups r " +
                "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id " +
                "$whereSql GROUP BY r.media_key, COALESCE(amu.account_id, r.user_id) " +
                if (split.isFullMonthsOnly) "HAVING SUM(r.completed_plays) >= 2" else ""
        }
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val key = rs.getString(1)
                val viewerId = if (isPersonal) PERSONAL_VIEWER_KEY else rs.getString(2)
                val offset = if (isPersonal) 2 else 3
                addMediaCounts4(
                    target = target.getOrPut(key) { HashMap() },
                    key = viewerId,
                    plays = rs.getLong(offset),
                    watchSec = rs.getLong(offset + 1),
                    completed = rs.getLong(offset + 2),
                    ratioBp = rs.getLong(offset + 3),
                )
            }
        }
    }
}

private fun foldPartialRewatchMoviesSql(
    jdbc: Connection,
    scope: StatsQueryScope,
    partial: TimeRange,
    isPersonal: Boolean,
    target: MutableMap<String, MutableMap<String, LongArray>>,
) {
    val clauses = mutableListOf("LOWER(m.media_type) = 'movie'")
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), prefix = SqlColumnPrefix.P)
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        if (isPersonal) {
            "SELECT m.title, m.year, m.duration_ms, p.watched_duration_sec, p.is_watched " +
                "FROM playback_history p " +
                "JOIN history_media_dim m ON m.id = p.media_dim_id $whereSql"
        } else {
            "SELECT m.title, m.year, COALESCE(amu.account_id, p.user_id), " +
                "m.duration_ms, p.watched_duration_sec, p.is_watched " +
                "FROM playback_history p " +
                "JOIN history_media_dim m ON m.id = p.media_dim_id " +
                "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = p.user_id $whereSql"
        }
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val title = rs.getString(1)
                val year = rs.getObject(2)?.let { (it as Number).toInt() }
                val viewerId = if (isPersonal) PERSONAL_VIEWER_KEY else rs.getString(3)
                val offset = if (isPersonal) 3 else 4
                val durationMs = rs.getLong(offset)
                val watchedSec = rs.getInt(offset + 1)
                val isWatched = rs.getBoolean(offset + 2)
                val key = normalizeMovieKey(title, year)
                addMediaCounts4(
                    target = target.getOrPut(key) { HashMap() },
                    key = viewerId,
                    plays = 1L,
                    watchSec = watchedSec.toLong(),
                    completed = if (isWatched) 1L else 0L,
                    ratioBp = watchRatioToBp(watchedSec, durationMs, isWatched),
                )
            }
        }
    }
}

private fun collectRewatchedNonMovies(
    jdbc: Connection,
    scope: StatsQueryScope,
    watchedThresholdPercent: Int,
): List<RankedRewatchKey> {
    val isPersonal = scope.userIds != null
    val watchedTrue = SqlDialectOps.forConnection(jdbc).trueLiteral

    // Stage 1: Covering partial index scan on idx_playback_history_watched_rewatch (is_watched = TRUE)
    // without touching history_media_dim; Stage 2 filters out movies/tracks on the tiny candidate set.
    val stage1Clauses = mutableListOf("p.is_watched = $watchedTrue")
    val stage1Params = mutableListOf<Any>()
    appendHistoryScopeClauses(stage1Clauses, stage1Params, scope, prefix = SqlColumnPrefix.P)
    val stage1Where = "WHERE ${stage1Clauses.joinToString(" AND ")}"
    val stage1Sql =
        if (isPersonal) {
            "SELECT p.server_id, p.rating_key FROM playback_history p " +
                "$stage1Where GROUP BY p.server_id, p.rating_key HAVING COUNT(*) >= 2"
        } else {
            "SELECT p.server_id, p.rating_key, COALESCE(amu.account_id, p.user_id) " +
                "FROM playback_history p " +
                "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = p.user_id " +
                "$stage1Where GROUP BY p.server_id, p.rating_key, COALESCE(amu.account_id, p.user_id) HAVING COUNT(*) >= 2"
        }

    val candidatePairs = HashMap<String, MutableSet<String>>()
    val ratingKeysByServer = LinkedHashMap<String, LinkedHashSet<String>>()
    jdbc.prepareStatement(stage1Sql).use { stmt ->
        bindParams(stmt, stage1Params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val sid = rs.getString(1)
                val rk = rs.getString(2)
                val viewer = if (isPersonal) PERSONAL_VIEWER_KEY else rs.getString(3)
                val scopedKey = encodeServerRatingKey(sid, rk)
                candidatePairs.getOrPut(scopedKey) { HashSet() }.add(viewer)
                ratingKeysByServer.getOrPut(sid) { LinkedHashSet() }.add(rk)
            }
        }
    }
    if (candidatePairs.isEmpty()) return emptyList()

    // Stage 1.5: Filter out movies/tracks via history_media_dim before Stage 2 touches playback_history,
    // and cache media_dim_id -> duration_ms so Stage 2 skips joining history_media_dim altogether.
    val nonMovieDurationByDimId = HashMap<Long, Long>()
    val nonMovieRatingKeysByServer = resolveNonMovieRewatchRatingKeys(jdbc, ratingKeysByServer, nonMovieDurationByDimId)
    if (nonMovieRatingKeysByServer.isEmpty()) return emptyList()

    // Stage 2: Full watch_ratio_bp verification per server using idx_playback_history_server_rating_stopped
    val totals = HashMap<String, MutableMap<String, LongArray>>()
    for ((serverId, ratingKeys) in nonMovieRatingKeysByServer) {
        for (chunk in ratingKeys.chunked(REWATCH_RATING_KEY_CHUNK_SIZE)) {
            foldRewatchedNonMovieChunk(
                jdbc = jdbc,
                scope = scope,
                serverId = serverId,
                isPersonal = isPersonal,
                chunk = chunk,
                candidatePairs = candidatePairs,
                nonMovieDurationByDimId = nonMovieDurationByDimId,
                totals = totals,
            )
        }
    }

    return buildRewatchKeysFromViewerMap(totals, isMovie = false, isPersonal = isPersonal, watchedThresholdPercent)
}

private fun resolveNonMovieRewatchRatingKeys(
    jdbc: Connection,
    ratingKeysByServer: Map<String, Set<String>>,
    durationByDimId: MutableMap<Long, Long>,
): Map<String, Set<String>> {
    val filtered = LinkedHashMap<String, LinkedHashSet<String>>()
    val isPg = SqlDialectOps.forConnection(jdbc).isPostgres
    for ((serverId, ratingKeys) in ratingKeysByServer) {
        if (ratingKeys.isEmpty()) continue
        if (isPg) {
            collectNonMovieDimsForServerPg(jdbc, serverId, ratingKeys, filtered, durationByDimId)
        } else {
            for (chunk in ratingKeys.chunked(REWATCH_RATING_KEY_CHUNK_SIZE)) {
                collectNonMovieDimsForServerChunk(jdbc, serverId, chunk, filtered, durationByDimId)
            }
        }
    }
    return filtered
}

private fun collectNonMovieDimsForServerPg(
    jdbc: Connection,
    serverId: String,
    ratingKeys: Set<String>,
    filtered: MutableMap<String, LinkedHashSet<String>>,
    durationByDimId: MutableMap<Long, Long>,
) {
    val sql =
        "SELECT id, rating_key, duration_ms FROM history_media_dim " +
            "WHERE server_id = ? AND rating_key = ANY(?::text[]) AND LOWER(media_type) NOT IN ('movie', 'track', 'live_tv')"
    val rkArr = jdbc.createArrayOf("text", ratingKeys.toTypedArray())
    try {
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.setString(1, serverId)
            stmt.setArray(2, rkArr)
            readNonMovieDimRows(stmt, serverId, filtered, durationByDimId)
        }
    } finally {
        rkArr.free()
    }
}

private fun collectNonMovieDimsForServerChunk(
    jdbc: Connection,
    serverId: String,
    chunk: List<String>,
    filtered: MutableMap<String, LinkedHashSet<String>>,
    durationByDimId: MutableMap<Long, Long>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val sql =
        "SELECT id, rating_key, duration_ms FROM history_media_dim " +
            "WHERE server_id = ? AND rating_key IN ($placeholders) AND LOWER(media_type) NOT IN ('movie', 'track', 'live_tv')"
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.setString(1, serverId)
        bindParams(stmt, chunk, startIndex = 2)
        readNonMovieDimRows(stmt, serverId, filtered, durationByDimId)
    }
}

private fun readNonMovieDimRows(
    stmt: PreparedStatement,
    serverId: String,
    filtered: MutableMap<String, LinkedHashSet<String>>,
    durationByDimId: MutableMap<Long, Long>,
) {
    stmt.executeQuery().use { rs ->
        while (rs.next()) {
            val dimId = rs.getLong(1)
            val rk = rs.getString(2)
            durationByDimId[dimId] = rs.getLong(3)
            filtered.getOrPut(serverId) { LinkedHashSet() }.add(rk)
        }
    }
}

private fun foldRewatchedNonMovieChunk(
    jdbc: Connection,
    scope: StatsQueryScope,
    serverId: String,
    isPersonal: Boolean,
    chunk: List<String>,
    candidatePairs: Map<String, Set<String>>,
    nonMovieDurationByDimId: Map<Long, Long>,
    totals: MutableMap<String, MutableMap<String, LongArray>>,
) {
    val stage2Clauses =
        mutableListOf(
            "p.server_id = ?",
            "p.rating_key IN (${chunk.joinToString(",") { "?" }})",
        )
    val stage2Params = mutableListOf<Any>(serverId)
    stage2Params.addAll(chunk)
    appendHistoryScopeClauses(stage2Clauses, stage2Params, scope.copy(serverId = null), prefix = SqlColumnPrefix.P)
    val stage2Where = "WHERE ${stage2Clauses.joinToString(" AND ")}"
    val stage2Sql =
        if (isPersonal) {
            "SELECT p.server_id, p.rating_key, p.media_dim_id, p.watched_duration_sec, p.is_watched " +
                "FROM playback_history p $stage2Where"
        } else {
            "SELECT p.server_id, p.rating_key, COALESCE(amu.account_id, p.user_id), " +
                "p.media_dim_id, p.watched_duration_sec, p.is_watched " +
                "FROM playback_history p " +
                "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = p.user_id $stage2Where"
        }
    jdbc.prepareStatement(stage2Sql).use { stmt ->
        bindParams(stmt, stage2Params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val sid = rs.getString(1)
                val rk = rs.getString(2)
                val scopedKey = encodeServerRatingKey(sid, rk)
                val allowedViewers = candidatePairs[scopedKey] ?: continue
                val viewer = if (isPersonal) PERSONAL_VIEWER_KEY else rs.getString(3)
                if (viewer !in allowedViewers) continue
                val offset = if (isPersonal) 3 else 4
                val durationMs = nonMovieDurationByDimId[rs.getLong(offset)] ?: continue
                val watchedSec = rs.getInt(offset + 1)
                val isWatched = rs.getBoolean(offset + 2)
                addMediaCounts4(
                    target = totals.getOrPut(scopedKey) { HashMap() },
                    key = viewer,
                    plays = 1L,
                    watchSec = watchedSec.toLong(),
                    completed = if (isWatched) 1L else 0L,
                    ratioBp = watchRatioToBp(watchedSec, durationMs, isWatched),
                )
            }
        }
    }
}

private fun buildRewatchKeysFromViewerMap(
    byKeyAndViewer: Map<String, Map<String, LongArray>>,
    isMovie: Boolean,
    isPersonal: Boolean,
    watchedThresholdPercent: Int,
): List<RankedRewatchKey> {
    val results = ArrayList<RankedRewatchKey>()
    for ((key, viewers) in byKeyAndViewer) {
        var totalPlays = 0L
        var totalWatchSec = 0L
        var totalCompletedE = 0L
        var totalRewatches = 0L
        var uniqueRewatchers = 0
        for (vals in viewers.values) {
            val viewerE = effectiveCompletions(vals[2], vals[3], watchedThresholdPercent)
            if (viewerE >= 2L) {
                totalPlays += vals[0]
                totalWatchSec += vals[1]
                totalCompletedE += viewerE
                totalRewatches += viewerE - 1L
                uniqueRewatchers++
            }
        }
        if (uniqueRewatchers > 0) {
            results +=
                RankedRewatchKey(
                    key = key,
                    isMovie = isMovie,
                    playCount = totalPlays,
                    watchDurationSec = totalWatchSec,
                    completedPlayCount = totalCompletedE,
                    rewatchCount = totalRewatches,
                    uniqueRewatchers = if (isPersonal) null else uniqueRewatchers,
                )
        }
    }
    return results
}


private fun selectTopRewatchKeysWithTies(
    items: List<RankedRewatchKey>,
    comparator: Comparator<RankedRewatchKey>,
    limit: Int,
): List<RankedRewatchKey> = selectTopKeysWithTies(items, comparator, limit)


private fun rewatchKeyComparator(metric: TopMediaSortMetric): Comparator<RankedRewatchKey> =
    when (metric) {
        TopMediaSortMetric.PLAYS ->
            compareByDescending<RankedRewatchKey> { it.rewatchCount }
                .thenByDescending { it.completedPlayCount }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.playCount }
        TopMediaSortMetric.DURATION ->
            compareByDescending<RankedRewatchKey> { it.watchDurationSec }
                .thenByDescending { it.rewatchCount }
                .thenByDescending { it.completedPlayCount }
                .thenByDescending { it.playCount }
    }

