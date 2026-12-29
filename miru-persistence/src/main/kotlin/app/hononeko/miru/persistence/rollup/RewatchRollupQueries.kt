package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.analytics.rollup.effectiveCompletions
import app.hononeko.miru.analytics.rollup.rewatchedCandidateComparator
import app.hononeko.miru.analytics.rollup.watchRatioToBp
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.buildWhere
import app.hononeko.miru.persistence.jdbcConnection
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.sql.ResultSet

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

    val jdbc = tx.jdbcConnection()
    val dialect = SqlDialectOps.forConnection(jdbc)
    val allCandidates = ArrayList<RankedRewatchKey>()
    allCandidates += collectRewatchedMovies(jdbc, dialect, scope, watchedThresholdPercent)
    allCandidates += collectRewatchedNonMovies(jdbc, dialect, scope, watchedThresholdPercent)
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
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    watchedThresholdPercent: Int,
): List<RankedRewatchKey> {
    val split = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    if (split.isEmpty) return emptyList()
    val isPersonal = scope.userIds != null
    val movieByKeyAndViewer = HashMap<String, MutableMap<String, LongArray>>()

    if (!isRollupStateReady(jdbc)) {
        foldPartialRewatchMoviesSql(jdbc, dialect, scope, scope.fromMs, scope.toMs, isPersonal, movieByKeyAndViewer)
        return buildRewatchKeysFromViewerMap(movieByKeyAndViewer, isMovie = true, isPersonal = isPersonal, watchedThresholdPercent)
    }

    if (split.hasFullMonths) {
        foldFullMonthlyRewatchMoviesSql(jdbc, dialect, scope, split, isPersonal, movieByKeyAndViewer)
    }
    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        val daySplit = splitRangeByUtcDay(partial.fromMs, partial.toMs)
        if (daySplit.hasFullDays) {
            foldFullDailyRewatchMoviesSql(jdbc, dialect, scope, daySplit, isPersonal, movieByKeyAndViewer)
        }
        for (dayPartial in listOfNotNull(daySplit.partialStart, daySplit.partialEnd)) {
            foldPartialRewatchMoviesSql(jdbc, dialect, scope, dayPartial.fromMs, dayPartial.toMs, isPersonal, movieByKeyAndViewer)
        }
    }

    return buildRewatchKeysFromViewerMap(movieByKeyAndViewer, isMovie = true, isPersonal = isPersonal, watchedThresholdPercent)
}

private fun foldFullMonthlyRewatchMoviesSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    isPersonal: Boolean,
    target: MutableMap<String, MutableMap<String, LongArray>>,
) {
    val cast = dialect.bigintCastSuffix
    val where =
        buildWhere(dialect) {
            andRaw("r.media_type = 'movie'")
            andMonthlyRollupScope(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth, prefix = SqlColumnPrefix.R)
        }
    val query =
        buildSql(dialect) {
            if (isPersonal) {
                append(
                    "SELECT r.media_key, SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast, " +
                        "SUM(r.completed_plays)$cast, SUM(r.watch_ratio_bp)$cast " +
                        "FROM monthly_media_rollups r ",
                )
                appendQuery(where)
                append(" GROUP BY r.media_key ")
            } else {
                append(
                    "SELECT r.media_key, COALESCE(amu.account_id, r.user_id), " +
                        "SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast, " +
                        "SUM(r.completed_plays)$cast, SUM(r.watch_ratio_bp)$cast " +
                        "FROM monthly_media_rollups r " +
                        "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id ",
                )
                appendQuery(where)
                append(" GROUP BY r.media_key, COALESCE(amu.account_id, r.user_id) ")
            }
            if (split.isFullMonthsOnly) {
                append("HAVING SUM(r.completed_plays) >= 2")
            }
        }
    query.forEachRow(jdbc, dialect) { rs ->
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

private fun foldFullDailyRewatchMoviesSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: DailyRangeSplit,
    isPersonal: Boolean,
    target: MutableMap<String, MutableMap<String, LongArray>>,
) {
    val cast = dialect.bigintCastSuffix
    val where =
        buildWhere(dialect) {
            andRaw("r.media_type = 'movie'")
            andDailyRollupScope(scope.serverId, scope.userIds, split.fullFromDay, split.fullToDay, prefix = SqlColumnPrefix.R)
        }
    val query =
        buildSql(dialect) {
            if (isPersonal) {
                append(
                    "SELECT r.media_key, SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast, " +
                        "SUM(r.completed_plays)$cast, SUM(r.watch_ratio_bp)$cast " +
                        "FROM daily_media_rollups r ",
                )
                appendQuery(where)
                append(" GROUP BY r.media_key")
            } else {
                append(
                    "SELECT r.media_key, COALESCE(amu.account_id, r.user_id), " +
                        "SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast, " +
                        "SUM(r.completed_plays)$cast, SUM(r.watch_ratio_bp)$cast " +
                        "FROM daily_media_rollups r " +
                        "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id ",
                )
                appendQuery(where)
                append(" GROUP BY r.media_key, COALESCE(amu.account_id, r.user_id)")
            }
        }
    query.forEachRow(jdbc, dialect) { rs ->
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

@Suppress("LongParameterList")
private fun foldPartialRewatchMoviesSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    fromMs: Long?,
    toMs: Long?,
    isPersonal: Boolean,
    target: MutableMap<String, MutableMap<String, LongArray>>,
) {
    val cast = dialect.bigintCastSuffix
    val trueLit = dialect.trueLiteral
    val ratioExpr = dialect.watchRatioBpExpr("p.watched_duration_sec", "m.duration_ms", "p.is_watched")
    val where =
        buildWhere(dialect) {
            andRaw("LOWER(m.media_type) = 'movie'")
            andHistoryScope(scope.copy(fromMs = fromMs, toMs = toMs), prefix = SqlColumnPrefix.P)
        }
    val query =
        buildSql(dialect) {
            if (isPersonal) {
                append(
                    "SELECT m.title, m.year, COUNT(*)$cast, COALESCE(SUM(p.watched_duration_sec)$cast, 0), " +
                        "COALESCE(SUM(CASE WHEN p.is_watched = $trueLit THEN 1 ELSE 0 END)$cast, 0), " +
                        "COALESCE(SUM($ratioExpr)$cast, 0) " +
                        "FROM playback_history p " +
                        "JOIN history_media_dim m ON m.id = p.media_dim_id ",
                )
                appendQuery(where)
                append(" GROUP BY p.media_dim_id, m.title, m.year")
            } else {
                append(
                    "SELECT m.title, m.year, COALESCE(amu.account_id, p.user_id), " +
                        "COUNT(*)$cast, COALESCE(SUM(p.watched_duration_sec)$cast, 0), " +
                        "COALESCE(SUM(CASE WHEN p.is_watched = $trueLit THEN 1 ELSE 0 END)$cast, 0), " +
                        "COALESCE(SUM($ratioExpr)$cast, 0) " +
                        "FROM playback_history p " +
                        "JOIN history_media_dim m ON m.id = p.media_dim_id " +
                        "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = p.user_id ",
                )
                appendQuery(where)
                append(" GROUP BY p.media_dim_id, m.title, m.year, COALESCE(amu.account_id, p.user_id)")
            }
        }
    query.forEachRow(jdbc, dialect) { rs ->
        val title = rs.getString(1)
        val year = rs.getObject(2)?.let { (it as Number).toInt() }
        val viewerId = if (isPersonal) PERSONAL_VIEWER_KEY else rs.getString(3)
        val offset = if (isPersonal) 3 else 4
        val key = normalizeMovieKey(title, year)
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

private fun collectRewatchedNonMovies(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    watchedThresholdPercent: Int,
): List<RankedRewatchKey> {
    val isPersonal = scope.userIds != null
    val watchedTrue = dialect.trueLiteral

    // Stage 1: Covering partial index scan on idx_playback_history_watched_rewatch (is_watched = TRUE)
    // without touching history_media_dim; Stage 2 filters out movies/tracks on the tiny candidate set.
    val stage1Where =
        buildWhere(dialect) {
            andRaw("p.is_watched = $watchedTrue")
            andHistoryScope(scope, prefix = SqlColumnPrefix.P)
        }
    val stage1Query =
        buildSql(dialect) {
            if (isPersonal) {
                append("SELECT p.server_id, p.rating_key FROM playback_history p ")
                appendQuery(stage1Where)
                append(" GROUP BY p.server_id, p.rating_key HAVING COUNT(*) >= 2")
            } else {
                append(
                    "SELECT p.server_id, p.rating_key, COALESCE(amu.account_id, p.user_id) " +
                        "FROM playback_history p " +
                        "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = p.user_id ",
                )
                appendQuery(stage1Where)
                append(" GROUP BY p.server_id, p.rating_key, COALESCE(amu.account_id, p.user_id) HAVING COUNT(*) >= 2")
            }
        }

    val candidatePairs = HashMap<String, MutableSet<String>>()
    val ratingKeysByServer = LinkedHashMap<String, LinkedHashSet<String>>()
    stage1Query.forEachRow(jdbc, dialect) { rs ->
        val sid = rs.getString(1)
        val rk = rs.getString(2)
        val viewer = if (isPersonal) PERSONAL_VIEWER_KEY else rs.getString(3)
        val scopedKey = encodeServerRatingKey(sid, rk)
        candidatePairs.getOrPut(scopedKey) { HashSet() }.add(viewer)
        ratingKeysByServer.getOrPut(sid) { LinkedHashSet() }.add(rk)
    }
    if (candidatePairs.isEmpty()) return emptyList()

    // Stage 1.5: Filter out movies/tracks via history_media_dim before Stage 2 touches playback_history,
    // and cache media_dim_id -> duration_ms so Stage 2 skips joining history_media_dim altogether.
    val nonMovieDurationByDimId = HashMap<Long, Long>()
    val nonMovieRatingKeysByServer = resolveNonMovieRewatchRatingKeys(jdbc, dialect, ratingKeysByServer, nonMovieDurationByDimId)
    if (nonMovieRatingKeysByServer.isEmpty()) return emptyList()

    // Stage 2: Full watch_ratio_bp verification per server using idx_playback_history_server_rating_stopped
    val totals = HashMap<String, MutableMap<String, LongArray>>()
    for ((serverId, ratingKeys) in nonMovieRatingKeysByServer) {
        for (chunk in ratingKeys.chunked(REWATCH_RATING_KEY_CHUNK_SIZE)) {
            foldRewatchedNonMovieChunk(
                jdbc = jdbc,
                dialect = dialect,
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
    dialect: SqlDialectOps,
    ratingKeysByServer: Map<String, Set<String>>,
    durationByDimId: MutableMap<Long, Long>,
): Map<String, Set<String>> {
    val filtered = LinkedHashMap<String, LinkedHashSet<String>>()
    for ((serverId, ratingKeys) in ratingKeysByServer) {
        if (ratingKeys.isEmpty()) continue
        if (dialect.supportsArrayUnnest) {
            collectNonMovieDimsForServerPg(jdbc, dialect, serverId, ratingKeys, filtered, durationByDimId)
        } else {
            for (chunk in ratingKeys.chunked(REWATCH_RATING_KEY_CHUNK_SIZE)) {
                collectNonMovieDimsForServerChunk(jdbc, dialect, serverId, chunk, filtered, durationByDimId)
            }
        }
    }
    return filtered
}

private fun collectNonMovieDimsForServerPg(
    jdbc: Connection,
    dialect: SqlDialectOps,
    serverId: String,
    ratingKeys: Set<String>,
    filtered: MutableMap<String, LinkedHashSet<String>>,
    durationByDimId: MutableMap<Long, Long>,
) {
    buildSql(dialect) {
        append("SELECT id, rating_key, duration_ms FROM history_media_dim WHERE server_id = ")
        param(serverId)
        append(" AND rating_key = ANY(")
        textArrayParam(ratingKeys.toList())
        append("::text[]) AND LOWER(media_type) NOT IN ('movie', 'track', 'live_tv')")
    }.forEachRow(jdbc, dialect) { rs ->
        readNonMovieDimRow(rs, serverId, filtered, durationByDimId)
    }
}

private fun collectNonMovieDimsForServerChunk(
    jdbc: Connection,
    dialect: SqlDialectOps,
    serverId: String,
    chunk: List<String>,
    filtered: MutableMap<String, LinkedHashSet<String>>,
    durationByDimId: MutableMap<Long, Long>,
) {
    buildSql(dialect) {
        append("SELECT id, rating_key, duration_ms FROM history_media_dim WHERE server_id = ")
        param(serverId)
        append(" AND ")
        inStrings("rating_key", chunk)
        append(" AND LOWER(media_type) NOT IN ('movie', 'track', 'live_tv')")
    }.forEachRow(jdbc, dialect) { rs ->
        readNonMovieDimRow(rs, serverId, filtered, durationByDimId)
    }
}

private fun readNonMovieDimRow(
    rs: ResultSet,
    serverId: String,
    filtered: MutableMap<String, LinkedHashSet<String>>,
    durationByDimId: MutableMap<Long, Long>,
) {
    val dimId = rs.getLong(1)
    val rk = rs.getString(2)
    durationByDimId[dimId] = rs.getLong(3)
    filtered.getOrPut(serverId) { LinkedHashSet() }.add(rk)
}

private fun foldRewatchedNonMovieChunk(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    serverId: String,
    isPersonal: Boolean,
    chunk: List<String>,
    candidatePairs: Map<String, Set<String>>,
    nonMovieDurationByDimId: Map<Long, Long>,
    totals: MutableMap<String, MutableMap<String, LongArray>>,
) {
    val stage2Where =
        buildWhere(dialect) {
            and {
                append("p.server_id = ")
                param(serverId)
            }
            and { inStrings("p.rating_key", chunk) }
            andHistoryScope(scope.copy(serverId = null), prefix = SqlColumnPrefix.P)
        }
    val query =
        buildSql(dialect) {
            if (isPersonal) {
                append("SELECT p.server_id, p.rating_key, p.media_dim_id, p.watched_duration_sec, p.is_watched FROM playback_history p ")
            } else {
                append(
                    "SELECT p.server_id, p.rating_key, COALESCE(amu.account_id, p.user_id), " +
                        "p.media_dim_id, p.watched_duration_sec, p.is_watched " +
                        "FROM playback_history p " +
                        "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = p.user_id ",
                )
            }
            appendQuery(stage2Where)
        }
    query.forEachRow(jdbc, dialect) { rs ->
        val sid = rs.getString(1)
        val rk = rs.getString(2)
        val scopedKey = encodeServerRatingKey(sid, rk)
        val allowedViewers = candidatePairs[scopedKey] ?: return@forEachRow
        val viewer = if (isPersonal) PERSONAL_VIEWER_KEY else rs.getString(3)
        if (viewer !in allowedViewers) return@forEachRow
        val offset = if (isPersonal) 3 else 4
        val durationMs = nonMovieDurationByDimId[rs.getLong(offset)] ?: return@forEachRow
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

